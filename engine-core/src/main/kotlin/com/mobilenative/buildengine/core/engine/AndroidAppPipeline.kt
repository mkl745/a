package com.mobilenative.buildengine.core.engine

import com.mobilenative.buildengine.core.android.Aapt2
import com.mobilenative.buildengine.core.android.AarExtractor
import com.mobilenative.buildengine.core.android.AndroidLibrary
import com.mobilenative.buildengine.core.android.ApkSigning
import com.mobilenative.buildengine.core.android.ApkWriter
import com.mobilenative.buildengine.core.android.DebugKeyManager
import com.mobilenative.buildengine.core.android.Dexer
import com.mobilenative.buildengine.core.android.JavaCompiler
import com.mobilenative.buildengine.core.android.KeystoreLoader
import com.mobilenative.buildengine.core.android.KotlinCompiler
import com.mobilenative.buildengine.core.android.ManifestMerger
import com.mobilenative.buildengine.core.android.RClassGenerator
import com.mobilenative.buildengine.core.android.SigningKey
import com.mobilenative.buildengine.core.gradle.BuildConfigField
import com.mobilenative.buildengine.core.gradle.DepNotation
import com.mobilenative.buildengine.core.gradle.GradleProject
import com.mobilenative.buildengine.core.gradle.ModuleConfig
import com.mobilenative.buildengine.core.gradle.ModuleKind
import com.mobilenative.buildengine.core.gradle.ResValue
import com.mobilenative.buildengine.core.maven.ArtifactType
import com.mobilenative.buildengine.core.maven.ModuleId
import com.mobilenative.buildengine.core.maven.OfflineMavenResolver
import com.mobilenative.buildengine.core.maven.Requested
import com.mobilenative.buildengine.core.model.ArtifactKind
import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildVariant
import com.mobilenative.buildengine.core.model.OutputFormat
import com.mobilenative.buildengine.core.model.SigningConfig
import com.mobilenative.buildengine.core.util.Xml
import com.mobilenative.buildengine.core.util.formatBytes
import com.mobilenative.buildengine.core.util.walkFilesSorted
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Hooks used by the Flutter backend to inject engine artifacts into the Android host app. */
data class PipelineExtras(
    val extraRequests: List<Requested> = emptyList(),
    val extraLibraries: List<AndroidLibrary> = emptyList(),
    /** (path prefix inside assets/, directory) */
    val extraAssets: List<Pair<String, File>> = emptyList(),
    /** abi -> native libraries */
    val extraJniLibs: Map<String, List<File>> = emptyMap(),
    val extraKotlinOrJavaSourceDirs: List<File> = emptyList(),
    /** If set, only these ABIs are packaged under lib/. */
    val abiFilter: Set<String>? = null,
    val defaultMinSdk: Int = 21,
    val outputBaseName: String? = null,
)

/**
 * The Android application build pipeline shared by both backends:
 * dependency resolution → manifest merge → aapt2 compile/link → R/BuildConfig →
 * kotlinc/ECJ → D8 (or R8) → aligned packaging → apksig signing → verification.
 */
