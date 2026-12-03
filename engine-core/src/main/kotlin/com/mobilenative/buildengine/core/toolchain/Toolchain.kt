package com.mobilenative.buildengine.core.toolchain

import java.io.File

/**
 * Abstraction over "how do I start a JVM". On a desktop this is `$JAVA_HOME/bin/java`.
 * On Android it is the bundled `libmnbe_java.so` launcher (shipped in the APK's native
 * library directory so it is executable under W^X) that dlopen()s the embedded,
 * Bionic-linked OpenJDK `libjvm.so`.
 */
interface JavaLauncher {
    val description: String

    /** Extra environment for the child process. */
    val environment: Map<String, String>

    fun command(jvmArgs: List<String>, classpath: List<File>, mainClass: String, args: List<String>): List<String>
}

class HostJavaLauncher(private val javaExecutable: File, private val tmpDir: File? = null) : JavaLauncher {
    override val description: String get() = "host JVM ${javaExecutable.path}"
    override val environment: Map<String, String> get() = emptyMap()

    override fun command(jvmArgs: List<String>, classpath: List<File>, mainClass: String, args: List<String>): List<String> =
        buildList {
            add(javaExecutable.path)
            tmpDir?.let { add("-Djava.io.tmpdir=${it.path}") }
            addAll(jvmArgs)
            add("-cp")
            add(classpath.joinToString(File.pathSeparator) { it.path })
            add(mainClass)
            addAll(args)
        }
}

/** Kotlin compiler distribution layout (`lib/kotlin-compiler.jar` & friends). */
class KotlinDistribution(val home: File) {
    val lib = File(home, "lib")
    val compilerJar = File(lib, "kotlin-compiler.jar")
    val stdlib = File(lib, "kotlin-stdlib.jar")
    val composePlugin = File(lib, "compose-compiler-plugin.jar")
    val parcelizePlugin = File(lib, "parcelize-compiler.jar")
    val parcelizeRuntime = File(lib, "parcelize-runtime.jar")
    val serializationPlugin = File(lib, "kotlinx-serialization-compiler-plugin.jar")

    /** Runtime classpath of the compiler itself. */
    val compilerClasspath: List<File>
        get() = listOf("kotlin-compiler.jar", "kotlin-stdlib.jar", "kotlin-reflect.jar",
            "kotlinx-coroutines-core-jvm.jar", "annotations-13.0.jar", "trove4j.jar", "kotlin-script-runtime.jar")
            .map { File(lib, it) }.filter { it.isFile }

    val version: String?
        get() = File(home, "build.txt").takeIf { it.isFile }?.readText()?.trim()
}

/** Paths of the Flutter/Dart toolchain components. See docs/TOOLCHAIN.md. */
data class FlutterToolchain(
    /** Flutter SDK root (packages/flutter, bin/cache/pkg/sky_engine, ...). */
    val sdkRoot: File,
    /** Command prefix that runs the Dart frontend server (kernel compiler). */
    val frontendServerCommand: List<String>,
    /** flutter_patched_sdk (debug) and flutter_patched_sdk_product (release). */
    val patchedSdkDebug: File,
    val patchedSdkRelease: File,
    /** Debug JIT core snapshots (architecture independent data snapshots). */
    val vmSnapshotData: File,
    val isolateSnapshotData: File,
    /** gen_snapshot per *target* ABI (each must run on the build host). */
    val genSnapshot: Map<String, File>,
    /** Offline Maven repository containing io.flutter:* engine artifacts. */
    val engineVersion: String,
    /** Precompiled shaders shipped with the SDK (e.g. ink_sparkle.frag), keyed by asset path. */
    val precompiledShaders: Map<String, File> = emptyMap(),
    /** Material icons font. */
    val materialIconsFont: File?,
    /** Offline pub cache (hosted/pub.dev/<pkg>-<ver>). */
    val pubCaches: List<File>,
    val env: Map<String, String> = emptyMap(),
)

data class Toolchain(
    val java: JavaLauncher,
    val aapt2: File,
    /** Executes aapt2 (on Android: the binary itself; on hosts possibly a wrapper). */
    val aapt2Command: List<String> = listOf(aapt2.path),
    val androidJar: File,
    val compileSdk: Int,
    /** build-tools core-lambda-stubs.jar (java.lang.invoke.LambdaMetafactory & co. for Java compilers). */
    val coreLambdaStubs: File? = null,
    val kotlin: KotlinDistribution,
    /** R8 jar (contains both D8 and R8 entry points). */
    val r8Jar: File,
    /** Eclipse compiler for Java sources (preferred on device). */
    val ecjJar: File?,
    /** Host javac executable (desktop only). Used when ECJ is unavailable. */
    val javac: File? = null,
    /** Offline Maven repositories, in priority order. */
    val mavenRepositories: List<File>,
    /** Shared cache (extracted AARs, compiled resources, pre-dexed libraries). */
    val cacheDir: File,
    /** Max heap for compiler JVMs, in MB. */
    val maxHeapMb: Int = 1536,
    val flutter: FlutterToolchain? = null,
    /** Why [flutter] is null (missing component, wrong ABI ...), shown to the user verbatim. */
    val flutterUnavailableReason: String? = null,
    /** Extra JVM flags required on this platform (e.g. -XX:-UsePerfData on Android). */
    val extraJvmArgs: List<String> = emptyList(),
)
