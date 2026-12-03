package com.mobilenative.buildengine.core.engine

import com.mobilenative.buildengine.core.model.ArtifactKind
import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildCancelledException
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.BuildRequest
import com.mobilenative.buildengine.core.model.BuildResult
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.InsufficientResourcesException
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.model.Severity
import com.mobilenative.buildengine.core.process.ResourceMonitor
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.formatBytes
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns the build lifecycle: resource pre-checks, isolated working directories, dispatch to
 * the right backend, log & diagnostic collection, cancellation, artifact bookkeeping and
 * temporary-file cleanup. Only one build runs at a time (the semaphore bounds memory use).
 */
class BuildManager(
    private val toolchainProvider: () -> Toolchain,
    private val monitor: ResourceMonitor,
    private val keysDir: File,
    private val engines: Map<BuildType, BuildEngine> = mapOf(
        BuildType.KOTLIN_ANDROID to KotlinBuildEngine(),
        BuildType.FLUTTER to FlutterBuildEngine(),
    ),
    /** Minimum free storage required to start a build. */
    private val minFreeStorage: Long = 1024L * 1024 * 1024,
    /** Minimum available RAM required to start a build. */
    private val minFreeMemory: Long = 600L * 1024 * 1024,
) {
    private val gate = Semaphore(1)
    private val current = AtomicReference<CancellationToken?>(null)

    val isBuilding: Boolean get() = current.get() != null

    fun cancel() {
        current.get()?.cancel()
    }

    fun build(request: BuildRequest, listener: BuildListener): BuildResult {
        if (!gate.tryAcquire()) {
            return BuildResult(false, emptyList(), emptyList(), 0, "queue", "Another build is already running")
        }
        val token = CancellationToken()
        current.set(token)
        val start = System.currentTimeMillis()
        val diagnostics = ArrayList<Diagnostic>()
        val logFile = File(request.outputDir, "build-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.log")
        request.outputDir.mkdirs()
        val logWriter = logFile.printWriter()
        val collecting = object : BuildListener {
            override fun onLog(level: LogLevel, message: String) {
                synchronized(logWriter) { logWriter.println(if (level == LogLevel.INFO) message else "[${level.name}] $message") }
                listener.onLog(level, message)
            }
            override fun onProgress(fraction: Float, stage: String) = listener.onProgress(fraction, stage)
            override fun onDiagnostic(diagnostic: Diagnostic) {
                synchronized(diagnostics) { diagnostics += diagnostic }
                listener.onDiagnostic(diagnostic)
            }
        }
        try {
            preflight(request)
            val engine = engines[request.type] ?: throw BuildException("setup", "No engine for ${request.type}")
            deleteRecursivelySafe(request.workDir)
            request.workDir.mkdirs()
            val tc = toolchainProvider()
            collecting.onLog(LogLevel.INFO, "Mobile Native Build Engine - ${request.type.displayName}, ${request.variant.id}, ${request.format}")
            collecting.onLog(LogLevel.INFO, "Toolchain: ${tc.java.description}; heap ${tc.maxHeapMb} MB; " +
                "RAM available ${formatBytes(monitor.availableMemoryBytes())}; storage free ${formatBytes(monitor.availableStorageBytes(request.workDir))}")
            val ctx = BuildContext(request, tc, collecting, token, monitor, keysDir)
            val artifacts = engine.build(ctx)
            listener.onProgress(1f, "Build successful")
            val took = System.currentTimeMillis() - start
            collecting.onLog(LogLevel.INFO, "BUILD SUCCESSFUL in ${took / 1000}s")
            return BuildResult(true, artifacts + BuildArtifact(logFile, ArtifactKind.LOG, false, "Build log"), diagnostics.toList(), took)
        } catch (e: BuildCancelledException) {
            collecting.onLog(LogLevel.WARN, "BUILD CANCELLED")
            return BuildResult(false, emptyList(), diagnostics.toList(), System.currentTimeMillis() - start, "cancelled", "Build cancelled", cancelled = true)
        } catch (e: BuildException) {
            val diags = (diagnostics + e.diagnostics).distinct()
            collecting.onLog(LogLevel.ERROR, "BUILD FAILED during ${e.stage}: ${e.message}")
            return BuildResult(false, listOf(BuildArtifact(logFile, ArtifactKind.LOG, false, "Build log")), diags,
                System.currentTimeMillis() - start, e.stage, e.message)
        } catch (e: InsufficientResourcesException) {
            collecting.onLog(LogLevel.ERROR, "BUILD FAILED: ${e.message}")
            return BuildResult(false, emptyList(), diagnostics.toList(), System.currentTimeMillis() - start, "resources", e.message)
        } catch (e: OutOfMemoryError) {
            collecting.onLog(LogLevel.ERROR, "BUILD FAILED: the build engine ran out of memory")
            return BuildResult(false, emptyList(), diagnostics.toList(), System.currentTimeMillis() - start, "memory",
                "Out of memory. Close other apps and try again.")
        } catch (e: Exception) {
            val sw = StringWriter().also { e.printStackTrace(PrintWriter(it)) }
            collecting.onLog(LogLevel.ERROR, "BUILD FAILED with an internal error:\n$sw")
            return BuildResult(false, listOf(BuildArtifact(logFile, ArtifactKind.LOG, false, "Build log")),
                diagnostics.toList() + Diagnostic(Severity.ERROR, e.toString(), tool = "engine"),
                System.currentTimeMillis() - start, "internal", e.message ?: e.javaClass.simpleName)
        } finally {
            synchronized(logWriter) { logWriter.close() }
            if (!request.keepIntermediates) deleteRecursivelySafe(request.workDir)
            current.set(null)
            gate.release()
        }
    }

    private fun preflight(request: BuildRequest) {
        if (!request.projectDir.isDirectory) throw BuildException("setup", "Project folder does not exist: ${request.projectDir}")
        request.workDir.mkdirs()
        val free = monitor.availableStorageBytes(request.workDir)
        if (free < minFreeStorage) {
            throw InsufficientResourcesException("Not enough free storage: ${formatBytes(free)} available, at least " +
                "${formatBytes(minFreeStorage)} is required for a build. Free up space and retry.")
        }
        val mem = monitor.availableMemoryBytes()
        if (mem < minFreeMemory) {
            throw InsufficientResourcesException("Not enough free memory: ${formatBytes(mem)} available, at least " +
                "${formatBytes(minFreeMemory)} is required. Close other apps and retry.")
        }
    }
}
