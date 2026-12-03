package com.mobilenative.buildengine.core.engine

import com.mobilenative.buildengine.core.android.AndroidLibrary
import com.mobilenative.buildengine.core.android.AarExtractor
import com.mobilenative.buildengine.core.flutter.DartPackage
import com.mobilenative.buildengine.core.flutter.FlutterAssets
import com.mobilenative.buildengine.core.flutter.PubResolver
import com.mobilenative.buildengine.core.gradle.GradleProjectParser
import com.mobilenative.buildengine.core.maven.ModuleId
import com.mobilenative.buildengine.core.maven.OfflineMavenResolver
import com.mobilenative.buildengine.core.maven.Requested
import com.mobilenative.buildengine.core.model.BuildArtifact
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.BuildVariant
import com.mobilenative.buildengine.core.process.DiagnosticParsers
import com.mobilenative.buildengine.core.process.ProcessSpec
import com.mobilenative.buildengine.core.util.yMap
import com.mobilenative.buildengine.core.util.yStr
import java.io.File
import java.util.zip.ZipFile

/**
 * Flutter backend. Reproduces what `flutter build apk` does, using only embedded tools:
 *
 *  1. offline package resolution (pubspec.lock + bundled pub cache) → package_config.json
 *  2. Dart → kernel with the frontend server (debug: JIT kernel; release: AOT/TFA kernel)
 *  3. release only: kernel → `libapp.so` per target ABI with gen_snapshot (app-aot-elf)
 *  4. flutter_assets (assets, fonts, AssetManifest.bin, FontManifest.json, NOTICES.Z)
 *  5. GeneratedPluginRegistrant (+ Dart plugin registrant) and Android plugin sources
 *  6. the Android host app (`android/`) through the shared [AndroidAppPipeline], with the
 *     Flutter embedding jar and `libflutter.so` from the offline Maven repository.
 *
 * If the embedded toolchain does not include a working Flutter/Dart toolchain for this
 * device, the build stops with an explicit error — there is no fallback.
 */
class FlutterBuildEngine : BuildEngine {
    override val type = BuildType.FLUTTER

    private val abiToMaven = mapOf("arm64-v8a" to "arm64_v8a", "armeabi-v7a" to "armeabi_v7a", "x86_64" to "x86_64")

