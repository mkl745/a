package com.mobilenative.buildengine.core.process

import com.mobilenative.buildengine.core.model.BuildCancelledException
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.formatBytes
import java.io.File
import java.util.concurrent.TimeUnit

/** Platform hooks for memory / storage monitoring (Android implements with ActivityManager/StatFs). */
interface ResourceMonitor {
    fun availableMemoryBytes(): Long
    fun totalMemoryBytes(): Long
    fun isLowMemory(): Boolean
    fun availableStorageBytes(dir: File): Long = dir.usableSpace

    companion object {
        /** Desktop implementation based on the JVM view of the machine. */
        val JVM = object : ResourceMonitor {
            override fun availableMemoryBytes(): Long = readMemInfo("MemAvailable") ?: Runtime.getRuntime().maxMemory()
            override fun totalMemoryBytes(): Long = readMemInfo("MemTotal") ?: Runtime.getRuntime().maxMemory()
            override fun isLowMemory(): Boolean = availableMemoryBytes() < 300L * 1024 * 1024

            private fun readMemInfo(key: String): Long? = runCatching {
                File("/proc/meminfo").readLines().firstOrNull { it.startsWith("$key:") }
                    ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLong()?.times(1024)
            }.getOrNull()
        }
    }
}

data class ProcessSpec(
    val command: List<String>,
    val workDir: File? = null,
    val env: Map<String, String> = emptyMap(),
    /** Tool name used for log prefixes and diagnostics. */
    val tool: String,
    val timeoutMinutes: Long = 90,
)

data class ProcessOutcome(val exitCode: Int, val output: List<String>, val diagnostics: List<Diagnostic>)

/** Parses one line of tool output into a diagnostic, or returns null. */
fun interface DiagnosticParser {
    fun parse(line: String): Diagnostic?
}

/**
 * Runs external tools (aapt2, the JVM running kotlinc/D8/ECJ, the Dart VM, gen_snapshot ...)
 * as child processes, streaming their merged stdout/stderr into the build log.
 */
