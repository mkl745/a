package com.mobilenative.buildengine.build

import com.mobilenative.buildengine.core.model.BuildResult
import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.model.Severity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

data class LogLine(val id: Long, val level: LogLevel, val text: String)

data class BuildStatus(
    val running: Boolean = false,
    val projectName: String? = null,
    val fraction: Float = 0f,
    val stage: String = "",
    val result: BuildResult? = null,
    val errors: List<Diagnostic> = emptyList(),
)

/**
 * Holds the state of the current/last build so the UI can re-attach after rotation or after
 * returning to the app while [BuildService] keeps building. Log lines are kept in a bounded
 * ring buffer and published at most every [PUBLISH_INTERVAL_MS] to keep the UI cheap.
 */
class BuildRepository {
    private val _status = MutableStateFlow(BuildStatus())
    val status: StateFlow<BuildStatus> = _status.asStateFlow()

    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

    private val buffer = ArrayDeque<LogLine>()
    private val ids = AtomicLong()
    @Volatile private var lastPublish = 0L
    private val errors = ArrayList<Diagnostic>()

    fun start(projectName: String) {
        synchronized(buffer) { buffer.clear(); errors.clear() }
        _logs.value = emptyList()
        _status.value = BuildStatus(running = true, projectName = projectName, stage = "Starting")
    }

    fun log(level: LogLevel, message: String) {
        if (level == LogLevel.DEBUG) return
        synchronized(buffer) {
            message.lineSequence().forEach { line ->
                buffer.addLast(LogLine(ids.incrementAndGet(), level, line))
                if (buffer.size > MAX_LINES) buffer.removeFirst()
            }
        }
        publishLogs(force = false)
    }

    fun progress(fraction: Float, stage: String) {
        _status.value = _status.value.copy(fraction = fraction.coerceIn(0f, 1f), stage = stage)
    }

    fun diagnostic(d: Diagnostic) {
        if (d.severity != Severity.ERROR) return
        synchronized(buffer) { if (errors.size < MAX_ERRORS) errors += d }
        _status.value = _status.value.copy(errors = synchronized(buffer) { errors.toList() })
    }

    fun finish(result: BuildResult) {
        publishLogs(force = true)
        val errs = (synchronized(buffer) { errors.toList() } + result.diagnostics.filter { it.severity == Severity.ERROR })
            .distinct().take(MAX_ERRORS)
        _status.value = _status.value.copy(running = false, result = result, errors = errs,
            fraction = if (result.success) 1f else _status.value.fraction,
            stage = when {
                result.success -> "Build successful"
                result.cancelled -> "Build cancelled"
                else -> "Build failed" + (result.failureStage?.let { " ($it)" } ?: "")
            })
    }

    private fun publishLogs(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPublish < PUBLISH_INTERVAL_MS) return
        lastPublish = now
        _logs.value = synchronized(buffer) { buffer.toList() }
    }

    /** Called periodically while building so the last lines show up even if output stops. */
    fun flush() = publishLogs(force = true)

    private companion object {
        const val MAX_LINES = 3000
        const val MAX_ERRORS = 300
        const val PUBLISH_INTERVAL_MS = 250L
    }
}
