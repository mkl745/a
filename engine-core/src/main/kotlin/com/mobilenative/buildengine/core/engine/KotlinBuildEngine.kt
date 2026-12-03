package com.mobilenative.buildengine.core.engine

import com.mobilenative.buildengine.core.gradle.GradleProjectParser
import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildType

/**
 * Kotlin / native Android backend. Reads the Gradle project model (settings, module build
 * scripts, version catalog) and builds the application module with the on-device
 * toolchain (aapt2, kotlinc, ECJ, D8/R8, apksig) — see [AndroidAppPipeline].
 */
class KotlinBuildEngine : BuildEngine {
    override val type = BuildType.KOTLIN_ANDROID

    override fun build(ctx: BuildContext): List<BuildArtifact> {
        ctx.stage(0.01f, "Analyzing Gradle project")
        val parser = GradleProjectParser(ctx.request.projectDir)
        val project = parser.parse()
        parser.warnings().distinct().forEach { ctx.warn(it) }
        if (project.modules.isEmpty()) throw BuildException("project", "No Gradle modules found in ${ctx.request.projectDir.name}. " +
            "Select the folder that contains settings.gradle(.kts).")
        ctx.info("Modules: " + project.modules.values.joinToString { "${it.path} (${it.kind.name.lowercase()})" })
        val app = project.appModule ?: throw BuildException("project",
            "No Android application module found (a module applying com.android.application).")
        return AndroidAppPipeline(ctx, project, app).build()
    }
}
