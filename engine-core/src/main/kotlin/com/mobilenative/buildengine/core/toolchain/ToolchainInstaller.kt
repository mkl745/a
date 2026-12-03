package com.mobilenative.buildengine.core.toolchain

import com.mobilenative.buildengine.core.model.InsufficientResourcesException
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.Hashing
import com.mobilenative.buildengine.core.util.IO_BUFFER
import com.mobilenative.buildengine.core.util.Json
import com.mobilenative.buildengine.core.util.LzmaInputStream
import com.mobilenative.buildengine.core.util.arr
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.formatBytes
import com.mobilenative.buildengine.core.util.long
import com.mobilenative.buildengine.core.util.obj
import com.mobilenative.buildengine.core.util.str
import com.mobilenative.buildengine.core.util.toHex
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/** Describes the toolchain bundle embedded in the APK (assets/toolchain/manifest.json). */
data class ToolchainManifest(
    val formatVersion: Int,
    val toolchainVersion: String,
    val components: List<Component>,
    /** abi -> (file name inside nativeLibraryDir -> sha256) */
    val nativeExecutables: Map<String, Map<String, String>>,
    /** Free-form version info (kotlin, r8, aapt2, jdk, flutter ...). */
    val versions: Map<String, String>,
) {
    data class Component(
        val id: String,
        /** null = architecture independent. */
        val abi: String?,
        val archive: String,
        val sha256: String,
        val archiveSize: Long,
        val installedSize: Long,
        val installDir: String,
        val optional: Boolean,
    )

    fun abis(): Set<String> = (components.mapNotNull { it.abi } + nativeExecutables.keys).toSet()

    fun componentsFor(abi: String): List<Component> = components.filter { it.abi == null || it.abi == abi }

    companion object {
        fun parse(text: String): ToolchainManifest {
            val root = Json.parseObject(text)
            val comps = root.arr("components").orEmpty().map {
                @Suppress("UNCHECKED_CAST") val c = it as Map<String, Any?>
                Component(
                    id = c.str("id")!!,
                    abi = c.str("abi"),
                    archive = c.str("archive")!!,
                    sha256 = c.str("sha256")!!.lowercase(),
                    archiveSize = c.long("archiveSize") ?: 0,
                    installedSize = c.long("installedSize") ?: 0,
                    installDir = c.str("installDir") ?: c.str("id")!!,
                    optional = c["optional"] as? Boolean ?: false,
                )
            }
            val natives = root.obj("nativeExecutables").orEmpty().mapValues { (_, v) ->
                @Suppress("UNCHECKED_CAST") (v as Map<String, Any?>).mapValues { it.value.toString().lowercase() }
            }
            val versions = root.obj("versions").orEmpty().mapValues { it.value.toString() }
            return ToolchainManifest(
                formatVersion = (root.long("formatVersion") ?: 1).toInt(),
                toolchainVersion = root.str("toolchainVersion") ?: "unknown",
                components = comps,
                nativeExecutables = natives,
                versions = versions,
            )
        }
    }
}

/** ELF identification used to verify that a binary matches the device ABI. */
object ElfInspector {
    data class ElfInfo(val is64Bit: Boolean, val machine: Int) {
        val abi: String?
            get() = when (machine) {
                183 -> "arm64-v8a"
                40 -> "armeabi-v7a"
                62 -> "x86_64"
                3 -> "x86"
                else -> null
            }
    }

    fun inspect(file: File): ElfInfo? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val h = ByteArray(20)
            raf.readFully(h)
            if (h[0] != 0x7f.toByte() || h[1] != 'E'.code.toByte() || h[2] != 'L'.code.toByte() || h[3] != 'F'.code.toByte()) return null
            val is64 = h[4].toInt() == 2
            val littleEndian = h[5].toInt() == 1
            val machine = if (littleEndian) (h[18].toInt() and 0xff) or ((h[19].toInt() and 0xff) shl 8)
            else ((h[18].toInt() and 0xff) shl 8) or (h[19].toInt() and 0xff)
            ElfInfo(is64, machine)
        }
    }.getOrNull()
}

