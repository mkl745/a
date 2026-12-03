# Embedded toolchain

The app compiles projects with a toolchain bundled **inside the APK**. Nothing is downloaded
after installation. This document covers what the bundle contains, where each piece comes from,
how to package it (`scripts/prepare_toolchain.py`), and what the app does with it on first launch.

## Contents

| Component (manifest id) | Installed to | Kind | Notes |
|---|---|---|---|
| `kotlinc` | `kotlinc/lib/*.jar` | JVM (arch independent) | **kotlin-compiler 2.2.21**, including `compose-compiler-plugin.jar` |
| `r8` | `r8/r8.jar` | JVM | D8 (debug) and R8 (release, shrinking + `mapping.txt`) |
| `ecj` | `ecj/ecj.jar` | JVM | Eclipse Java compiler for `.java` sources (4.6.1 → Java 8 language level) |
| `android-sdk` | `android-sdk/platforms/android-36/android.jar`, `android-sdk/build-tools/core-lambda-stubs.jar` | data | compileSdk 36 |
| `maven-<name>` | `maven/<name>/` | data | Offline Maven repositories (AndroidX, Kotlin, coroutines, …) used for dependency resolution |
| `jdk` (per ABI) | `jdk/` | **native, Bionic** | JRE that provides `lib/server/libjvm.so` |
| `flutter-sdk`, `flutter-snapshots`, `pub-cache` (optional) | `flutter/…` | data | Only needed by the Flutter backend |
| jniLibs: `libaapt2.so` | `nativeLibraryDir` | **native, Bionic** | aapt2 executable, renamed so the package manager extracts it |
| jniLibs: `libmnbe_java.so` | `nativeLibraryDir` | **native, Bionic** | Built from `app/native/mnbe_java.c` by the Gradle task `buildJavaLauncher` (NDK). It `dlopen`s `jdk/lib/server/libjvm.so` and calls `JNI_CreateJavaVM` |
| jniLibs: `libdart.so`, `libgen_snapshot_*.so` (optional) | `nativeLibraryDir` | **native, Bionic** | Flutter backend: Dart VM (kernel compile) and AOT snapshotter |

Executables have to live in `jniLibs/`. An app targeting SDK ≥ 29 can only `exec()` files from
its `nativeLibraryDir`, never from writable storage. For that reason the app sets
`packaging.jniLibs.useLegacyPackaging = true`.

### Why Kotlin 2.2.21?

The bundled R8 (8.11.x) is the one that understands Kotlin metadata from Kotlin ≤ 2.2/2.3. During
testing the engine compiled its own Compose app (59 libraries) with two compilers:

* With **Kotlin 2.5.0**, R8 printed ~1000 lines of "Kotlin metadata" warnings. The APK still worked, but the log was unusable.
* With **Kotlin 2.2.21**, R8 printed **0** metadata warnings, in both debug (D8) and full R8 release builds.

