package com.mobilenative.buildengine.core.util

import com.mobilenative.buildengine.core.model.BuildCancelledException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

const val IO_BUFFER = 64 * 1024

/** Cooperative cancellation shared by all steps of a build. */
class CancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val callbacks = mutableListOf<() -> Unit>()

    val isCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            val cbs = synchronized(callbacks) { callbacks.toList() }
            cbs.forEach { runCatching(it) }
        }
    }

    /** Registers [cb] to be run on cancel; returns an unregister handle. */
    fun onCancel(cb: () -> Unit): () -> Unit {
        synchronized(callbacks) { callbacks.add(cb) }
        if (isCancelled) runCatching(cb)
        return { synchronized(callbacks) { callbacks.remove(cb) } }
    }

    fun throwIfCancelled() {
        if (isCancelled) throw BuildCancelledException()
    }
}

object Hashing {
    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(IO_BUFFER)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().toHex()
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))
}

fun ByteArray.toHex(): String {
    val hex = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        sb.append(hex[v ushr 4]).append(hex[v and 0xf])
    }
    return sb.toString()
}

fun copyStream(input: InputStream, output: OutputStream, cancel: CancellationToken? = null): Long {
    val buf = ByteArray(IO_BUFFER)
    var total = 0L
    while (true) {
        cancel?.throwIfCancelled()
        val n = input.read(buf)
        if (n < 0) break
        output.write(buf, 0, n)
        total += n
    }
    return total
}

/**
 * Deletes [dir] recursively without following symbolic links (a symlink inside a
 * project must never cause files outside the workspace to be deleted).
 */
fun deleteRecursivelySafe(dir: File): Boolean {
    if (!dir.exists() && !Files.isSymbolicLink(dir.toPath())) return true
    val path = dir.toPath()
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        dir.listFiles()?.forEach { deleteRecursivelySafe(it) }
    }
    return try {
        Files.deleteIfExists(path)
        true
    } catch (e: Exception) {
        dir.setWritable(true)
        dir.delete()
    }
}

/** Copies a directory tree (no symlink following) checking for cancellation. */
fun copyTree(src: File, dst: File, cancel: CancellationToken? = null, filter: (File) -> Boolean = { true }) {
    if (!src.exists()) return
    if (Files.isSymbolicLink(src.toPath())) return
    if (src.isDirectory) {
        dst.mkdirs()
        src.listFiles()?.sortedBy { it.name }?.forEach { child ->
            if (filter(child)) copyTree(child, File(dst, child.name), cancel, filter)
        }
    } else {
        cancel?.throwIfCancelled()
        dst.parentFile?.mkdirs()
        src.inputStream().use { i -> dst.outputStream().use { o -> copyStream(i, o, cancel) } }
    }
}

/** True if [child] is (or is inside) [parent], using canonical paths. */
fun isInside(parent: File, child: File): Boolean {
    val p = parent.canonicalFile.path.trimEnd(File.separatorChar) + File.separator
    val c = child.canonicalFile.path
    return c == parent.canonicalFile.path || c.startsWith(p)
}

fun File.walkFilesSorted(predicate: (File) -> Boolean = { true }): List<File> =
    if (!exists()) emptyList() else walkTopDown().filter { it.isFile && predicate(it) }.sortedBy { it.path }.toList()

fun File.relativePathFrom(base: File): String = relativeTo(base).invariantSeparatorsPath

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format("%.1f %s", v, units[i])
}
