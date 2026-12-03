package com.mobilenative.buildengine.core.cli

import com.mobilenative.buildengine.core.engine.BuildManager
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.BuildRequest
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.model.BuildVariant
import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.model.OutputFormat
import com.mobilenative.buildengine.core.model.SigningConfig
import com.mobilenative.buildengine.core.process.ResourceMonitor
import com.mobilenative.buildengine.core.project.ProjectDetector
import com.mobilenative.buildengine.core.project.ProjectImporter
import com.mobilenative.buildengine.core.toolchain.HostJavaLauncher
import com.mobilenative.buildengine.core.toolchain.EmbeddedJavaLauncher
import com.mobilenative.buildengine.core.toolchain.KotlinDistribution
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.toolchain.ToolchainLayout
import java.io.File
import kotlin.system.exitProcess

/**
 * Command line front end of the engine, used to test the exact same code paths on a
 * desktop JVM (CI / development). The Android app uses [BuildManager] directly.
 * See [USAGE].
 */
private val USAGE = """
Mobile Native Build Engine - command line front end (tests the on-device code paths)

Build with explicit tools:
  mnbe --project <dir|zip> [--type kotlin|flutter] [--variant debug|release] [--format apk|aab]
       (--java <java> | --java-launcher <libmnbe_java.so> --java-home <jdk>)
       --aapt2 <aapt2> --android-jar <android.jar> --kotlin-home <dir> --r8 <r8.jar>
       [--ecj <ecj.jar>] [--javac <javac>] [--lambda-stubs <core-lambda-stubs.jar>] [--maven <repo> ...]
       [--flutter-root <toolchain/flutter> --native-dir <dir with libdart.so ...>]

Build with an installed toolchain (same layout as on the device):
  mnbe --project <dir|zip> --toolchain <installRoot> --native-dir <dir with libaapt2.so ...>
       [--java-launcher <libmnbe_java.so> --java-home <installRoot>/jdk] ...

Common options:
  --out <dir> --work <dir> --cache <dir> --keys <dir> --heap <MiB>
  --keystore <file> --alias <a> --storepass <p> --keypass <p> [--storetype JKS|PKCS12]
  --abi arm64-v8a,armeabi-v7a   --keep   -v

Install a toolchain bundle produced by scripts/prepare_toolchain.py (what the app does on first launch):
  mnbe --install-toolchain <assetsDir> --install-root <dir> --abi <abi> [--native-dir <jniLibs/abi>] [-v]
""".trimIndent()

