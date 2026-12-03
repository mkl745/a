package com.mobilenative.buildengine.core.engine

import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.BuildRequest
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.process.ProcessRunner
import com.mobilenative.buildengine.core.process.ResourceMonitor
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.util.CancellationToken
import java.io.File

/** Everything a backend needs to run one build. */
class BuildContext(
    val request: BuildRequest,
    val toolchain: Toolchain,
    val listener: BuildListener,
    val cancel: CancellationToken,
    val monitor: ResourceMonitor,
    /** Directory holding persistent signing keys (debug key). */
    val keysDir: File,
) {
    val runner = ProcessRunner(listener, cancel, monitor)
    val workDir: File get() = request.workDir

    fun stage(fraction: Float, name: String) {
        cancel.throwIfCancelled()
        listener.onProgress(fraction, name)
        listener.onLog(LogLevel.INFO, "> $name")
    }

    fun info(msg: String) = listener.onLog(LogLevel.INFO, msg)
    fun warn(msg: String) = listener.onLog(LogLevel.WARN, "warning: $msg")
    fun debug(msg: String) = listener.onLog(LogLevel.DEBUG, msg)
}

/** A compilation backend. */
interface BuildEngine {
    val type: BuildType

    /** Throws [com.mobilenative.buildengine.core.model.BuildException] on failure. */
    fun build(ctx: BuildContext): List<BuildArtifact>
}