    override fun build(ctx: BuildContext): List<BuildArtifact> {
        val tc = ctx.toolchain
        val req = ctx.request
        val flutter = tc.flutter ?: throw BuildException("toolchain",
            "The Flutter backend is not available: " + (tc.flutterUnavailableReason ?: "this build of the app does not embed a Flutter/Dart toolchain") +
                ". See docs/TOOLCHAIN.md for how to bundle Android-host builds of the Dart VM, frontend server and gen_snapshot.")
        val release = req.variant == BuildVariant.RELEASE
        val mode = if (release) "release" else "debug"
        val work = File(req.workDir, "flutter").apply { mkdirs() }

        // ---- Project layout
        ctx.stage(0.01f, "Analyzing Flutter project")
        val projectDir = findFlutterRoot(req.projectDir)
        val androidDir = File(projectDir, "android")
        if (!File(androidDir, "app").isDirectory) {
            throw BuildException("project", "No android/app directory. Create the Android host project (flutter create --platforms=android .) before importing.")
        }
        val abis = req.targetAbis.filter { it in abiToMaven }.distinct()
        if (abis.isEmpty()) throw BuildException("setup", "No supported target ABI requested (supported: ${abiToMaven.keys.joinToString()})")
        checkTool("Dart frontend server", flutter.frontendServerCommand.firstOrNull()?.let(::File))
        val patchedSdk = if (release) flutter.patchedSdkRelease else flutter.patchedSdkDebug
        if (!File(patchedSdk, "platform_strong.dill").isFile) throw BuildException("toolchain", "Embedded Flutter SDK is incomplete: ${patchedSdk.name}/platform_strong.dill missing")
        if (release) for (abi in abis) checkTool("gen_snapshot for $abi", flutter.genSnapshot[abi])

        // ---- Packages
        ctx.stage(0.04f, "Resolving Dart packages offline")
        val pub = PubResolver(flutter.sdkRoot, flutter.pubCaches, { ctx.info(it) }, { ctx.warn(it) })
        val packages = pub.resolve(projectDir)
        val root = packages.first()
        val packageConfig = File(work, ".dart_tool/package_config.json")
        pub.writePackageConfig(packages, packageConfig)
        if (root.pubspec.yMap("flutter")?.get("generate")?.toString() == "true") {
            ctx.warn("flutter: generate: true — gen-l10n is not run on device; generated localization sources must be present in the project.")
        }

        // ---- Plugins
        val plugins = packages.drop(1).mapNotNull { androidPlugin(it) }
        if (plugins.isNotEmpty()) ctx.info("Android plugins: " + plugins.joinToString { it.pkg.name })
        val genJava = File(work, "gen/java").apply { mkdirs() }
        writeJavaRegistrant(genJava, plugins)
        val dartRegistrant = writeDartRegistrant(work, plugins)

        // ---- Dart → kernel
        val mainDart = File(projectDir, "lib/main.dart")
        if (!mainDart.isFile) throw BuildException("project", "lib/main.dart not found")
        val dill = File(work, "app.dill")
        ctx.stage(0.08f, "Compiling Dart (${if (release) "AOT kernel" else "JIT kernel"})")
        val cmd = flutter.frontendServerCommand + buildList {
            add("--sdk-root"); add(patchedSdk.path + "/")
            add("--target=flutter")
            add("--no-print-incremental-dependencies")
            if (release) {
                addAll(listOf("-Ddart.vm.profile=false", "-Ddart.vm.product=true",
                    "--delete-tostring-package-uri=dart:ui", "--delete-tostring-package-uri=package:flutter",
                    "--aot", "--tfa", "--target-os", "android"))
            } else {
                addAll(listOf("-Ddart.vm.profile=false", "-Ddart.vm.product=false", "--enable-asserts", "--track-creation-locations"))
            }
            add("--packages"); add(packageConfig.path)
            add("--output-dill"); add(dill.path)
            add("--depfile"); add(File(work, "kernel.d").path)
            if (dartRegistrant != null) {
                val uri = dartRegistrant.toURI().toString()
                add("--source"); add(uri)
                add("--source"); add("package:flutter/src/dart_plugin_registrant.dart")
                add("-Dflutter.dart_plugin_registrant=$uri")
            }
            add("--verbosity=error")
            add(mainDart.toURI().toString())
        }
        val fsOut = ctx.runner.runChecked(ProcessSpec(cmd, work, flutter.env, "dart"), DiagnosticParsers.dartFrontend, stage = "dart")
        if (!dill.isFile || dill.length() == 0L || fsOut.output.any { it.startsWith("result ") && it.contains("errors") }) {
            throw BuildException("dart", "Dart compilation failed", fsOut.diagnostics)
        }

        // ---- AOT
        val jniLibs = LinkedHashMap<String, MutableList<File>>()
        if (release) {
            for ((i, abi) in abis.withIndex()) {
                ctx.stage(0.2f + 0.15f * i / abis.size, "Generating AOT snapshot ($abi)")
                val outSo = File(work, "aot/$abi/libapp.so").apply { parentFile.mkdirs() }
                val args = buildList {
                    add(flutter.genSnapshot[abi]!!.path)
                    add("--deterministic")
                    add("--snapshot_kind=app-aot-elf")
                    add("--elf=${outSo.path}")
                    add("--strip")
                    if (abi == "armeabi-v7a") add("--no-use-integer-division")
                    add(dill.path)
                }
                ctx.runner.runChecked(ProcessSpec(args, work, flutter.env, "gen_snapshot"), stage = "aot")
                if (!outSo.isFile) throw BuildException("aot", "gen_snapshot produced no output for $abi")
                jniLibs.getOrPut(abi) { ArrayList() } += outSo
            }
        }

        // ---- Assets
        ctx.stage(0.36f, "Bundling Flutter assets")
        val assetsRoot = File(work, "assets")
        val flutterAssets = File(assetsRoot, "flutter_assets")
        val result = FlutterAssets(flutter) { ctx.warn(it) }.assemble(root, packages, flutterAssets)
        if (!release) {
            dill.copyTo(File(flutterAssets, "kernel_blob.bin"), overwrite = true)
            flutter.vmSnapshotData.copyTo(File(flutterAssets, "vm_snapshot_data"), overwrite = true)
            flutter.isolateSnapshotData.copyTo(File(flutterAssets, "isolate_snapshot_data"), overwrite = true)
        }
        ctx.info("flutter_assets: ${result.assetCount} files, ${result.fontFamilies} font families")

        // ---- Engine artifacts (offline Maven: io.flutter:*)
        val engineVer = "1.0.0-${flutter.engineVersion}"
        val resolver = OfflineMavenResolver(tc.mavenRepositories)
        for (abi in abis) {
            val id = ModuleId("io.flutter", "${abiToMaven[abi]}_$mode")
            val jar = resolver.resolve(listOf(Requested(id, engineVer)), emptyMap()).firstOrNull { it.id == id }?.file
                ?: throw BuildException("dependencies", "Flutter engine $id:$engineVer not found in the embedded Maven repository")
            val so = File(work, "engine/$abi/libflutter.so").apply { parentFile.mkdirs() }
            ZipFile(jar).use { z ->
                val e = z.getEntry("lib/$abi/libflutter.so") ?: throw BuildException("dependencies", "${jar.name} does not contain lib/$abi/libflutter.so")
                z.getInputStream(e).use { input -> so.outputStream().use { input.copyTo(it) } }
            }
            jniLibs.getOrPut(abi) { ArrayList() } += so
        }

        // ---- Android host app
        ctx.stage(0.4f, "Building Android host app")
        val parser = GradleProjectParser(androidDir)
        val project = parser.parse()
        parser.warnings().distinct().forEach { ctx.debug("gradle: $it") }
        val app0 = project.appModule ?: throw BuildException("project", "android/app is not an Android application module")
        val (versionName, versionCode) = pubspecVersion(root.pubspec.yStr("version"))
        val app = app0.copy(
            minSdk = app0.minSdk ?: FLUTTER_DEFAULT_MIN_SDK,
            compileSdk = app0.compileSdk ?: tc.compileSdk,
            targetSdk = app0.targetSdk ?: tc.compileSdk,
            versionCode = app0.versionCode ?: versionCode,
            versionName = app0.versionName ?: versionName,
            defaultManifestPlaceholders = mapOf("applicationName" to "android.app.Application") + app0.defaultManifestPlaceholders,
        )
        val rules = File(work, "flutter-proguard-rules.pro").apply { writeText(FLUTTER_PROGUARD_RULES) }
        val pluginLibs = plugins.map { p ->
            AndroidLibrary("flutter-plugin:${p.pkg.name}", p.namespace, p.manifest, emptyList(), p.resDir, null, null, null)
        } + AndroidLibrary("flutter-rules", null, null, emptyList(), null, null, null, rules)
        val extras = PipelineExtras(
            extraRequests = listOf(Requested(ModuleId("io.flutter", "flutter_embedding_$mode"), engineVer)) + plugins.flatMap { it.mavenDeps },
            extraLibraries = pluginLibs,
            extraAssets = listOf("" to assetsRoot),
            extraJniLibs = jniLibs,
            extraKotlinOrJavaSourceDirs = listOf(genJava) + plugins.flatMap { it.sourceDirs },
            abiFilter = abis.toSet(),
            defaultMinSdk = FLUTTER_DEFAULT_MIN_SDK,
            outputBaseName = root.name,
        )
        return AndroidAppPipeline(ctx, project, app, extras).build()
    }