/**
 * Installs the embedded toolchain into app-private storage:
 *  1. selects the ABI, 2. checks free storage, 3. streams each archive through
 *  SHA-256 + LZMA/gzip + untar (never fully in RAM; components in parallel), 4. verifies the digest, 5. records a
 *  per-file SHA-256 index used for later deep verification, 6. verifies native executables.
 */
class ToolchainInstaller(
    private val manifest: ToolchainManifest,
    private val openArchive: (String) -> InputStream,
    private val installRoot: File,
    private val cancel: CancellationToken = CancellationToken(),
    private val log: (String) -> Unit = {},
    private val progress: (Float, String) -> Unit = { _, _ -> },
) {
    private val stampName = ".mnbe-installed.json"
    private val indexName = ".mnbe-files.sha256"

    data class InstallReport(val abi: String, val installed: List<String>, val skipped: List<String>, val warnings: List<String>)

    /** Picks the first device ABI (in preference order) that the bundle supports. */
    fun selectAbi(deviceAbis: List<String>): String {
        val supported = manifest.abis()
        return deviceAbis.firstOrNull { it in supported }
            ?: throw IOException("This device's CPU architectures ${deviceAbis.joinToString()} are not supported by the " +
                "embedded toolchain (bundle contains: ${supported.joinToString().ifEmpty { "none" }}).")
    }

    fun isInstalled(component: ToolchainManifest.Component): Boolean {
        val stamp = File(File(installRoot, component.installDir), stampName)
        if (!stamp.isFile) return false
        return runCatching { Json.parseObject(stamp.readText()).str("sha256") == component.sha256 }.getOrDefault(false)
    }

    fun install(deviceAbis: List<String>): InstallReport {
        val abi = selectAbi(deviceAbis)
        val needed = manifest.componentsFor(abi)
        val pending = needed.filterNot { isInstalled(it) }
        installRoot.mkdirs()
        // Installed size + 5% filesystem overhead + 256 MiB head-room for the first build.
        val required = (pending.sumOf { it.installedSize } * 1.05).toLong() + 256L * 1024 * 1024
        val free = installRoot.usableSpace
        if (pending.isNotEmpty() && free < required) {
            throw InsufficientResourcesException("Not enough free storage to install the build toolchain: " +
                "need ${formatBytes(required)}, available ${formatBytes(free)}.")
        }
        val skipped = needed.filter { isInstalled(it) }.map { it.id }
        val total = pending.sumOf { maxOf(it.installedSize, 1) }.toFloat().coerceAtLeast(1f)
        // LZMA decoding is CPU bound: extract components concurrently (largest first, so the
        // longest one starts immediately). Progress = bytes extracted across all components.
        val extracted = AtomicLong()
        val ordered = pending.sortedByDescending { it.archiveSize }
        val threads = minOf(ordered.size, maxOf(1, Runtime.getRuntime().availableProcessors() - 1), 3)
        val installed = java.util.Collections.synchronizedList(ArrayList<String>())
        if (threads <= 1) {
            for (c in ordered) installOne(c, extracted, total, installed)
        } else {
            val pool = Executors.newFixedThreadPool(threads) { r -> Thread(r, "toolchain-install").apply { isDaemon = true } }
            try {
                val futures = ordered.map { c -> pool.submit(Callable { installOne(c, extracted, total, installed) }) }
                var failure: Throwable? = null
                for (f in futures) {
                    try { f.get() } catch (e: ExecutionException) {
                        if (failure == null) failure = e.cause ?: e // let the others finish, report the first error
                    }
                }
                failure?.let { throw it }
            } finally {
                pool.shutdownNow()
            }
        }
        progress(1f, "Toolchain ready")
        return InstallReport(abi, installed.toList(), skipped, emptyList())
    }

    private fun installOne(c: ToolchainManifest.Component, extracted: AtomicLong, total: Float, installed: MutableList<String>) {
        cancel.throwIfCancelled()
        log("Installing ${c.id}${c.abi?.let { " ($it)" } ?: ""} — ${formatBytes(c.installedSize)}")
        var mine = 0L
        installComponent(c) { bytes ->
            val all = extracted.addAndGet(bytes - mine)
            mine = bytes
            progress(all / total, "Extracting ${c.id}")
        }
        installed += c.id
    }

    private fun installComponent(c: ToolchainManifest.Component, onBytes: (Long) -> Unit) {
        val finalDir = File(installRoot, c.installDir)
        val tmpDir = File(installRoot, c.installDir + ".partial")
        deleteRecursivelySafe(tmpDir)
        tmpDir.mkdirs()
        val md = MessageDigest.getInstance("SHA-256")
        val index = StringBuilder()
        var written = 0L
        try {
            openArchive(c.archive).use { raw ->
                val digesting = DigestInputStream(BufferedInputStream(raw, IO_BUFFER), md)
                val payload: InputStream = when {
                    c.archive.endsWith(".tlzma") || c.archive.endsWith(".lzma") -> LzmaInputStream(digesting)
                    c.archive.endsWith(".gz") || c.archive.endsWith(".tgz") -> GZIPInputStream(digesting, IO_BUFFER)
                    else -> digesting
                }
                TarExtractor(cancel, onEntry = { _, size -> written += size; onBytes(written) },
                    onFileHashed = { path, sha -> index.append(sha).append("  ").append(path).append('\n') })
                    .extract(payload, tmpDir)
                // Drain trailing bytes (tar padding / compressor trailer) so the digest covers the whole archive.
                val buf = ByteArray(IO_BUFFER)
                while (digesting.read(buf) >= 0) { /* drain */ }
            }
            val actual = md.digest().toHex()
            if (actual != c.sha256) {
                throw IOException("Integrity check failed for ${c.archive}: expected SHA-256 ${c.sha256}, got $actual. " +
                    "The APK is corrupted; reinstall it.")
            }
            File(tmpDir, indexName).writeText(index.toString())
            File(tmpDir, stampName).writeText(Json.write(mapOf("id" to c.id, "abi" to c.abi, "sha256" to c.sha256,
                "installedAt" to System.currentTimeMillis()), 2))
            // Make the installed tree read-only: protects against accidental modification and is
            // required on Android 14+ for code that is loaded dynamically.
            tmpDir.walkBottomUp().forEach { if (it.isFile) it.setWritable(false, false) }
            deleteRecursivelySafe(finalDir)
            if (!tmpDir.renameTo(finalDir)) throw IOException("Unable to move ${tmpDir.name} into place")
        } catch (t: Throwable) {
            deleteRecursivelySafe(tmpDir)
            throw t
        }
    }

    /** Re-hashes every installed file against the index written at install time. */
    fun deepVerify(abi: String): List<String> {
        val problems = ArrayList<String>()
        for (c in manifest.componentsFor(abi)) {
            cancel.throwIfCancelled()
            val dir = File(installRoot, c.installDir)
            val idx = File(dir, indexName)
            if (!isInstalled(c) || !idx.isFile) { problems += "${c.id}: not installed"; continue }
            idx.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val sha = line.substring(0, 64)
                val path = line.substring(66)
                val f = File(dir, path)
                if (!f.isFile) problems += "${c.id}: missing $path"
                else if (Hashing.sha256(f) != sha) problems += "${c.id}: modified $path"
            }
        }
        return problems
    }

    /** Verifies the executables that ship in the APK's native library directory. */
    fun verifyNativeExecutables(abi: String, nativeLibDir: File): List<String> {
        val problems = ArrayList<String>()
        val expected = manifest.nativeExecutables[abi].orEmpty()
        if (expected.isEmpty()) problems += "No native executables declared for $abi"
        for ((name, sha) in expected) {
            val f = File(nativeLibDir, name)
            if (!f.isFile) { problems += "missing $name"; continue }
            val elf = ElfInspector.inspect(f)
            if (elf == null) problems += "$name is not an ELF binary"
            else if (elf.abi != abi) problems += "$name is built for ${elf.abi ?: "machine ${elf.machine}"}, expected $abi"
            if (sha.isNotEmpty() && Hashing.sha256(f) != sha) problems += "$name failed SHA-256 verification"
        }
        return problems
    }
}
