#!/usr/bin/env bash
# Host (desktop Linux) test of the engine: compiles engine-core with kotlinc, packages a
# *host* toolchain bundle with prepare_toolchain.py, installs it exactly like the app does on
# first launch, and builds the samples through the installed layout.
#
# This exercises the real pipeline (aapt2 -> kotlinc/ECJ -> D8/R8 -> APK/AAB -> apksig) but with
# x86_64 glibc binaries; it does NOT prove the Android-host (Bionic/ARM) binaries work.
#
# Required environment (paths to locally available tools):
#   JAVA_HOME      JDK 17+ (also packaged as the toolchain JDK)
#   KOTLIN_HOME    kotlin-compiler 2.2.21 distribution (contains lib/kotlin-compiler.jar)
#   AAPT2          aapt2 for the host
#   ANDROID_JAR    android-36 android.jar
#   R8_JAR         r8.jar (8.11.x)
#   APKSIGNER_JAR  apksigner.jar (apksig is on the engine classpath; also used to verify)
# Optional: ECJ_JAR, LAMBDA_STUBS, LAUNCHER_SO (libmnbe_java.so built for the host), WORK
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd)
: "${JAVA_HOME:?}" "${KOTLIN_HOME:?}" "${AAPT2:?}" "${ANDROID_JAR:?}" "${R8_JAR:?}" "${APKSIGNER_JAR:?apksig/apksigner.jar is needed on the engine classpath}"
WORK=${WORK:-/tmp/mnbe-host-test}
java="$JAVA_HOME/bin/java"
rm -rf "$WORK" && mkdir -p "$WORK"

echo "== compiling engine-core"
"$KOTLIN_HOME/bin/kotlinc" -J-Xmx2g -jvm-target 17 -nowarn -cp "$APKSIGNER_JAR" -d "$WORK/core" \
  $(find "$here/engine-core/src/main/kotlin" -name '*.kt') 2>&1 | grep -v '^warning:' || true
CP="$WORK/core:$KOTLIN_HOME/lib/kotlin-stdlib.jar:$APKSIGNER_JAR"
mnbe() { "$java" -cp "$CP" com.mobilenative.buildengine.core.cli.MainKt "$@"; }

echo "== packaging host toolchain bundle"
python3 - "$WORK/config.json" <<'EOF'
import json, os, sys
e = os.environ
cfg = {"toolchainVersion": "host-test", "compileSdk": 36, "kotlinHome": e["KOTLIN_HOME"], "r8Jar": e["R8_JAR"],
       "androidJar": e["ANDROID_JAR"], "abis": {"x86_64": {"jdk": e["JAVA_HOME"], "aapt2": e["AAPT2"]}}}
if e.get("ECJ_JAR"): cfg["ecjJar"] = e["ECJ_JAR"]
if e.get("LAMBDA_STUBS"): cfg["coreLambdaStubs"] = e["LAMBDA_STUBS"]
json.dump(cfg, open(sys.argv[1], "w"), indent=2)
EOF
python3 "$here/scripts/prepare_toolchain.py" "$WORK/config.json" --allow-host-binaries \
  --assets-out "$WORK/assets" --jnilibs-out "$WORK/jni"

launcher=()
if [ -n "${LAUNCHER_SO:-}" ]; then
  cp "$LAUNCHER_SO" "$WORK/jni/x86_64/libmnbe_java.so"
  launcher=(--java-launcher "$WORK/jni/x86_64/libmnbe_java.so" --java-home "$WORK/root/jdk")
else
  launcher=(--java "$WORK/root/jdk/bin/java")
fi

echo "== installing (first-launch path)"
mnbe --install-toolchain "$WORK/assets" --install-root "$WORK/root" --abi x86_64 -v

common=(--toolchain "$WORK/root" --native-dir "$WORK/jni/x86_64" "${launcher[@]}" --work "$WORK/w" --heap 1200)
echo "== debug APK";   mnbe --project "$here/samples/hello" "${common[@]}" --out "$WORK/out/debug"
echo "== release APK"; mnbe --project "$here/samples/hello" "${common[@]}" --variant release --out "$WORK/out/release"
echo "== release AAB"; mnbe --project "$here/samples/hello" "${common[@]}" --variant release --format aab --out "$WORK/out/aab"
echo "== planner (multi-module, Kotlin + Java): debug + release APK"
mnbe --project "$here/samples/planner" "${common[@]}" --out "$WORK/out/planner-debug"
mnbe --project "$here/samples/planner" "${common[@]}" --variant release --out "$WORK/out/planner-release"
"$AAPT2" dump badging "$WORK"/out/planner-release/*.apk | head -2
echo "== compile errors must be reported"
if mnbe --project "$here/samples/broken" "${common[@]}" --out "$WORK/out/broken"; then
  echo "FAIL: broken sample built"; exit 1
fi
"$AAPT2" dump badging "$WORK"/out/release/*.apk | head -3
"$java" -jar "$APKSIGNER_JAR" verify -v "$WORK"/out/release/*.apk | head -5
echo "== host test passed"
