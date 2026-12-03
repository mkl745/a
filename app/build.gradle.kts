import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// ABIs the embedded toolchain is built for. `-Pmnbe.abi=arm64-v8a` builds a single-ABI APK whose
// assets only contain that ABI's JRE (ABI splits can only split jniLibs, not assets), which is
// how CI produces the per-ABI release APKs.
val supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
val singleAbi: String? = providers.gradleProperty("mnbe.abi").orNull?.also {
    require(it in supportedAbis) { "mnbe.abi must be one of $supportedAbis, was '$it'" }
}
val universalApk = providers.gradleProperty("mnbe.universalApk").orNull == "true"

android {
    namespace = "com.mobilenative.buildengine"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.mobilenative.buildengine"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("mnbe.versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("mnbe.versionName").orNull ?: "1.0.0"

        // AGP forbids ndk.abiFilters together with ABI splits; with splits on, splits.abi.include
        // restricts the ABIs instead.
        if (singleAbi != null || universalApk) {
            ndk { abiFilters += singleAbi?.let { listOf(it) } ?: supportedAbis }
        }
    }

    // Without -Pmnbe.abi: one APK per ABI for the native libraries (or one universal APK).
    splits {
        abi {
            isEnable = singleAbi == null && !universalApk
            reset()
            include(*supportedAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            // Supply via ~/.gradle/gradle.properties or -P flags; falls back to the debug key.
            val store = providers.gradleProperty("mnbe.storeFile").orNull
            if (store != null) {
                storeFile = file(store)
                storePassword = providers.gradleProperty("mnbe.storePassword").orNull
                keyAlias = providers.gradleProperty("mnbe.keyAlias").orNull
                keyPassword = providers.gradleProperty("mnbe.keyPassword").orNull
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (providers.gradleProperty("mnbe.storeFile").orNull != null)
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Toolchain executables (lib*.so) must exist as real files in nativeLibraryDir so
            // they can be exec()'d: extract them at install time instead of mapping from the APK.
            useLegacyPackaging = true
            // AGP strips debug symbols from every .so in release builds. The toolchain executables
            // are verified against the SHA-256 recorded by prepare_toolchain.py on first launch, so
            // they must be packaged byte-for-byte (libmnbe_java.so is already built stripped).
            keepDebugSymbols += listOf(
                "**/libaapt2.so",
                "**/libdart.so",
                "**/libdartaotruntime.so",
                "**/libgen_snapshot_*.so",
            )
        }
        resources {
            excludes += listOf("META-INF/*.version", "META-INF/LICENSE*", "META-INF/NOTICE*", "kotlin/**.kotlin_builtins")
        }
    }

    androidResources {
        // The toolchain archives are already LZMA-compressed; storing them avoids double work
        // and lets AssetManager stream them.
        noCompress += listOf("tlzma", "tgz")
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":engine-core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
}

/*
 * libmnbe_java.so — the Bionic launcher for the embedded JVM (native/mnbe_java.c).
 *
 * It is an *executable*, not a shared library, so it is compiled with the NDK's clang
 * directly (AGP's CMake integration only packages shared libraries). The output directory
 * is registered as a generated jniLibs source, which puts it next to the prebuilt toolchain
 * executables (libaapt2.so, ...) that scripts/prepare_toolchain.py copies to src/main/jniLibs.
 */
abstract class BuildJavaLauncher : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: RegularFileProperty

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val minSdk: Property<Int>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun compile() {
        val os = System.getProperty("os.name").lowercase()
        val windows = os.contains("windows")
        val host = when {
            windows -> "windows-x86_64"
            os.contains("mac") -> "darwin-x86_64" // also used on Apple silicon (universal binaries)
            else -> "linux-x86_64"
        }
        val clang = ndkDirectory.get().asFile.resolve("toolchains/llvm/prebuilt/$host/bin/" + if (windows) "clang.exe" else "clang")
        check(clang.isFile) { "NDK clang not found at $clang. Install NDK ${ndkVersion.get()} with the SDK manager." }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val targets = mapOf("arm64-v8a" to "aarch64-linux-android", "armeabi-v7a" to "armv7a-linux-androideabi")
        for ((abi, triple) in targets) {
            val binary = out.resolve("$abi/libmnbe_java.so")
            binary.parentFile.mkdirs()
            execOperations.exec {
                commandLine(
                    clang.path, "--target=$triple${minSdk.get()}",
                    "-std=c11", "-O2", "-Wall", "-Wextra", "-fPIE", "-pie",
                    "-Wl,-z,max-page-size=16384", "-Wl,--build-id=sha1", "-s",
                    "-o", binary.path, source.get().asFile.path, "-ldl",
                )
            }
        }
    }
}

val buildJavaLauncher = tasks.register<BuildJavaLauncher>("buildJavaLauncher") {
    source.set(layout.projectDirectory.file("native/mnbe_java.c"))
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    ndkVersion.set(android.ndkVersion)
    minSdk.set(26)
    outputDir.set(layout.buildDirectory.dir("generated/mnbe/jniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildJavaLauncher, BuildJavaLauncher::outputDir)
    }
}