    private fun checkTool(name: String, f: File?) {
        if (f == null || !f.isFile) throw BuildException("toolchain", "$name is missing from the embedded toolchain (${f?.path ?: "not configured"})")
        if (!f.canExecute() && !f.name.endsWith(".snapshot") && !f.name.endsWith(".jar")) {
            throw BuildException("toolchain", "$name is not executable: ${f.path}")
        }
    }

    private fun findFlutterRoot(dir: File): File {
        if (File(dir, "pubspec.yaml").isFile) return dir
        val sub = dir.listFiles().orEmpty().filter { it.isDirectory && File(it, "pubspec.yaml").isFile && File(it, "android").isDirectory }
        return sub.singleOrNull() ?: throw BuildException("project", "pubspec.yaml not found — select the root folder of a Flutter project.")
    }

    private class Plugin(
        val pkg: DartPackage,
        val pluginClass: String?,
        val androidPackage: String?,
        val dartPluginClass: String?,
        val dartFile: String?,
        val namespace: String?,
        val manifest: File?,
        val resDir: File?,
        val sourceDirs: List<File>,
        val mavenDeps: List<Requested>,
    )

    private fun androidPlugin(p: DartPackage): Plugin? {
        val plugin = p.pubspec.yMap("flutter")?.yMap("plugin") ?: return null
        val android = plugin.yMap("platforms")?.yMap("android")
        val pluginClass = android?.yStr("pluginClass") ?: plugin.yStr("pluginClass")?.takeIf { android == null && plugin.yStr("androidPackage") != null }
        val pkgName = android?.yStr("package") ?: plugin.yStr("androidPackage")
        val dartPluginClass = android?.yStr("dartPluginClass")
        if (pluginClass == null && dartPluginClass == null) return null
        val androidDir = File(p.root, "android")
        val main = File(androidDir, "src/main")
        val sourceDirs = listOf("java", "kotlin").map { File(main, it) }.filter { it.isDirectory }
        if (pluginClass != null && sourceDirs.isEmpty()) {
            throw BuildException("plugins", "Plugin ${p.name} declares $pluginClass but has no Android sources in ${main.path}")
        }
        val buildFile = listOf("build.gradle.kts", "build.gradle").map { File(androidDir, it) }.firstOrNull { it.isFile }
        val script = buildFile?.readText().orEmpty()
        val namespace = Regex("""namespace\s*=?\s*["']([\w.]+)["']""").find(script)?.groupValues?.get(1)
            ?: File(main, "AndroidManifest.xml").takeIf { it.isFile }?.let { AarExtractor.readPackage(it) } ?: pkgName
        val deps = Regex("""(?:implementation|api)\s*\(?\s*["']([\w.\-]+):([\w.\-]+):([\w.\-+\[\],() ]+)["']""").findAll(script).map {
            Requested(ModuleId(it.groupValues[1], it.groupValues[2]), it.groupValues[3])
        }.toList()
        if (Regex("""\b(kapt|ksp|annotationProcessor)\b""").containsMatchIn(script)) {
            throw BuildException("plugins", "Plugin ${p.name} uses annotation processing, which the on-device engine does not support")
        }
        if (Regex("""externalNativeBuild|ndkBuild|cmake\s*\{""").containsMatchIn(script)) {
            throw BuildException("plugins", "Plugin ${p.name} builds native C/C++ code (CMake/ndk-build), which is not supported on device")
        }
        return Plugin(p, pluginClass, pkgName, dartPluginClass, android?.yStr("dartFileName"), namespace,
            File(main, "AndroidManifest.xml").takeIf { it.isFile }, File(main, "res").takeIf { it.isDirectory }, sourceDirs, deps)
    }