class ProcessRunner(
    private val listener: BuildListener,
    private val cancel: CancellationToken,
    private val monitor: ResourceMonitor = ResourceMonitor.JVM,
) {
    /** Keep only the last N lines in memory to bound RAM use on chatty tools. */
    private val maxRetainedLines = 4000

    fun run(spec: ProcessSpec, parser: DiagnosticParser? = null, echo: Boolean = true): ProcessOutcome {
        cancel.throwIfCancelled()
        listener.onLog(LogLevel.DEBUG, "$ " + spec.command.joinToString(" ") { if (it.contains(' ')) "\"$it\"" else it }.take(4000))
        val pb = ProcessBuilder(spec.command).redirectErrorStream(true)
        spec.workDir?.let { it.mkdirs(); pb.directory(it) }
        pb.environment().putAll(spec.env)
        val process = try {
            pb.start()
        } catch (e: Exception) {
            throw BuildException(spec.tool, "Unable to start ${spec.tool}: ${e.message}. " +
                "Check that the embedded toolchain was installed for this CPU architecture.", cause = e)
        }
        val unregister = cancel.onCancel { process.destroy(); Thread.sleep(300); process.destroyForcibly() }
        val lines = ArrayDeque<String>()
        val diagnostics = ArrayList<Diagnostic>()
        val seenWarnings = HashSet<String>()
        var suppressed = 0
        /** Stack-trace frames and repeated tool warnings are kept out of the user-facing log. */
        // R8 prints multi-line "Info in <rules> ... rule does not match anything: `<rule>`" blocks for
        // default keep rules that target optional libraries. Swallow the whole block.
        var inR8InfoBlock = false
        fun isNoise(line: String): Boolean {
            val t = line.trimStart()
            if (line.startsWith("Info in ") || line.startsWith("Info: ")) { inR8InfoBlock = true; return true }
            if (inR8InfoBlock) {
                if (line.startsWith("Warning") || line.startsWith("Error") || line.startsWith("> ")) inR8InfoBlock = false
                else return true
            }
            if (t.startsWith("at ") && line.startsWith("\t") || t.startsWith("at ") && line.length - t.length >= 4) return true
            // R8/D8 internal follow-up lines of a (deduplicated) Kotlin-metadata warning, and blank lines.
            if (t.isEmpty() || t.endsWith(": Should never be called")) return true
            if (t.startsWith("WARNING:") && (t.contains("sun.misc.Unsafe") || t.contains("Please consider reporting"))) return true
            if (Regex("""^\.\.\. \d+ more$""").matches(t) || t.startsWith("Caused by: [CIRCULAR")) return true
            if (t.startsWith("Warning:") || t.startsWith("Info:") || t.startsWith("WARNING:")) {
                val key = t.replace(Regex("""'[^']*'|\S+\.(class|kt)\b"""), "_").take(160)
                if (!seenWarnings.add(key)) return true
            }
            return false
        }
        val reader = Thread({
            process.inputStream.bufferedReader().useLines { seq ->
                for (line in seq) {
                    synchronized(lines) {
                        lines.addLast(line)
                        if (lines.size > maxRetainedLines) lines.removeFirst()
                    }
                    val d = parser?.parse(line)
                    if (d != null) {
                        synchronized(diagnostics) { diagnostics.add(d) }
                        listener.onDiagnostic(d)
                    }
                    if (echo) {
                        val isError = d?.severity == com.mobilenative.buildengine.core.model.Severity.ERROR
                        if (!isError && isNoise(line)) suppressed++
                        else listener.onLog(if (isError) LogLevel.ERROR else LogLevel.INFO, line)
                    }
                }
            }
        }, "proc-${spec.tool}")
        reader.isDaemon = true
        reader.start()

        var warnedLowMem = false
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(spec.timeoutMinutes)
        try {
            while (!process.waitFor(2, TimeUnit.SECONDS)) {
                if (cancel.isCancelled) {
                    process.destroyForcibly()
                    throw BuildCancelledException()
                }
                if (!warnedLowMem && monitor.isLowMemory()) {
                    warnedLowMem = true
                    listener.onLog(LogLevel.WARN, "System memory is low (${formatBytes(monitor.availableMemoryBytes())} available). " +
                        "Close other apps if ${spec.tool} gets killed.")
                }
                if (System.nanoTime() > deadline) {
                    process.destroyForcibly()
                    throw BuildException(spec.tool, "${spec.tool} timed out after ${spec.timeoutMinutes} minutes")
                }
            }
        } finally {
            unregister()
        }
        reader.join(5000)
        if (suppressed > 0) listener.onLog(LogLevel.DEBUG, "(${spec.tool}: $suppressed repetitive output lines omitted from the log)")
        cancel.throwIfCancelled()
        val code = process.exitValue()
        val out = synchronized(lines) { lines.toList() }
        return ProcessOutcome(code, out, synchronized(diagnostics) { diagnostics.toList() })
    }

    /** Runs and throws a [BuildException] with a meaningful message on failure. */
    fun runChecked(spec: ProcessSpec, parser: DiagnosticParser? = null, stage: String = spec.tool, echo: Boolean = true): ProcessOutcome {
        val outcome = run(spec, parser, echo)
        if (outcome.exitCode != 0) {
            val reason = when (outcome.exitCode) {
                137 -> "was killed by the system (exit 137). This usually means the device ran out of memory; " +
                    "close other apps and retry."
                134 -> "aborted (exit 134). " + (outcome.output.lastOrNull { it.contains("OutOfMemory") }?.let { "Java heap exhausted: $it" } ?: "")
                139 -> "crashed with a segmentation fault (exit 139). The toolchain binary may not match this CPU/OS."
                126, 127 -> "could not be executed (exit ${outcome.exitCode}). The toolchain binary is missing or not executable."
                else -> "failed with exit code ${outcome.exitCode}"
            }
            val oom = outcome.output.any { it.contains("java.lang.OutOfMemoryError") }
            val msg = "${spec.tool} $reason" + if (oom) " — Java heap space exhausted; the project is too large for the available memory." else ""
            val errs = outcome.diagnostics.filter { it.severity == com.mobilenative.buildengine.core.model.Severity.ERROR }
            val detail = if (errs.isEmpty()) outcome.output.takeLast(15).joinToString("\n") else ""
            throw BuildException(stage, if (detail.isNotBlank()) "$msg\n$detail" else msg, outcome.diagnostics)
        }
        return outcome
    }
}
