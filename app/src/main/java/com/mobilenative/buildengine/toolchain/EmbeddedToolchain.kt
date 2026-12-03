package com.mobilenative.buildengine.toolchain

import android.app.Application
import android.content.res.AssetManager
import android.os.Process
import com.mobilenative.buildengine.build.AndroidResourceMonitor
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.process.ProcessRunner
import com.mobilenative.buildengine.core.process.ProcessSpec
import com.mobilenative.buildengine.core.toolchain.ElfInspector
import com.mobilenative.buildengine.core.toolchain.EmbeddedJavaLauncher
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.toolchain.ToolchainInstaller
import com.mobilenative.buildengine.core.toolchain.ToolchainLayout
import com.mobilenative.buildengine.core.toolchain.ToolchainManifest
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.formatBytes
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.LogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

sealed interface ToolchainState {
    data object Checking : ToolchainState
    data class Installing(val fraction: Float, val stage: String) : ToolchainState
    data class Ready(val summary: String, val abi: String, val flutterUnavailableReason: String?) : ToolchainState
    /** The APK does not contain a toolchain bundle (developer build without scripts/prepare_toolchain.py). */
    data class Missing(val reason: String) : ToolchainState
    data class Failed(val message: String) : ToolchainState
}

/**
 * First-launch setup of the toolchain embedded in the APK:
 * streams each archive out of assets, verifies its SHA-256 while extracting (no temporary
 * copy of the archive), checks free storage and the CPU architecture, verifies the native
 * executables shipped in nativeLibraryDir and finally starts the embedded JVM once to prove
 * that it runs on this device.
 */
