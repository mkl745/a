# Mobile Native Build Engine

A small native Android app (Kotlin + Jetpack Compose) that compiles Android projects into
installable APKs **on the phone, fully offline**. It is a compiler, not an IDE: there is no
editor, no terminal and no cloud.

* Pick a project folder or ZIP, choose the build type (Kotlin/Native Android or Flutter) and the
  variant, then tap **Build APK**.
* The app shows progress, the build log and compile errors (file:line:col), plus the output
  location. From there you can **Install**, **Share**, or open the output folder.
* Outputs: debug APK, release APK (R8-shrunk, with `mapping.txt`), signed APK
  (debug key, or your own PKCS12/JKS keystore), and AAB.
* The toolchain ships inside the APK and is verified and extracted on first launch. The app has
  no `INTERNET` permission.

Device requirements: arm64-v8a or armeabi-v7a, Android 8.0+ (minSdk 26, targetSdk/compileSdk 36),
≥ 4 GB RAM recommended, and ~1 GB free storage for the toolchain plus builds.

## Status: what has been verified, and what has not

The project is built and tested honestly; nothing here fakes a build. Everything listed under
"verified" produced real APKs that `apksigner verify` accepts and `aapt2 dump badging` reads correctly.

**Verified, on an x86_64 Linux host running the engine's own code paths.** The test used the same
`engine-core` the app uses, the native JVM launcher `libmnbe_java.so`, and the toolchain installed
by the same installer the app runs on first launch:

| Scenario | Result |
|---|---|
| Kotlin + Java app (custom views, BuildConfig, resources) → debug APK | ✅ ~15 s |
| Release APK with R8 shrinking + mapping, signed with a JKS/PKCS12 key | ✅ |
| AAB (validated with bundletool) | ✅ |
| Multi-module project from a ZIP, version catalog, local Maven repo, AAR with resources | ✅ |
| Compile errors are reported with file:line:col and the build fails | ✅ |
| `ndk.abiFilters` honoured; `.so` stored and 16 KiB aligned | ✅ |
| Toolchain bundle: SHA-256 verified streaming install, corrupted-archive rejection, tamper detection, skip on second launch | ✅ |
| **CI (GitHub Actions):** Gradle/AGP builds the app for arm64-v8a and armeabi-v7a with the Android-host toolchain bundled. The toolchain passes the Bionic, ABI and JRE-dependency checks, the NDK-built launcher compiles, and the APK contents are verified | ✅ |
| **Self-build:** the engine compiled *this app* (Compose, 59 AndroidX/Kotlin libraries, Compose compiler plugin) into a 1.8 MB R8 release APK on a 2-CPU / 3 GB machine | ✅ 142–185 s |

**Not verified yet (no Android device or ARM toolchain binaries were available in the build
environment):**

* **Running on a real Android device.** This includes the Bionic/ARM build of the JVM launcher,
  the Android-host aapt2 and the Android-host JRE. Per the project rules, the Kotlin engine
  should not be considered working on-device until a build has completed on a real phone.
* **The Flutter backend.** It is fully implemented (pub resolution from an offline cache, Dart
  kernel compile via `frontend_server`, AOT via `gen_snapshot`, asset bundling, Flutter
  embedding), but Dart VM and `gen_snapshot` binaries built for an *Android host* do not exist as
  prebuilts. Without them the backend reports a clear error instead of pretending to build. See
  [docs/TOOLCHAIN.md](docs/TOOLCHAIN.md).

## Supported project features

Gradle (Kotlin DSL or Groovy) Android application with optional local library modules:
`namespace`/`applicationId`, SDK levels, version code/name, `buildConfigField`, `resValue`,
manifest placeholders, `buildTypes` (minify, suffixes, ProGuard files), Compose, version catalogs,
`implementation`/`api`/`compileOnly`/`runtimeOnly`, `files()`/`fileTree()`, `platform()` BOMs,
excludes, `sourceSets`, `jniLibs` prebuilt `.so`, and `ndk.abiFilters`.

Dependencies resolve offline from the bundled Maven repositories plus any `libs/` jars and AARs
in the project. If an exact version isn't bundled, the newest bundled version is used and logged.
Missing artifacts fail with a list of what is bundled.

Not supported, and rejected with a clear message: kapt/KSP annotation processing, data/view
binding, core library desugaring, AIDL, `externalNativeBuild` (CMake/ndk-build), and arbitrary
Gradle plugins or tasks. Java sources are compiled with ECJ at Java 8 language level.

## Architecture

```
app/          Android app: Compose UI, foreground BuildService, toolchain installer glue
  native/     mnbe_java.c: tiny launcher that dlopens the bundled libjvm.so (built with the NDK)
engine-core/  Pure Kotlin/JVM build engine (also runs on a desktop JVM for testing)
  engine/     BuildManager (lifecycle, one build at a time, preflight checks, cancellation,
              temp cleanup), KotlinBuildEngine, FlutterBuildEngine, AndroidAppPipeline
  gradle/     Static Gradle script reader (no Gradle daemon on the phone)
  maven/      Offline Maven/Gradle-module resolver
  android/    aapt2, kotlinc/ECJ, D8/R8 drivers, manifest merger, APK writer, apksig signing
  toolchain/  Manifest, streaming SHA-256 tar installer, ELF/ABI inspector, layout
  cli/        Desktop front end (`mnbe`) used for tests
scripts/      prepare_toolchain.py (packages the bundle), host-test.sh
samples/      hello (Kotlin+Java), planner (multi-module app + library), broken (compile errors);
              zips/ holds ready-to-pick ZIPs of each
docs/         TOOLCHAIN.md, toolchain.example.json
```

