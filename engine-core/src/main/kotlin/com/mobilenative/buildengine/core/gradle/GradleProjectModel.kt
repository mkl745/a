package com.mobilenative.buildengine.core.gradle

import java.io.File
import java.util.Properties

enum class ModuleKind { APPLICATION, ANDROID_LIBRARY, JVM_LIBRARY, UNKNOWN }

sealed class DepNotation {
    data class Module(
        val group: String,
        val name: String,
        val version: String?,
        val classifier: String? = null,
        val extension: String? = null,
        val excludes: List<Pair<String?, String?>> = emptyList(),
        val transitive: Boolean = true,
    ) : DepNotation() {
        override fun toString() = "$group:$name${version?.let { ":$it" } ?: ""}"
    }
    data class Platform(val module: Module) : DepNotation()
    data class ProjectRef(val path: String) : DepNotation()
    data class Files(val paths: List<String>) : DepNotation()
    data class FileTree(val dir: String, val includes: List<String>, val excludes: List<String>) : DepNotation()
    data class Unsupported(val expression: String) : DepNotation()
}

data class DeclaredDependency(val configuration: String, val notation: DepNotation)

data class BuildConfigField(val type: String, val name: String, val value: String)
data class ResValue(val type: String, val name: String, val value: String)

data class BuildTypeConfig(
    val name: String,
    val minifyEnabled: Boolean? = null,
    val shrinkResources: Boolean? = null,
    val debuggable: Boolean? = null,
    val applicationIdSuffix: String? = null,
    val versionNameSuffix: String? = null,
    val proguardFiles: List<String> = emptyList(),
    val buildConfigFields: List<BuildConfigField> = emptyList(),
    val resValues: List<ResValue> = emptyList(),
    val manifestPlaceholders: Map<String, String> = emptyMap(),
    /** Name of the signingConfig referenced (e.g. "debug" in the Flutter template). */
    val signingConfig: String? = null,
)

data class SourceSetDirs(
    val java: List<String> = emptyList(),
    val kotlin: List<String> = emptyList(),
    val res: List<String> = emptyList(),
    val assets: List<String> = emptyList(),
    val jniLibs: List<String> = emptyList(),
    val manifest: String? = null,
)

data class ModuleConfig(
    val path: String,
    val dir: File,
    val buildFile: File?,
    val kind: ModuleKind,
    val plugins: Set<String>,
    val namespace: String?,
    val applicationId: String?,
    val compileSdk: Int?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val versionCode: Int?,
    val versionName: String?,
    val compose: Boolean,
    val buildConfig: Boolean,
    val viewBinding: Boolean,
    val dataBinding: Boolean,
    val jvmTarget: String?,
    val coreLibraryDesugaring: Boolean,
    val defaultBuildConfigFields: List<BuildConfigField>,
    val defaultResValues: List<ResValue>,
    val defaultManifestPlaceholders: Map<String, String>,
    val buildTypes: Map<String, BuildTypeConfig>,
    val dependencies: List<DeclaredDependency>,
    val sourceSets: Map<String, SourceSetDirs>,
    val warnings: List<String>,
    /** `defaultConfig { ndk { abiFilters ... } }`; empty = package every ABI found (AGP default). */
    val abiFilters: Set<String> = emptySet(),
) {
    val isKotlin: Boolean get() = plugins.any { it.startsWith("org.jetbrains.kotlin") || it == "kotlin-android" } ||
        dir.resolve("src/main/kotlin").isDirectory || dir.resolve("src/main/java").walkTopDown().any { it.extension == "kt" }
}

data class GradleProject(
    val rootDir: File,
    val modules: Map<String, ModuleConfig>,
    val catalog: VersionCatalog,
    val gradleProperties: Properties,
) {
    val appModule: ModuleConfig?
        get() = modules.values.firstOrNull { it.kind == ModuleKind.APPLICATION }
}