Kotlin 2.2.21 reads class metadata up to version 2.3. **Every library in the bundled Maven repositories
must therefore be compiled with Kotlin ≤ 2.3.** That holds for the current AndroidX / kotlinx releases.
Libraries built with Kotlin 2.4 or later are rejected with a clear error ("compiled with an
incompatible version of Kotlin"). Upgrade Kotlin and R8 together.

## Where the pieces come from

Google's download hosts don't need to be reachable on the device. They only matter on the machine
that packages the bundle.

| Piece | Source |
|---|---|
| kotlin-compiler 2.2.21 | GitHub release `JetBrains/kotlin` v2.2.21 (`kotlin-compiler-2.2.21.zip`), or the identical npm package `kotlin-compiler@2.2.21` |
| r8.jar 8.11.x | Google Maven `com.android.tools:r8`, or the AOSP prebuilts (`prebuilts/r8/r8.jar`) |
| ecj | Eclipse (`org.eclipse.jdt:ecj`). A newer ECJ (≥ 3.33) adds Java 17 language support |
| android.jar (android-36) | Android SDK `platforms/android-36` |
| core-lambda-stubs.jar | Android SDK `build-tools/<ver>/core-lambda-stubs.jar` |
| Maven repos | Any local `~/.m2`/Gradle-cache export; AndroidX from AOSP `prebuilts/sdk/current/androidx/m2repository` |
| aapt2 (arm64 / arm, Bionic) | [lzhiyong/android-sdk-tools](https://github.com/lzhiyong/android-sdk-tools) release 37.0.0, statically built for Android hosts |
| JRE 17 (arm64 / arm, Bionic) | [PojavLauncherTeam/android-openjdk-build-multiarch](https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch) (OpenJDK 17 built for Android), or AOSP's `prebuilts/jdk` built for the device |
| Flutter Dart VM / gen_snapshot (Android host) | **Not available prebuilt.** Must be built from the Flutter engine sources for an Android *host* (`--target-os=android` for `dart` and `gen_snapshot`). Without these the Flutter backend fails with a clear message. |

`prepare_toolchain.py` refuses any ELF that doesn't match its ABI or that links against glibc/musl
instead of Bionic (it checks the interpreter `/system/bin/linker[64]` and `DT_NEEDED`). Desktop Linux
binaries can't end up in the APK by mistake.

## Packaging

1. Collect the pieces under `toolchain-build/` (git-ignored) and write a config.
   `docs/toolchain.example.json` shows every key; relative paths resolve against the config file.
2. Run:

   ```sh
   python3 scripts/prepare_toolchain.py toolchain-build/toolchain.json
   ```

   This writes:

   * `app/src/main/assets/toolchain/manifest.json` with the components, SHA-256 checksums, archive and installed sizes, and native-executable hashes per ABI
   * `app/src/main/assets/toolchain/<id>[-<abi>].tlzma`: deterministic tar archives (sorted entries, fixed mtimes, no owners), LZMA-compressed ("alone" format, 16 MiB dictionary). Jars inside are re-written with **stored** entries and tagged `MNBE.repack=1`. LZMA then compresses the class files themselves, about 2.5x better than the deflated jars (kotlinc: 73 MB as `.tgz` → 27 MB). The installer re-deflates these jars while extracting, so the size on the phone is unchanged.
   * Only the Kotlin jars the engine uses are packaged (`KOTLIN_LIB_KEEP`).
   * Content no build can use is left out (`JAR_DROP`, `JDK_DROP`; the packager prints what it removed):
     * android.jar `res/`: aapt2 links against `resources.arsc` only (android-sdk archive ~19.5 → ~7 MB).
     * JNA/LZ4/Jansi binaries for other operating systems and CPUs inside kotlin-compiler.jar.
     * The JDK's AWT, Java2D, font, sound and splash native libraries, plus headers, man pages and debug info. `lib/modules` is not modified. kotlinc does load 5 classes from java.desktop (`javax.swing.Icon`, `java.beans.PropertyChange*`), but none of them need native code. A kept library that links to a dropped one keeps it.
   * Measured but not done:
     * A larger LZMA dictionary saves only 0.9 MB on kotlinc, and the decoder would need much more memory.
     * Only 0.6 MB of the compiler's JS/Wasm/Native classes are provably unreferenced.
     * Removing JDK modules needs a re-linked `lib/modules`, which can't be checked without a device.
   * `app/src/main/jniLibs/<abi>/lib*.so`

3. Build the app (`./gradlew :app:assembleRelease`). The `.tlzma` assets are stored uncompressed (`noCompress`) so they can be streamed.

## First launch (what `EmbeddedToolchain` / `ToolchainInstaller` do)

1. Pick the first ABI in the manifest that this process can run (`Build.SUPPORTED_64_BIT_ABIS` / `SUPPORTED_32_BIT_ABIS`), and require free storage of at least the sum of the pending `installedSize`s + 5 % + 256 MiB.
2. For each component, stream it out of the APK (`AssetManager.ACCESS_STREAMING`), compute SHA-256 while LZMA-decoding and un-tarring into `<id>.partial/`, then compare the hash. Jars marked `MNBE.repack=1` are re-deflated on the way to disk. Nothing is written to a temporary file first. Up to 3 components are extracted in parallel. Note that `installedSize` counts the uncompressed tar payload, so the storage check overestimates the space needed.
3. On a mismatch, delete the partial directory and report "The APK is corrupted; reinstall it".
4. Write a per-file index and an install stamp, make the tree read-only, and atomically rename it into place.
5. Verify the native executables in `nativeLibraryDir`: their SHA-256 and their ELF machine/ABI.
6. Start the embedded JVM once through `libmnbe_java.so` to prove the runtime works.
7. On later launches, compare stamps and skip components that are already installed. A deep verification re-hashes every installed file. It runs when the user taps **Retry** after a toolchain error. If a file was modified, the component's stamp is removed and the component is re-extracted on the next attempt.

The same installer runs on the desktop for testing:

```sh
mnbe --install-toolchain <assetsDir> --install-root <dir> --abi x86_64 --native-dir <jniLibs/x86_64> -v
mnbe --project samples/hello --toolchain <dir> --native-dir <jniLibs/x86_64> --java <dir>/jdk/bin/java
```

`scripts/host-test.sh` automates this end to end with a host (x86_64 glibc) bundle.
