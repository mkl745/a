package com.mobilenative.buildengine.core.model

import java.io.File

/** The two supported compilation backends. */
enum class BuildType(val displayName: String) {
    KOTLIN_ANDROID("Kotlin / Native Android"),
    FLUTTER("Flutter"),
}

enum class BuildVariant(val id: String) {
    DEBUG("debug"),
    RELEASE("release"),
}

enum class OutputFormat { APK, AAB }

/**
 * Signing material. A [Debug] config uses the engine-managed debug key (auto-generated
 * on first use). A [Keystore] config uses a user-supplied PKCS#12 / JKS keystore.
 */
sealed class SigningConfig {
    object Debug : SigningConfig()

    data class Keystore(
        val storeFile: File,
        val storePassword: CharArray,
        val keyAlias: String,
        val keyPassword: CharArray,
        /** "PKCS12", "JKS" or "BKS". Null = guess from file extension / try all. */
        val storeType: String? = null,
    ) : SigningConfig() {
        override fun toString(): String = "Keystore(${storeFile.name}, alias=$keyAlias)"
    }
}

data class BuildRequest(
    /** Root of the imported project (already copied into an isolated workspace). */
    val projectDir: File,
    val type: BuildType,
    val variant: BuildVariant = BuildVariant.DEBUG,
    val format: OutputFormat = OutputFormat.APK,
    val signing: SigningConfig = SigningConfig.Debug,
    /** Directory that receives the final artifacts. */
    val outputDir: File,
    /** Per-build scratch directory. Deleted after the build unless [keepIntermediates]. */
    val workDir: File,
    /** Target ABIs for native payloads (Flutter engine / AOT snapshots). */
    val targetAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
    val keepIntermediates: Boolean = false,
)

enum class ArtifactKind { APK, AAB, MAPPING, LOG }

data class BuildArtifact(val file: File, val kind: ArtifactKind, val signed: Boolean, val description: String)

enum class Severity { INFO, WARNING, ERROR }

/** A compiler / tool diagnostic extracted from tool output. */
data class Diagnostic(
    val severity: Severity,
    val message: String,
    val file: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val tool: String? = null,
) {
    fun format(): String = buildString {
        append(severity.name.lowercase())
        if (tool != null) append(" [").append(tool).append(']')
        append(": ")
        if (file != null) {
            append(file)
            if (line != null) {
                append(':').append(line)
                if (column != null) append(':').append(column)
            }
            append(": ")
        }
        append(message)
    }
}

data class BuildResult(
    val success: Boolean,
    val artifacts: List<BuildArtifact>,
    val diagnostics: List<Diagnostic>,
    val durationMs: Long,
    val failureStage: String? = null,
    val failureMessage: String? = null,
    val cancelled: Boolean = false,
)

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/** Receives build progress. Implementations must be thread-safe. */
interface BuildListener {
    fun onLog(level: LogLevel, message: String)
    /** [fraction] in 0..1, [stage] short human readable stage name. */
    fun onProgress(fraction: Float, stage: String)
    fun onDiagnostic(diagnostic: Diagnostic) {}
}

object NoopBuildListener : BuildListener {
    override fun onLog(level: LogLevel, message: String) {}
    override fun onProgress(fraction: Float, stage: String) {}
}

/** Thrown by build steps to abort with a meaningful, user-facing message. */
class BuildException(
    val stage: String,
    message: String,
    val diagnostics: List<Diagnostic> = emptyList(),
    cause: Throwable? = null,
) : Exception(message, cause)

class BuildCancelledException : Exception("Build cancelled")

/** Thrown when the device does not have enough memory/storage to continue. */
class InsufficientResourcesException(message: String) : Exception(message)