    private fun writeJavaRegistrant(dir: File, plugins: List<Plugin>) {
        val body = plugins.filter { it.pluginClass != null }.joinToString("\n") { p ->
            val fqcn = if (p.pluginClass!!.contains('.')) p.pluginClass else "${p.androidPackage}.${p.pluginClass}"
            """    try {
      flutterEngine.getPlugins().add(new $fqcn());
    } catch (Exception e) {
      Log.e(TAG, "Error registering plugin ${p.pkg.name}, $fqcn", e);
    }"""
        }
        File(dir, "io/flutter/plugins/GeneratedPluginRegistrant.java").apply { parentFile.mkdirs() }.writeText(
            """package io.flutter.plugins;

import io.flutter.Log;
import io.flutter.embedding.engine.FlutterEngine;

/** Generated file. Do not edit. */
public final class GeneratedPluginRegistrant {
  private static final String TAG = "GeneratedPluginRegistrant";

  public static void registerWith(FlutterEngine flutterEngine) {
$body
  }
}
""")
    }

    private fun writeDartRegistrant(work: File, plugins: List<Plugin>): File? {
        val dart = plugins.filter { it.dartPluginClass != null }
        if (dart.isEmpty()) return null
        val imports = dart.joinToString("\n") { "import 'package:${it.pkg.name}/${it.dartFile ?: "${it.pkg.name}.dart"}';" }
        val calls = dart.joinToString("\n") { p ->
            """      try {
        ${p.dartPluginClass}.registerWith();
      } catch (err) {
        print('`${p.pkg.name}` threw an error: ${'$'}err. The app may not function as expected until you remove this plugin from pubspec.yaml');
      }"""
        }
        val f = File(work, "dart_plugin_registrant.dart")
        f.writeText("""// Generated file. Do not edit.
// ignore_for_file: type=lint
import 'dart:io';
$imports

@pragma('vm:entry-point')
class _PluginRegistrant {
  @pragma('vm:entry-point')
  static void register() {
    if (Platform.isAndroid) {
$calls
    }
  }
}
""")
        return f
    }

    private fun pubspecVersion(v: String?): Pair<String, Int> {
        if (v.isNullOrBlank()) return "1.0.0" to 1
        val name = v.substringBefore('+')
        val code = v.substringAfter('+', "").toIntOrNull() ?: 1
        return name to code
    }

    companion object {
        /** Default of `flutter.minSdkVersion` in current Flutter releases. */
        const val FLUTTER_DEFAULT_MIN_SDK = 24

        const val FLUTTER_PROGUARD_RULES = """# Flutter embedding (mirrors flutter_proguard_rules.pro)
-keep class io.flutter.app.** { *; }
-keep class io.flutter.plugin.** { *; }
-keep class io.flutter.util.** { *; }
-keep class io.flutter.view.** { *; }
-keep class io.flutter.** { *; }
-keep class io.flutter.plugins.** { *; }
-dontwarn io.flutter.embedding.**
-dontwarn com.google.android.play.core.**
"""
    }
}