fun main(args: Array<String>) {
    val opts = HashMap<String, MutableList<String>>()
    val flags = HashSet<String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        when {
            a == "-v" || a == "--keep" || a == "--help" -> flags += a
            a.startsWith("--") && i + 1 < args.size -> { opts.getOrPut(a.removePrefix("--")) { ArrayList() } += args[i + 1]; i++ }
            else -> die("Unexpected argument: $a")
        }
        i++
    }
    if (opts["install-toolchain"] != null) {
        installToolchain(opts.mapValues { it.value.last() }, "-v" in flags)
        return
    }
    if ("--help" in flags || opts["project"] == null) {
        println(USAGE)
        exitProcess(if ("--help" in flags) 0 else 2)
    }
    fun one(k: String) = opts[k]?.last()
    fun file(k: String) = one(k)?.let { File(it).absoluteFile } ?: die("--$k is required")

    val base = File(one("work") ?: "mnbe-work").absoluteFile
    val cache = File(one("cache") ?: File(base, "cache").path).absoluteFile
    val source = File(one("project")!!).absoluteFile
    val importDir = File(base, "projects/${source.nameWithoutExtension}")
    val importer = ProjectImporter()
    val imported = if (source.isFile && source.extension.equals("zip", true)) source.inputStream().use { importer.importZip(it, importDir) }
        else importer.importFolder(source, importDir)
    val detected = ProjectDetector.find(imported) ?: die("No Gradle or Flutter project found in $source")
    val type = when (one("type")) {
        null -> detected.type
        "kotlin" -> BuildType.KOTLIN_ANDROID
        "flutter" -> BuildType.FLUTTER
        else -> die("--type must be kotlin or flutter")
    }
    // --java-launcher <libmnbe_java> --java-home <jdk>: exercise the on-device launcher path (EmbeddedJavaLauncher).
    val java = if (one("java-launcher") != null)
        EmbeddedJavaLauncher(File(one("java-launcher")!!).absoluteFile, File(one("java-home") ?: error("--java-home is required with --java-launcher")).absoluteFile,
            File(base, "tmp").apply { mkdirs() })
    else HostJavaLauncher(file("java"), File(base, "tmp").apply { mkdirs() })
    val nativeDir = one("native-dir")?.let { File(it).absoluteFile }
    val (flutter, flutterReason) = one("flutter-root")?.let { ToolchainLayout.loadFlutter(File(it).absoluteFile, nativeDir ?: die("--native-dir is required with --flutter-root")) }
        ?: (null to "no --flutter-root given")
    // --toolchain <installed root>: load exactly like the app does (ToolchainLayout), natives from --native-dir.
    val tc = if (one("toolchain") != null) ToolchainLayout.load(
        root = File(one("toolchain")!!).absoluteFile,
        nativeExecutables = nativeDir ?: die("--native-dir is required with --toolchain"),
        cacheDir = cache,
        java = java,
        maxHeapMb = one("heap")?.toInt() ?: 1536,
    ) else Toolchain(
        java = java,
        aapt2 = file("aapt2"),
        androidJar = file("android-jar"),
        compileSdk = one("compile-sdk")?.toInt() ?: 36,
        coreLambdaStubs = one("lambda-stubs")?.let { File(it).absoluteFile },
        kotlin = KotlinDistribution(file("kotlin-home")),
        r8Jar = file("r8"),
        ecjJar = one("ecj")?.let { File(it).absoluteFile },
        javac = one("javac")?.let { File(it).absoluteFile },
        mavenRepositories = opts["maven"].orEmpty().map { File(it).absoluteFile },
        cacheDir = cache,
        maxHeapMb = one("heap")?.toInt() ?: 1536,
        flutter = flutter,
        flutterUnavailableReason = flutterReason,
    )
    val signing = one("keystore")?.let {
        SigningConfig.Keystore(File(it), (one("storepass") ?: die("--storepass required")).toCharArray(),
            one("alias") ?: die("--alias required"), (one("keypass") ?: one("storepass")!!).toCharArray(), one("storetype"))
    } ?: SigningConfig.Debug
    val request = BuildRequest(
        projectDir = detected.root,
        type = type,
        variant = if (one("variant") == "release") BuildVariant.RELEASE else BuildVariant.DEBUG,
        format = if (one("format") == "aab") OutputFormat.AAB else OutputFormat.APK,
        signing = signing,
        outputDir = File(one("out") ?: File(base, "out").path).absoluteFile,
        workDir = File(base, "build/${detected.root.name}"),
        targetAbis = one("abi")?.split(',') ?: listOf("arm64-v8a", "armeabi-v7a"),
        keepIntermediates = "--keep" in flags,
    )
    val verbose = "-v" in flags
    val manager = BuildManager({ tc }, ResourceMonitor.JVM, File(one("keys") ?: File(base, "keys").path).absoluteFile)
    Runtime.getRuntime().addShutdownHook(Thread { manager.cancel() })
    var lastStage = ""
    val result = manager.build(request, object : BuildListener {
        override fun onLog(level: LogLevel, message: String) {
            if (level == LogLevel.DEBUG && !verbose) return
            (if (level == LogLevel.ERROR) System.err else System.out).println(message)
        }
        override fun onProgress(fraction: Float, stage: String) {
            if (stage != lastStage && verbose) { lastStage = stage; println("  ${(fraction * 100).toInt()}% $stage") }
        }
        override fun onDiagnostic(diagnostic: Diagnostic) {}
    })
    val errors = result.diagnostics.filter { it.severity == com.mobilenative.buildengine.core.model.Severity.ERROR }
    if (errors.isNotEmpty()) {
        System.err.println("\n${errors.size} error(s):")
        errors.take(50).forEach { d -> System.err.println("  ${d.file ?: ""}${d.line?.let { ":$it" } ?: ""}${d.column?.let { ":$it" } ?: ""} ${d.message}") }
    }
    result.artifacts.forEach { println("${it.kind}: ${it.file}") }
    exitProcess(if (result.success) 0 else 1)
}

/**
 * `--install-toolchain <assets/toolchain dir> --install-root <dir> --abi <abi> [--native-dir <dir>]`
 * runs the same installer as the app's first launch (streamed SHA-256, extraction, stamps)
 * followed by deep verification and native-executable checks.
 */
private fun installToolchain(o: Map<String, String>, verbose: Boolean) {
    val assets = File(o["install-toolchain"]!!).absoluteFile
    val root = File(o["install-root"] ?: die("--install-root is required")).absoluteFile
    val abi = o["abi"] ?: die("--abi is required")
    val manifest = com.mobilenative.buildengine.core.toolchain.ToolchainManifest.parse(File(assets, "manifest.json").readText())
    var last = -1
    val installer = com.mobilenative.buildengine.core.toolchain.ToolchainInstaller(manifest, { File(assets, it).inputStream() }, root,
        log = { println(it) },
        progress = { f, stage -> val pct = (f * 100).toInt(); if (verbose && pct / 10 != last / 10) { last = pct; println("  $pct% $stage") } })
    val t0 = System.currentTimeMillis()
    val report = installer.install(listOf(abi))
    println("Installed: ${report.installed.ifEmpty { listOf("-") }.joinToString()}; already present: ${report.skipped.ifEmpty { listOf("-") }.joinToString()} " +
        "(${System.currentTimeMillis() - t0} ms)")
    val problems = installer.deepVerify(abi) + (o["native-dir"]?.let { installer.verifyNativeExecutables(abi, File(it)) } ?: emptyList())
    if (problems.isNotEmpty()) { problems.forEach { System.err.println("problem: $it") }; exitProcess(1) }
    println("Deep verification OK for $abi")
}

private fun die(msg: String): Nothing {
    System.err.println("error: $msg")
    exitProcess(2)
}