Pipeline: parse project → resolve dependencies → merge manifests → aapt2 compile/link (+R) →
kotlinc (+ Compose plugin) and ECJ → D8 (debug) / R8 (release) → APK/AAB writer (16 KiB-aligned
native libs) → apksig v1/v2/v3 signing → verification.

Every tool runs as a separate process (a JVM started through `libmnbe_java.so`, or aapt2 from
`nativeLibraryDir`). Only one build runs at a time. Before a build the app checks free storage and
available RAM, and it sizes the JVM heap to the device.

## Sample projects

| Sample | What it exercises |
|---|---|
| `samples/hello` | Minimal app: one Kotlin activity and two Java classes, BuildConfig, R8 release |
| `samples/planner` | A real multi-screen task planner. **`:app`** has a dashboard with custom-drawn Java views (completion ring, animated 7-day bar chart), a filterable/sortable task list with swipe-to-complete or delete plus undo, an editor with per-field validation errors, projects with progress bars, live search, and settings (light/dark theme, JSON backup through the Storage Access Framework). **`:core`** is an Android library with the SQLite schema and migrations, DAOs, a repository on a background thread, a search query language (`#tag p:high in:work due:week is:done`), recurrence rules, stats and JSON import/export. It uses framework APIs only (no AndroidX), mixes Kotlin and Java, edge-to-edge insets |
| `samples/broken` | Must fail with compile errors at `MainActivity.kt:10` and `:11` |

## Building the app

1. **Toolchain bundle.** Collect the Android-host toolchain pieces and run
   `python3 scripts/prepare_toolchain.py <config.json>`. See [docs/TOOLCHAIN.md](docs/TOOLCHAIN.md)
   for sources and the config format. This fills `app/src/main/assets/toolchain/` and
   `app/src/main/jniLibs/` (both git-ignored, a few hundred MB). An APK built without it starts,
   but reports that the toolchain is missing.
2. **APK.** You need JDK 17+, Android SDK 36 and NDK 28.2 (for the launcher):

   ```sh
   ./gradlew :app:assembleDebug
   # release, signed with your key:
   ./gradlew :app:assembleRelease -Pmnbe.storeFile=/path/key.jks -Pmnbe.storePassword=… \
       -Pmnbe.keyAlias=… -Pmnbe.keyPassword=…
   ```

   ABI splits produce one APK per ABI (`app-arm64-v8a-release.apk`, `app-armeabi-v7a-release.apk`).
   Each one carries only its own native toolchain.

## Continuous integration

`.github/workflows/ci.yml` runs on every push, pull request and manual dispatch:

| Job | What it does |
|---|---|
| **Engine (host test)** | Compiles `engine-core` with Gradle. Then it builds the JVM launcher for the host and runs `scripts/host-test.sh`: it packages a host toolchain, installs it through the same installer the app uses on first launch, and builds the samples (debug APK, R8 release APK, AAB, and a compile-error case that must fail). Sample APKs and logs are uploaded as `host-test-output`. |
| **App APK (arm64-v8a / armeabi-v7a)** | `scripts/ci/fetch-tools.sh` downloads and caches the toolchain inputs: kotlinc 2.2.21 and Android-host aapt2 37.0.0 (both SHA-256 pinned), R8 8.11.x, ECJ 4.6.1, and an Android OpenJDK 17 JRE. `scripts/ci/bundle-toolchain.py` runs `prepare_toolchain.py` for that ABI, which enforces the Bionic, ABI, PIE and JRE-dependency checks. Then `./gradlew :app:assembleRelease -Pmnbe.abi=<abi>` builds the app, including the NDK-built `libmnbe_java.so`. `scripts/ci/verify-apk.py` checks that the toolchain archives and native executables are inside the APK. The output is uploaded as `app-<abi>` (APK, R8 mapping, toolchain manifest). |
| **GitHub release** | On `v*` tags, attaches the APKs and mappings to a GitHub release. |

**Release signing.** Set these repository secrets: `MNBE_KEYSTORE_BASE64` (`base64 -w0 release.jks`),
`MNBE_STORE_PASSWORD`, `MNBE_KEY_ALIAS` and `MNBE_KEY_PASSWORD`. Without them, the release APK is signed
with the runner's throwaway debug key and CI shows a warning. Such an APK installs fine, but later builds
can't be installed over it as updates.

There is one APK per ABI because each embeds that ABI's JRE in its assets, and ABI splits can only
split `lib/`. Each APK is about 170 MB.

Not yet in the CI bundle: an offline Maven repository (AndroidX, Compose, etc.). Until one is added
through `mavenRepos`, the app builds projects that use only the Android SDK, Kotlin and local
`libs/` jars/AARs. Projects with remote dependencies fail with a clear "not bundled" error.

## Testing on a desktop

`scripts/host-test.sh` compiles `engine-core`, packages a host (x86_64) toolchain bundle,
installs it the way the app does, and builds the samples (debug, release, AAB, compile errors):

```sh
JAVA_HOME=… KOTLIN_HOME=…/kotlinc-2.2.21 AAPT2=…/aapt2 ANDROID_JAR=…/android.jar \
R8_JAR=…/r8.jar ECJ_JAR=…/ecj.jar LAMBDA_STUBS=…/core-lambda-stubs.jar \
APKSIGNER_JAR=…/apksigner.jar scripts/host-test.sh
```

`mnbe --help` lists the CLI options.