class EmbeddedToolchain(
    private val app: Application,
    private val root: File,
    private val monitor: AndroidResourceMonitor,
) {
    private val _state = MutableStateFlow<ToolchainState>(ToolchainState.Checking)
    val state: StateFlow<ToolchainState> = _state.asStateFlow()
    private val mutex = Mutex()

    @Volatile private var abi: String? = null

    private val nativeLibDir get() = File(app.applicationInfo.nativeLibraryDir)
    private val tmpDir get() = File(app.cacheDir, "jvm-tmp").apply { mkdirs() }

    /** ABIs usable by *this process* – nativeLibraryDir only contains binaries for the process ABI. */
    private fun processAbis(): List<String> =
        (if (Process.is64Bit()) android.os.Build.SUPPORTED_64_BIT_ABIS else android.os.Build.SUPPORTED_32_BIT_ABIS).toList()

    suspend fun prepare(deepVerify: Boolean = false) = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                _state.value = ToolchainState.Checking
                _state.value = install(deepVerify)
            } catch (e: Exception) {
                _state.value = ToolchainState.Failed(e.message ?: e.toString())
            }
        }
    }

    private fun readManifest(): ToolchainManifest? = try {
        app.assets.open("toolchain/manifest.json").bufferedReader().use { ToolchainManifest.parse(it.readText()) }
    } catch (_: FileNotFoundException) {
        null
    }

    private fun install(deepVerify: Boolean): ToolchainState {
        val manifest = readManifest()
            ?: return ToolchainState.Missing("This APK was assembled without the embedded toolchain " +
                "(assets/toolchain/manifest.json is missing). Rebuild it after running scripts/prepare_toolchain.py.")
        val installer = ToolchainInstaller(
            manifest = manifest,
            openArchive = { name -> app.assets.open("toolchain/$name", AssetManager.ACCESS_STREAMING) },
            installRoot = root,
            cancel = CancellationToken(),
            progress = { f, stage -> _state.value = ToolchainState.Installing(f, stage) },
        )
        val report = installer.install(processAbis())
        val selected = report.abi
        abi = selected

        // ABI + integrity of the executables that ship as lib*.so in the APK.
        val nativeProblems = installer.verifyNativeExecutables(selected, nativeLibDir)
        if (nativeProblems.isNotEmpty()) {
            throw IllegalStateException("Native toolchain executables failed verification: ${nativeProblems.joinToString("; ")}")
        }
        val libjvm = File(root, "jdk/lib/server/libjvm.so")
        val elf = ElfInspector.inspect(libjvm) ?: throw IllegalStateException("Embedded JVM is missing (${libjvm.path})")
        if (elf.abi != selected) throw IllegalStateException("Embedded JVM is built for ${elf.abi}, but this process runs $selected")
        if (deepVerify) {
            _state.value = ToolchainState.Installing(1f, "Verifying installed files")
            val problems = installer.deepVerify(selected)
            if (problems.isNotEmpty()) {
                // Remove the damaged components so the next start re-extracts them.
                manifest.componentsFor(selected).forEach { File(root, it.installDir + "/.mnbe-installed.json").delete() }
                throw IllegalStateException("Toolchain files are damaged (${problems.take(5).joinToString()}). Restart the app to reinstall them.")
            }
        }

        val tc = load(File(app.cacheDir, "engine-cache-probe"))
        smokeTest(tc, manifest)
        val versions = manifest.versions.entries.joinToString(", ") { "${it.key} ${it.value}" }
        return ToolchainState.Ready(
            summary = "Toolchain ${manifest.toolchainVersion} ($selected) · heap ${tc.maxHeapMb} MB" +
                (if (versions.isNotEmpty()) " · $versions" else ""),
            abi = selected,
            flutterUnavailableReason = tc.flutterUnavailableReason,
        )
    }

    /** Runs D8 once per installed toolchain version to prove the JVM starts on this device. */
    private fun smokeTest(tc: Toolchain, manifest: ToolchainManifest) {
        val stamp = File(root, ".smoke-ok")
        val key = "${manifest.toolchainVersion}|${app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime}"
        if (stamp.isFile && stamp.readText() == key) return
        _state.value = ToolchainState.Installing(1f, "Starting the embedded JVM")
        val out = StringBuilder()
        val listener = object : BuildListener {
            override fun onLog(level: LogLevel, message: String) { synchronized(out) { out.appendLine(message) } }
            override fun onProgress(fraction: Float, stage: String) {}
        }
        val runner = ProcessRunner(listener, CancellationToken(), monitor)
        val cmd = tc.java.command(listOf("-Xmx128m", "-XX:+UseSerialGC"), listOf(tc.r8Jar), "com.android.tools.r8.D8", listOf("--version"))
        val outcome = runner.run(ProcessSpec(cmd, tmpDir, tc.java.environment, "java", timeoutMinutes = 2), echo = true)
        if (outcome.exitCode != 0) {
            throw IllegalStateException("The embedded JVM failed to start (exit ${outcome.exitCode}): ${out.toString().trim().take(800)}")
        }
        stamp.writeText(key)
    }

    /** JVM heap for compiler processes, derived from the device's RAM. */
    private fun heapMb(): Int {
        val total = monitor.totalMemoryBytes()
        val gib = 1024L * 1024 * 1024
        return when {
            !Process.is64Bit() -> 768 // 32-bit address space
            total >= 7 * gib -> 2048
            total >= 5 * gib -> 1536
            else -> 1024 // 4 GB devices
        }
    }

    private fun load(cacheDir: File): Toolchain {
        val java = EmbeddedJavaLauncher(File(nativeLibDir, "libmnbe_java.so"), File(root, "jdk"), tmpDir)
        return ToolchainLayout.load(
            root = root,
            nativeExecutables = nativeLibDir,
            cacheDir = cacheDir.apply { mkdirs() },
            java = java,
            maxHeapMb = heapMb(),
            extraJvmArgs = listOf("-Djava.awt.headless=true", "-XX:ReservedCodeCacheSize=64m", "-XX:MaxMetaspaceSize=384m"),
        )
    }

    /** Called by [com.mobilenative.buildengine.core.engine.BuildManager] at the start of each build. */
    fun requireToolchain(cacheDir: File): Toolchain {
        when (val s = _state.value) {
            is ToolchainState.Ready -> {}
            is ToolchainState.Missing -> throw BuildException("toolchain", s.reason)
            is ToolchainState.Failed -> throw BuildException("toolchain", "Toolchain setup failed: ${s.message}")
            else -> throw BuildException("toolchain", "The toolchain is still being installed. Wait until setup has finished.")
        }
        val free = monitor.availableStorageBytes(root)
        if (free < 512L * 1024 * 1024) throw BuildException("toolchain", "Only ${formatBytes(free)} of storage left; free up space first.")
        return load(cacheDir)
    }
}