class AndroidAppPipeline(
    private val ctx: BuildContext,
    private val project: GradleProject,
    private val app: ModuleConfig,
    private val extras: PipelineExtras = PipelineExtras(),
) {
    private val tc = ctx.toolchain
    private val req = ctx.request
    private val variant = req.variant.id
    private val debug = req.variant == BuildVariant.DEBUG
    private val work = File(req.workDir, "android")
    private val aapt2 = Aapt2(tc, ctx.runner)
    private val kotlinc = KotlinCompiler(tc, ctx.runner, ctx.listener)
    private val javac = JavaCompiler(tc, ctx.runner, ctx.listener)
    private val dexer = Dexer(tc, ctx.runner, ctx.listener)
    private val signing = ApkSigning { ctx.info(it) }

    private class LocalModule(val config: ModuleConfig, val namespace: String?)

    fun build(): List<BuildArtifact> {
        work.mkdirs()
        ctx.stage(0.04f, "Reading project configuration")
        val buildType = app.buildTypes[variant]
        val mainManifest = manifestFile(app, "main") ?: throw BuildException("project", "AndroidManifest.xml not found in ${app.dir}/src/main")
        val namespace = app.namespace ?: AarExtractor.readPackage(mainManifest)
            ?: throw BuildException("project", "No namespace: set android { namespace = \"...\" } in ${app.buildFile?.name ?: "build.gradle"}")
        val applicationId = (app.applicationId ?: namespace) + (buildType?.applicationIdSuffix ?: "")
        val minSdk = app.minSdk ?: extras.defaultMinSdk
        val compileSdk = app.compileSdk ?: tc.compileSdk
        val targetSdk = app.targetSdk ?: compileSdk
        val versionCode = app.versionCode ?: 1
        val versionName = (app.versionName ?: "1.0") + (buildType?.versionNameSuffix ?: "")
        val minify = !debug && (buildType?.minifyEnabled ?: false)
        ctx.info("Module ${app.path}: namespace=$namespace applicationId=$applicationId minSdk=$minSdk targetSdk=$targetSdk " +
            "versionCode=$versionCode versionName=$versionName variant=$variant${if (minify) " (R8)" else ""}")
        if (compileSdk > tc.compileSdk) ctx.warn("Project requests compileSdk $compileSdk; the embedded SDK platform is API ${tc.compileSdk}.")
        if (minSdk > targetSdk) throw BuildException("project", "minSdk ($minSdk) is higher than targetSdk ($targetSdk)")

        // ---- Local modules & unsupported features
        val localModules = collectLocalModules(app)
        checkUnsupported(listOf(app) + localModules.map { it.config })

        // ---- Dependencies
        ctx.stage(0.08f, "Resolving dependencies offline")
        val libs = resolveDependencies(listOf(app) + localModules.map { it.config })
        val allLibs = libs + extras.extraLibraries
        ctx.info("Resolved ${allLibs.size} libraries (${allLibs.count { it.hasResources }} with resources)")
        for (l in allLibs) if (l.minSdk != null && l.minSdk > minSdk) {
            throw BuildException("manifest", "Library ${l.name} requires minSdk ${l.minSdk}, but the app's minSdk is $minSdk. Raise minSdk in the app module.")
        }

        // ---- Manifest
        ctx.stage(0.14f, "Merging AndroidManifest.xml")
        val placeholders = app.defaultManifestPlaceholders + (buildType?.manifestPlaceholders ?: emptyMap())
        val merger = ManifestMerger(applicationId, namespace, placeholders) { ctx.debug(it) }
        val overlays = listOfNotNull(manifestFile(app, variant))
        val libManifestSources = localModules.map { m ->
            AndroidLibrary(m.config.path, m.namespace, manifestFile(m.config, "main")?.let { withPackage(it, m.namespace) }, emptyList(), null, null, null, null)
        } + allLibs
        val merged = merger.merge(mainManifest, overlays, libManifestSources)
        merged.warnings.forEach { ctx.warn(it) }
        merger.validateExported(merged.document, targetSdk)
        val mergedManifest = File(work, "merged/AndroidManifest.xml").apply { parentFile.mkdirs(); writeText(Xml.serialize(merged.document)) }

        // ---- Resources
        ctx.stage(0.2f, "Compiling resources (aapt2)")
        val compiled = ArrayList<File>()
        for ((i, lib) in allLibs.withIndex().reversed()) {
            ctx.cancel.throwIfCancelled()
            if (lib.hasResources) compiled += aapt2.compile(lib.resDir!!, File(work, "res-lib/$i.zip"), cacheable = true)
        }
        for (m in localModules.reversed()) {
            for ((j, dir) in resDirs(m.config).withIndex()) compiled += aapt2.compile(dir, File(work, "res-mod/${m.config.path.replace(':', '_')}-$j.zip"), cacheable = false)
        }
        generatedResValues(app, buildType?.resValues.orEmpty())?.let { compiled += aapt2.compile(it, File(work, "res-app/generated.zip"), cacheable = false) }
        for ((j, dir) in resDirs(app).withIndex()) compiled += aapt2.compile(dir, File(work, "res-app/$j.zip"), cacheable = false)

        ctx.stage(0.3f, "Linking resources (aapt2)")
        val extraPackages = (allLibs.mapNotNull { it.packageName } + localModules.mapNotNull { it.namespace }).filter { it != namespace }.distinct()
        val rTxt = File(work, "R.txt")
        val aaptRules = File(work, "aapt_rules.txt")
        val resApk = File(work, "resources.ap_")
        val linkOpts = Aapt2.LinkOptions(mergedManifest, compiled, resApk, namespace, extraPackages, minSdk, targetSdk, versionCode, versionName,
            debugMode = debug, rTxt = rTxt, proguardRules = aaptRules)
        aapt2.link(linkOpts)
        val resProtoApk = if (req.format == OutputFormat.AAB) File(work, "resources-proto.ap_").also {
            aapt2.link(linkOpts.copy(output = it, protoFormat = true, rTxt = File(work, "R-proto.txt"), proguardRules = File(work, "aapt_rules-proto.txt")))
        } else null

        // ---- Generated classes
        val rJar = File(work, "gen/R.jar")
        RClassGenerator.writeRJar(rTxt, listOf(namespace) + extraPackages, rJar)
        val bcJar = File(work, "gen/BuildConfig.jar")
        val bcSpecs = ArrayList<RClassGenerator.BuildConfigSpec>()
        val bcFields: List<BuildConfigField> = app.defaultBuildConfigFields + buildType?.buildConfigFields.orEmpty()
        if (app.buildConfig || bcFields.isNotEmpty()) bcSpecs += RClassGenerator.BuildConfigSpec(namespace, true, debug, variant, applicationId, versionCode, versionName, bcFields)
        localModules.filter { it.config.buildConfig && it.namespace != null }.forEach {
            bcSpecs += RClassGenerator.BuildConfigSpec(it.namespace!!, false, debug, variant, applicationId, versionCode, versionName, it.config.defaultBuildConfigFields)
        }
        if (bcSpecs.isNotEmpty()) RClassGenerator.writeBuildConfigJar(bcJar, bcSpecs) { ctx.warn(it) }

        // ---- Compile
        val compileJars = allLibs.filter { it.onCompileClasspath }.flatMap { it.classJars }.distinct()
        val generated = listOf(rJar) + listOfNotNull(bcJar.takeIf { it.isFile })
        val moduleJars = ArrayList<File>()
        val totalModules = localModules.size + 1
        for ((idx, m) in (localModules.map { it.config } + app).withIndex()) {
            ctx.stage(0.36f + 0.3f * idx / totalModules, "Compiling ${m.path} (Kotlin/Java)")
            compileModule(m, compileJars + generated + moduleJars, if (m === app) extras.extraKotlinOrJavaSourceDirs else emptyList())?.let { moduleJars += it }
        }

        // ---- Dex
        val runtimeLibJars = allLibs.filter { it.onRuntimeClasspath }.flatMap { it.classJars }.distinct()
        val compileOnlyJars = (compileJars - runtimeLibJars.toSet())
        val dexDir = File(work, "dex")
        val programJars = moduleJars + generated
        var mapping: File? = null
        if (minify) {
            ctx.stage(0.7f, "Shrinking with R8")
            val rules = ArrayList<File>()
            val defaultRules = File(work, "proguard-defaults.txt").apply { writeText(Dexer.DEFAULT_RULES) }
            if (buildType?.proguardFiles.orEmpty().any { it.startsWith("@default:") } || buildType?.proguardFiles.isNullOrEmpty()) rules += defaultRules
            buildType?.proguardFiles.orEmpty().filterNot { it.startsWith("@default:") }.map { File(app.dir, it) }.forEach {
                if (it.isFile) rules += it else ctx.warn("ProGuard file not found: ${it.name}")
            }
            rules += aaptRules
            allLibs.mapNotNull { it.proguardRules }.forEach { rules += it }
            localModules.forEach { m -> File(m.config.dir, "consumer-rules.pro").takeIf { it.isFile }?.let { rules += it } }
            mapping = File(work, "mapping.txt")
            dexer.r8Shrink(programJars + runtimeLibJars, compileOnlyJars, rules, minSdk, dexDir, mapping, work)
        } else {
            ctx.stage(0.7f, "Dexing libraries (cached)")
            val classpathForDesugar = runtimeLibJars + compileOnlyJars
            val predexed = runtimeLibJars.mapIndexed { i, jar ->
                ctx.listener.onProgress(0.7f + 0.12f * i / maxOf(1, runtimeLibJars.size), "Dexing ${jar.name}")
                dexer.predexLibrary(jar, classpathForDesugar, minSdk, debug, work)
            }
            ctx.stage(0.83f, "Dexing project classes (D8)")
            dexer.dexAndMerge(programJars, predexed, classpathForDesugar + programJars, minSdk, debug, dexDir, work)
        }

        // ---- Package
        ctx.stage(0.88f, "Packaging")
        req.outputDir.mkdirs()
        val baseName = extras.outputBaseName ?: (app.dir.canonicalFile.let { if (it.name == "app") it.parentFile.name else it.name }.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        val signingKey = signingKey()
        val artifacts = ArrayList<BuildArtifact>()
        val javaResJars = runtimeLibJars + moduleJars
        if (req.format == OutputFormat.APK) {
            val unsigned = File(work, "unsigned.apk")
            packageApk(unsigned, resApk, dexDir, localModules, allLibs, javaResJars)
            ctx.stage(0.94f, "Signing APK")
            val out = File(req.outputDir, "$baseName-$variant.apk")
            out.delete()
            signing.signApk(unsigned, out, signingKey, minSdk)
            val problems = signing.verify(out, minSdk)
            if (problems.isNotEmpty()) throw BuildException("signing", "Signed APK failed verification:\n" + problems.joinToString("\n"))
            ctx.info("APK: ${out.path} (${formatBytes(out.length())})")
            artifacts += BuildArtifact(out, ArtifactKind.APK, true, "$variant APK signed with ${signingKey.description}")
        } else {
            val unsigned = File(work, "unsigned.aab")
            packageBundle(unsigned, resProtoApk!!, dexDir, localModules, allLibs, javaResJars)
            ctx.stage(0.94f, "Signing app bundle")
            val out = File(req.outputDir, "$baseName-$variant.aab")
            out.delete()
            signing.signBundle(unsigned, out, signingKey)
            ctx.info("AAB: ${out.path} (${formatBytes(out.length())})")
            artifacts += BuildArtifact(out, ArtifactKind.AAB, true, "$variant app bundle signed with ${signingKey.description}")
        }
        mapping?.takeIf { it.isFile }?.let { m ->
            val dst = File(req.outputDir, "$baseName-$variant-mapping.txt")
            m.copyTo(dst, overwrite = true)
            artifacts += BuildArtifact(dst, ArtifactKind.MAPPING, false, "R8 mapping file")
        }
        return artifacts
    }

    // ------------------------------------------------------------------ helpers

    private fun signingKey(): SigningKey = when (val s = req.signing) {
        is SigningConfig.Keystore -> KeystoreLoader.load(s)
        SigningConfig.Debug -> {
            if (!debug) ctx.warn("Release build signed with the debug key (no release keystore configured). Configure a keystore for store uploads.")
            DebugKeyManager(ctx.keysDir).getOrCreate()
        }
    }

    private fun manifestFile(m: ModuleConfig, sourceSet: String): File? {
        m.sourceSets[sourceSet]?.manifest?.let { f -> File(m.dir, f).takeIf { it.isFile }?.let { return it } }
        return File(m.dir, "src/$sourceSet/AndroidManifest.xml").takeIf { it.isFile }
    }

    /** Local library manifests may omit `package` (namespace comes from Gradle); add it for name qualification. */
    private fun withPackage(manifest: File, namespace: String?): File {
        if (namespace == null) return manifest
        val doc = Xml.parse(manifest, namespaceAware = true)
        if (doc.documentElement.getAttribute("package").isNotBlank()) return manifest
        doc.documentElement.setAttribute("package", namespace)
        return File(work, "lib-manifests/${namespace}.xml").apply { parentFile.mkdirs(); writeText(Xml.serialize(doc)) }
    }

    private fun dirsFor(m: ModuleConfig, kind: String, defaults: List<String>): List<File> {
        val out = ArrayList<File>()
        for (ss in listOf("main", variant)) {
            val custom = m.sourceSets[ss]?.let { s ->
                when (kind) { "java" -> s.java; "kotlin" -> s.kotlin; "res" -> s.res; "assets" -> s.assets; "jniLibs" -> s.jniLibs; else -> emptyList() }
            }.orEmpty()
            if (custom.isNotEmpty()) custom.forEach { out += File(m.dir, it) }
            defaults.forEach { out += File(m.dir, "src/$ss/$it") }
        }
        return out.filter { it.isDirectory }.distinctBy { it.canonicalPath }
    }

    private fun resDirs(m: ModuleConfig) = dirsFor(m, "res", listOf("res"))

    private fun generatedResValues(m: ModuleConfig, variantValues: List<ResValue>): File? {
        val all = m.defaultResValues + variantValues
        if (all.isEmpty()) return null
        val dir = File(work, "gen-res/values")
        dir.mkdirs()
        File(dir, "gradle_res_values.xml").writeText(buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n")
            all.associateBy { it.type to it.name }.values.forEach {
                append("    <${it.type} name=\"${Xml.escape(it.name)}\">${Xml.escape(it.value)}</${it.type}>\n")
            }
            append("</resources>\n")
        })
        return dir.parentFile
    }

    private fun collectLocalModules(root: ModuleConfig): List<LocalModule> {
        val ordered = LinkedHashMap<String, LocalModule>()
        fun visit(m: ModuleConfig, stack: Set<String>) {
            for (d in activeDeps(m)) {
                val ref = d.notation as? DepNotation.ProjectRef ?: continue
                if (ref.path in stack) throw BuildException("project", "Circular module dependency: ${stack.joinToString(" -> ")} -> ${ref.path}")
                val dep = project.modules[ref.path] ?: throw BuildException("project", "Module ${ref.path} referenced by ${m.path} is not included in settings.gradle")
                visit(dep, stack + ref.path)
                if (!ordered.containsKey(dep.path)) {
                    val ns = dep.namespace ?: manifestFile(dep, "main")?.let { AarExtractor.readPackage(it) }
                    if (dep.kind == ModuleKind.ANDROID_LIBRARY && ns == null) throw BuildException("project", "Module ${dep.path} has no namespace")
                    ordered[dep.path] = LocalModule(dep, ns)
                }
            }
        }
        visit(root, setOf(root.path))
        return ordered.values.toList()
    }

    private val compileConfs get() = setOf("implementation", "api", "compile", "compileOnly", "${variant}Implementation", "${variant}Api", "${variant}CompileOnly")
    private val runtimeConfs get() = setOf("implementation", "api", "compile", "runtimeOnly", "${variant}Implementation", "${variant}Api", "${variant}RuntimeOnly")

    private fun activeDeps(m: ModuleConfig) = m.dependencies.filter { it.configuration in compileConfs || it.configuration in runtimeConfs }

    private fun checkUnsupported(modules: List<ModuleConfig>) {
        val problems = ArrayList<String>()
        for (m in modules) {
            val ap = m.dependencies.filter { it.configuration in setOf("kapt", "ksp", "annotationProcessor") }
            if (ap.isNotEmpty()) problems += "${m.path}: annotation processors (${ap.joinToString { it.notation.toString() }}) via ${ap.map { it.configuration }.distinct().joinToString()} are not supported on-device"
            if (m.dataBinding) problems += "${m.path}: data binding is not supported"
            if (m.viewBinding) problems += "${m.path}: view binding code generation is not supported; use findViewById or Compose"
            if (m.coreLibraryDesugaring) problems += "${m.path}: core library desugaring is not supported; raise minSdk or disable isCoreLibraryDesugaringEnabled"
            if (File(m.dir, "src/main/aidl").walkFilesSorted { it.extension == "aidl" }.isNotEmpty()) problems += "${m.path}: AIDL files are not supported"
            if (File(m.dir, "src/main/cpp").isDirectory || File(m.dir, "CMakeLists.txt").isFile) problems += "${m.path}: native C/C++ (externalNativeBuild) is not supported; ship prebuilt .so files in src/main/jniLibs"
            m.dependencies.filter { it.notation is DepNotation.Unsupported && (it.configuration in compileConfs || it.configuration in runtimeConfs) }
                .forEach { problems += "${m.path}: cannot interpret dependency '${(it.notation as DepNotation.Unsupported).expression}'" }
            if (m.kind == ModuleKind.UNKNOWN && m !== app) problems += "${m.path}: unknown module type (plugins: ${m.plugins.joinToString()})"
            m.warnings.forEach { ctx.warn(it) }
        }
        if (problems.isNotEmpty()) throw BuildException("project", "The project uses features this offline engine cannot build:\n - " + problems.joinToString("\n - "))
    }

    private fun resolveDependencies(modules: List<ModuleConfig>): List<AndroidLibrary> {
        val resolver = OfflineMavenResolver(tc.mavenRepositories)
        val roots = ArrayList<Requested>()
        val managed = HashMap<ModuleId, String>()
        val localLibs = ArrayList<AndroidLibrary>()
        val extractor = AarExtractor(tc.cacheDir)
        for (m in modules) {
            for (d in activeDeps(m)) {
                val compile = d.configuration in compileConfs
                val runtime = d.configuration in runtimeConfs
                when (val n = d.notation) {
                    is DepNotation.Module -> roots += Requested(ModuleId(n.group, n.name), n.version?.removeSuffix("!!"), n.version?.endsWith("!!") == true,
                        n.classifier, n.extension, n.excludes.toSet(), n.transitive, runtime, compile)
                    is DepNotation.Platform -> managed.putAll(resolver.readPlatform(ModuleId(n.module.group, n.module.name), n.module.version))
                    is DepNotation.Files -> n.paths.map { File(m.dir, it) }.forEach { f ->
                        if (!f.isFile) throw BuildException("dependencies", "Local file dependency not found: $f")
                        localLibs += localLibrary(f, extractor, compile, runtime)
                    }
                    is DepNotation.FileTree -> {
                        val dir = File(m.dir, n.dir)
                        val inc = n.includes.map { globToRegex(it) }
                        val exc = n.excludes.map { globToRegex(it) }
                        dir.walkFilesSorted { f -> val rel = f.relativeTo(dir).invariantSeparatorsPath; inc.any { it.matches(rel) } && exc.none { it.matches(rel) } }
                            .forEach { localLibs += localLibrary(it, extractor, compile, runtime) }
                    }
                    else -> Unit
                }
            }
        }
        // Kotlin standard library (KGP adds it implicitly).
        if (modules.any { it.isKotlin } || extras.extraKotlinOrJavaSourceDirs.isNotEmpty()) {
            val stdlib = ModuleId("org.jetbrains.kotlin", "kotlin-stdlib")
            val distVersion = tc.kotlin.version?.substringBefore('-')
            if (roots.none { it.id == stdlib }) {
                val v = distVersion?.takeIf { resolver.availableVersions(stdlib).contains(it) } ?: resolver.availableVersions(stdlib).lastOrNull()
                if (v != null) roots += Requested(stdlib, v) else localLibs += AndroidLibrary("kotlin-stdlib (toolchain)", null, null, listOf(tc.kotlin.stdlib), null, null, null, null)
            }
        }
        roots += extras.extraRequests
        val resolved = if (roots.isEmpty()) emptyList() else resolver.resolve(roots, managed)
        resolver.warnings.forEach { ctx.debug(it) }
        val out = ArrayList<AndroidLibrary>()
        for (r in resolved) {
            ctx.debug("  ${r.coordinate} (${r.type.name.lowercase()})")
            when (r.type) {
                ArtifactType.AAR -> out += extractor.extract(r.file!!, r.coordinate, r.onCompileClasspath, r.onRuntimeClasspath)
                ArtifactType.JAR -> out += AndroidLibrary(r.coordinate, null, null, listOf(r.file!!), null, null, null, null, r.onCompileClasspath, r.onRuntimeClasspath)
                ArtifactType.NONE -> Unit
            }
        }
        return localLibs + out
    }

    private fun localLibrary(f: File, extractor: AarExtractor, compile: Boolean, runtime: Boolean): AndroidLibrary = when (f.extension.lowercase()) {
        "aar" -> extractor.extract(f, f.name, compile, runtime)
        "jar" -> AndroidLibrary(f.name, null, null, listOf(f), null, null, null, null, compile, runtime)
        else -> throw BuildException("dependencies", "Unsupported local dependency type: ${f.name}")
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            val c = glob[i]
            when {
                c == '*' && glob.startsWith("**/", i) -> { sb.append("(?:.*/)?"); i += 3; continue }
                c == '*' && glob.startsWith("**", i) -> { sb.append(".*"); i += 2; continue }
                c == '*' -> sb.append("[^/]*")
                c == '?' -> sb.append("[^/]")
                else -> sb.append(Regex.escape(c.toString()))
            }
            i++
        }
        return Regex(sb.toString())
    }

    /** Compiles one module; returns a jar of its classes (or null if it has no sources). */
    private fun compileModule(m: ModuleConfig, classpath: List<File>, extraSourceDirs: List<File>): File? {
        val roots = (dirsFor(m, "java", listOf("java")) + dirsFor(m, "kotlin", listOf("kotlin")) + extraSourceDirs).distinctBy { it.canonicalPath }
        val ktFiles = roots.flatMap { r -> r.walkFilesSorted { it.extension == "kt" } }.distinctBy { it.canonicalPath }
        val javaFiles = roots.flatMap { r -> r.walkFilesSorted { it.extension == "java" } }.distinctBy { it.canonicalPath }
        if (ktFiles.isEmpty() && javaFiles.isEmpty()) return null
        val tag = m.path.trim(':').replace(':', '_').ifEmpty { "root" }
        val classesDir = File(work, "classes/$tag")
        val jvmTarget = m.jvmTarget ?: "17"
        if (ktFiles.isNotEmpty()) {
            kotlinc.compile(KotlinCompiler.Options(
                sources = ktFiles,
                javaSourceRoots = if (javaFiles.isNotEmpty()) roots else emptyList(),
                classpath = classpath,
                output = classesDir,
                moduleName = (if (m === app) "app" else tag) + "_$variant",
                jvmTarget = jvmTarget,
                compose = m.compose,
                parcelize = m.plugins.any { it.contains("parcelize") },
                serialization = m.plugins.any { it.contains("serialization") },
                workDir = work,
            ))
        }
        if (javaFiles.isNotEmpty()) {
            javac.compile(javaFiles, classpath + listOf(classesDir).filter { it.isDirectory }, classesDir, jvmTarget, work, tag)
        }
        val jar = File(work, "module-jars/$tag.jar")
        jarDirectory(classesDir, jar)
        return jar
    }

    private fun jarDirectory(dir: File, jar: File) {
        jar.parentFile.mkdirs()
        JarOutputStream(FileOutputStream(jar).buffered()).use { out ->
            dir.walkFilesSorted().forEach { f ->
                val e = JarEntry(f.relativeTo(dir).invariantSeparatorsPath)
                e.time = 0
                out.putNextEntry(e)
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
    }

    private fun isJavaResource(name: String): Boolean {
        if (name.endsWith("/") || name.endsWith(".class")) return false
        val upper = name.uppercase()
        if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC") ||
                upper == "META-INF/MANIFEST.MF" || upper.startsWith("META-INF/MAVEN/") || upper.startsWith("META-INF/VERSIONS/") ||
                upper.endsWith("LICENSE") || upper.endsWith("LICENSE.TXT") || upper.endsWith("NOTICE") || upper.endsWith("NOTICE.TXT") ||
                upper.endsWith(".KOTLIN_MODULE") || upper.startsWith("META-INF/PROGUARD/") || upper.startsWith("META-INF/COM.ANDROID.TOOLS/"))) return false
        if (name.endsWith(".kotlin_metadata") || name == "module-info.class" || name.endsWith("/module-info.class")) return false
        if (name.startsWith("lib/") || name.startsWith("res/") || name.startsWith("assets/") || name == "AndroidManifest.xml" || name == "resources.arsc") return false
        if (name.endsWith(".java") || name.endsWith(".kt")) return false
        return true
    }

    private fun forEachPayload(
        dexDir: File, localModules: List<LocalModule>, libs: List<AndroidLibrary>, javaResJars: List<File>,
        add: (name: String, file: File) -> Unit, addFromJar: (name: String, zip: File) -> Unit, has: (String) -> Boolean,
    ) {
        dexDir.listFiles { f -> f.name.endsWith(".dex") }?.sortedBy { it.name.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 0 }?.forEach { add(it.name, it) }
        // Assets: app > local modules > libraries > extras (first wins)
        val assetSources = ArrayList<Pair<String, File>>()
        dirsFor(app, "assets", listOf("assets")).forEach { assetSources += "" to it }
        localModules.forEach { m -> dirsFor(m.config, "assets", listOf("assets")).forEach { assetSources += "" to it } }
        libs.mapNotNull { it.assetsDir }.forEach { assetSources += "" to it }
        assetSources += extras.extraAssets
        for ((prefix, dir) in assetSources) dir.walkFilesSorted { !it.name.startsWith(".") }.forEach { f ->
            val name = "assets/" + (if (prefix.isEmpty()) "" else "$prefix/") + f.relativeTo(dir).invariantSeparatorsPath
            if (!has(name)) add(name, f)
        }
        // Native libraries (Flutter passes its own filter; otherwise honour ndk.abiFilters like AGP)
        val abiFilter: Set<String>? = extras.abiFilter ?: app.abiFilters.takeIf { it.isNotEmpty() }
        val jniSources = ArrayList<File>()
        jniSources += dirsFor(app, "jniLibs", listOf("jniLibs"))
        localModules.forEach { m -> jniSources += dirsFor(m.config, "jniLibs", listOf("jniLibs")) }
        libs.mapNotNull { it.jniDir }.forEach { jniSources += it }
        for (dir in jniSources) dir.walkFilesSorted { it.extension == "so" }.forEach { f ->
            val rel = f.relativeTo(dir).invariantSeparatorsPath
            val abi = rel.substringBefore('/')
            if (abiFilter != null && abi !in abiFilter) return@forEach
            val name = "lib/$rel"
            if (!has(name)) add(name, f)
        }
        for ((abi, files) in extras.extraJniLibs) {
            if (abiFilter != null && abi !in abiFilter) continue
            files.forEach { f -> val name = "lib/$abi/${f.name}"; if (!has(name)) add(name, f) }
        }
        // Java resources
        for (jar in javaResJars) addFromJar("", jar)
    }

    private fun packageApk(out: File, resApk: File, dexDir: File, localModules: List<LocalModule>, libs: List<AndroidLibrary>, javaResJars: List<File>) {
        out.delete()
        ApkWriter(out, File(work, "tmp"), ctx.cancel).use { w ->
            w.addZipEntries(resApk)
            forEachPayload(dexDir, localModules, libs, javaResJars,
                add = { name, f -> w.addFile(name, f) },
                addFromJar = { _, jar -> w.addZipEntries(jar) { n -> n.takeIf { isJavaResource(it) && !w.contains(it) } } },
                has = { w.contains(it) })
        }
    }

    private fun packageBundle(out: File, resProtoApk: File, dexDir: File, localModules: List<LocalModule>, libs: List<AndroidLibrary>, javaResJars: List<File>) {
        out.delete()
        ApkWriter(out, File(work, "tmp"), ctx.cancel).use { w ->
            // BundleConfig.pb: BundleConfig { bundletool: Bundletool { version: "1.17.2" } }
            val version = "1.17.2".toByteArray()
            val inner = byteArrayOf(0x12, version.size.toByte()) + version
            w.addBytes("BundleConfig.pb", byteArrayOf(0x0a, inner.size.toByte()) + inner, compress = true)
            w.addZipEntries(resProtoApk) { n ->
                when {
                    n == "AndroidManifest.xml" -> "base/manifest/AndroidManifest.xml"
                    n == "resources.pb" -> "base/resources.pb"
                    n.startsWith("res/") -> "base/$n"
                    else -> "base/root/$n"
                }
            }
            forEachPayload(dexDir, localModules, libs, javaResJars,
                add = { name, f -> w.addFile(if (name.endsWith(".dex")) "base/dex/$name" else "base/$name", f) },
                addFromJar = { _, jar -> w.addZipEntries(jar) { n -> ("base/root/$n").takeIf { isJavaResource(n) && !w.contains(it) } } },
                has = { w.contains("base/$it") })
        }
    }
}
