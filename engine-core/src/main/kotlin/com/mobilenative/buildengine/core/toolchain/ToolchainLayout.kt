package com.mobilenative.buildengine.core.toolchain

import com.mobilenative.buildengine.core.model.BuildException
import java.io.File

/**
 * Launches the embedded OpenJDK on Android.
 *
 * Android forbids execve() of files in app-private storage for targetSdk >= 29, so every
 * executable ships inside the APK as `lib<name>.so` (installed to nativeLibraryDir with
 * `extractNativeLibs`). `libmnbe_java.so` is a tiny Bionic executable (app/native/mnbe_java.c)
 * that dlopen()s `<javaHome>/lib/server/libjvm.so` from the extracted runtime image and
 * calls JNI_CreateJavaVM — libraries may be mapped from app storage, only exec is blocked.
 */
class EmbeddedJavaLauncher(
    private val launcher: File,
    private val javaHome: File,
    private val tmpDir: File,
) : JavaLauncher {
    override val description: String get() = "embedded OpenJDK (${javaHome.path})"

    override val environment: Map<String, String>
        get() = mapOf(
            "JAVA_HOME" to javaHome.path,
            "MNBE_JAVA_HOME" to javaHome.path,
            "TMPDIR" to tmpDir.path,
            "LD_LIBRARY_PATH" to listOf(File(javaHome, "lib"), File(javaHome, "lib/server"), File(javaHome, "lib/jli")).joinToString(":") { it.path },
        )

    override fun command(jvmArgs: List<String>, classpath: List<File>, mainClass: String, args: List<String>): List<String> =
        buildList {
            add(launcher.path)
            add("-Djava.home=${javaHome.path}")
            add("-Djava.io.tmpdir=${tmpDir.path}")
            add("-Duser.home=${tmpDir.parentFile?.path ?: tmpDir.path}")
            addAll(jvmArgs)
            add("-cp")
            add(classpath.joinToString(File.pathSeparator) { it.path })
            add(mainClass)
            addAll(args)
        }
}

/**
 * Maps an installed toolchain directory to a [Toolchain]. Layout (see docs/TOOLCHAIN.md):
 *
 * ```
 * <root>/jdk/                                   OpenJDK 17+ runtime image built for Android (Bionic)
 * <root>/android-sdk/platforms/android-36/android.jar
 * <root>/android-sdk/build-tools/core-lambda-stubs.jar
 * <root>/kotlinc/lib/                            Kotlin compiler distribution
 * <root>/r8/r8.jar                              D8 + R8
 * <root>/ecj/ecj.jar                            Eclipse Java compiler
 * <root>/maven/<repo>/                          offline Maven repositories (m2 layout)
 * <root>/flutter/sdk/                           FLUTTER_ROOT subset (packages/, bin/cache/...)
 * <root>/flutter/pub-cache/                     offline pub cache
 * <nativeLibDir>/libaapt2.so, libmnbe_java.so, libdart.so | libdartaotruntime.so,
 *                libgen_snapshot_arm64.so, libgen_snapshot_arm.so
 * ```
 */
object ToolchainLayout {
    fun load(
        root: File,
        nativeExecutables: File,
        cacheDir: File,
        java: JavaLauncher,
        maxHeapMb: Int,
        compileSdk: Int = 36,
        extraJvmArgs: List<String> = emptyList(),
    ): Toolchain {
        val androidJar = File(root, "android-sdk/platforms/android-$compileSdk/android.jar")
        val kotlin = KotlinDistribution(File(root, "kotlinc"))
        val r8 = File(root, "r8/r8.jar")
        val missing = listOfNotNull(
            androidJar.takeUnless { it.isFile }?.let { "android.jar (API $compileSdk)" },
            kotlin.compilerJar.takeUnless { it.isFile }?.let { "Kotlin compiler" },
            r8.takeUnless { it.isFile }?.let { "R8/D8" },
            File(nativeExecutables, "libaapt2.so").takeUnless { it.isFile }?.let { "aapt2" },
        )
        if (missing.isNotEmpty()) throw BuildException("toolchain", "Embedded toolchain is incomplete; missing: ${missing.joinToString()}")
        val repos = File(root, "maven").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        val (flutter, reason) = loadFlutter(File(root, "flutter"), nativeExecutables)
        return Toolchain(
            java = java,
            aapt2 = File(nativeExecutables, "libaapt2.so"),
            androidJar = androidJar,
            compileSdk = compileSdk,
            coreLambdaStubs = File(root, "android-sdk/build-tools/core-lambda-stubs.jar").takeIf { it.isFile },
            kotlin = kotlin,
            r8Jar = r8,
            ecjJar = File(root, "ecj/ecj.jar").takeIf { it.isFile },
            mavenRepositories = repos,
            cacheDir = cacheDir,
            maxHeapMb = maxHeapMb,
            flutter = flutter,
            flutterUnavailableReason = reason,
            extraJvmArgs = extraJvmArgs,
        )
    }

    /** Returns the Flutter toolchain, or null with a precise reason. */
    fun loadFlutter(dir: File, nativeExecutables: File): Pair<FlutterToolchain?, String?> {
        val sdk = File(dir, "sdk")
        if (!sdk.isDirectory) return null to "no Flutter SDK is embedded in this build"
        val engine = File(sdk, "bin/cache/artifacts/engine")
        val dartSdk = File(sdk, "bin/cache/dart-sdk")
        val aotRuntime = File(nativeExecutables, "libdartaotruntime.so")
        val jitRuntime = File(nativeExecutables, "libdart.so")
        val aotSnapshot = File(dartSdk, "bin/snapshots/frontend_server_aot.dart.snapshot")
        val jitSnapshot = File(dartSdk, "bin/snapshots/frontend_server.dart.snapshot")
        val frontend = when {
            aotRuntime.isFile && aotSnapshot.isFile -> listOf(aotRuntime.path, aotSnapshot.path)
            jitRuntime.isFile && jitSnapshot.isFile -> listOf(jitRuntime.path, jitSnapshot.path)
            jitRuntime.isFile && aotSnapshot.isFile -> listOf(jitRuntime.path, aotSnapshot.path)
            else -> return null to "no Android-host Dart VM (libdart.so / libdartaotruntime.so) with a frontend_server snapshot is embedded"
        }
        val common = File(engine, "common")
        val coreSnapshots = File(dir, "core-snapshots")
        val vm = File(coreSnapshots, "vm_isolate_snapshot.bin")
        val iso = File(coreSnapshots, "isolate_snapshot.bin")
        if (!vm.isFile || !iso.isFile) return null to "the Flutter debug core snapshots (vm_isolate_snapshot.bin, isolate_snapshot.bin) are missing"
        val engineVersion = listOf(File(sdk, "bin/internal/engine.version"), File(sdk, "bin/cache/engine.stamp"))
            .firstOrNull { it.isFile }?.readText()?.trim()
            ?: return null to "the Flutter engine version file (bin/internal/engine.version) is missing"
        val gen = mapOf(
            "arm64-v8a" to File(nativeExecutables, "libgen_snapshot_arm64.so"),
            "armeabi-v7a" to File(nativeExecutables, "libgen_snapshot_arm.so"),
            "x86_64" to File(nativeExecutables, "libgen_snapshot_x64.so"),
        ).filterValues { it.isFile }
        val shaders = File(sdk, "bin/cache/artifacts/engine/common/shaders").listFiles()?.filter { it.isFile }
            ?.associate { "shaders/${it.name}" to it }.orEmpty()
        return FlutterToolchain(
            sdkRoot = sdk,
            frontendServerCommand = frontend,
            patchedSdkDebug = File(common, "flutter_patched_sdk"),
            patchedSdkRelease = File(common, "flutter_patched_sdk_product"),
            vmSnapshotData = vm,
            isolateSnapshotData = iso,
            genSnapshot = gen,
            engineVersion = engineVersion,
            precompiledShaders = shaders,
            materialIconsFont = File(sdk, "bin/cache/artifacts/material_fonts/MaterialIcons-Regular.otf").takeIf { it.isFile },
            pubCaches = listOf(File(dir, "pub-cache")).filter { it.isDirectory },
            env = mapOf("FLUTTER_ROOT" to sdk.path, "PUB_CACHE" to File(dir, "pub-cache").path),
        ) to null
    }
}
