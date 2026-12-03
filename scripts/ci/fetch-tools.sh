#!/usr/bin/env bash
# Downloads the pieces of the embedded toolchain into $1 (default: toolchain-build/).
# Used by CI (.github/workflows/ci.yml) and usable locally. Idempotent: finished pieces are skipped.
#
#   kotlinc/            kotlin-compiler 2.2.21 (JetBrains GitHub release, SHA-256 pinned)
#   r8.jar              R8/D8 8.11.x (Google Maven)
#   ecj.jar             Eclipse Java compiler 4.6.1 (Maven Central)
#   aapt2-<abi>         aapt2 built for an Android host (lzhiyong/android-sdk-tools, SHA-256 pinned)
#   jre-<abi>/          OpenJDK 17 JRE built for Android (PojavLauncherTeam/android-openjdk-build-multiarch)
#   versions.json       resolved versions
set -euo pipefail
D=$(mkdir -p "${1:-toolchain-build}" && cd "${1:-toolchain-build}" && pwd)
cd "$D"

KOTLIN_VERSION=2.2.21
KOTLIN_SHA256=a623871f1cd9c938946948b70ef9170879f0758043885bbd30c32f024e511714
R8_LINE=8.11
ECJ_VERSION=4.6.1
AAPT2_RELEASE=37.0.0
declare -A AAPT2_ZIP=([arm64-v8a]=aarch64 [armeabi-v7a]=arm)
declare -A AAPT2_SHA256=(
  [arm64-v8a]=f6a4783f86e4edb164df6e5444681f817039f5a75f626299e55904e82795e234
  [armeabi-v7a]=2457193a5544107d8abbe2286bad2bf8a9ebc7e5aa1464598a827462fd1ca3d6
)
PJ=https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download
declare -A JRE_URL=(
  [arm64-v8a]=$PJ/jre17-ec28559/jre17-arm64-20210825-release.tar.xz
  [armeabi-v7a]=$PJ/jre17-ec28559/jre17-arm-20210914-release.tar.xz
)

fetch() { curl -fsSL --retry 3 --retry-delay 5 -o "$2" "$1"; }
verify() { echo "$2  $1" | sha256sum -c --quiet - || { echo "SHA-256 mismatch for $1" >&2; exit 1; }; }

if [ ! -f kotlinc/lib/kotlin-compiler.jar ]; then
  echo "kotlin-compiler $KOTLIN_VERSION"
  fetch "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip" kotlinc.zip
  verify kotlinc.zip "$KOTLIN_SHA256"
  rm -rf kotlinc && unzip -q kotlinc.zip && rm kotlinc.zip
fi

if [ ! -f r8.jar ]; then
  R8_VERSION=$(curl -fsSL https://dl.google.com/dl/android/maven2/com/android/tools/r8/maven-metadata.xml |
    grep -oE "<version>${R8_LINE//./\\.}\.[0-9]+</version>" | sed -E 's#</?version>##g' | sort -V | tail -1)
  [ -n "$R8_VERSION" ] || { echo "no R8 $R8_LINE.x release found" >&2; exit 1; }
  echo "r8 $R8_VERSION"
  fetch "https://dl.google.com/dl/android/maven2/com/android/tools/r8/$R8_VERSION/r8-$R8_VERSION.jar" r8.jar
  echo "$R8_VERSION" > r8.version
fi

if [ ! -f ecj.jar ]; then
  echo "ecj $ECJ_VERSION"
  fetch "https://repo1.maven.org/maven2/org/eclipse/jdt/core/compiler/ecj/$ECJ_VERSION/ecj-$ECJ_VERSION.jar" ecj.jar
fi

for abi in arm64-v8a armeabi-v7a; do
  if [ ! -f "aapt2-$abi" ]; then
    echo "aapt2 $AAPT2_RELEASE ($abi)"
    zip="aapt2-$abi.zip"
    fetch "https://github.com/lzhiyong/android-sdk-tools/releases/download/$AAPT2_RELEASE/android-sdk-tools-static-${AAPT2_ZIP[$abi]}.zip" "$zip"
    verify "$zip" "${AAPT2_SHA256[$abi]}"
    rm -rf "x-$abi" && mkdir "x-$abi" && unzip -q "$zip" -d "x-$abi"
    bin=$(find "x-$abi" -type f -name aapt2 | head -1)
    [ -n "$bin" ] || { echo "aapt2 not found in $zip" >&2; exit 1; }
    cp "$bin" "aapt2-$abi" && chmod 755 "aapt2-$abi" && rm -rf "x-$abi" "$zip"
  fi
  if [ ! -f "jre-$abi/lib/server/libjvm.so" ]; then
    echo "JRE 17 ($abi)"
    fetch "${JRE_URL[$abi]}" "jre-$abi.tar.xz"
    sha256sum "jre-$abi.tar.xz"
    rm -rf "jre-$abi" && mkdir "jre-$abi" && tar -xJf "jre-$abi.tar.xz" -C "jre-$abi" && rm "jre-$abi.tar.xz"
    # Archives may wrap everything in one top-level directory.
    top=$(find "jre-$abi" -mindepth 1 -maxdepth 1)
    if [ "$(echo "$top" | wc -l)" = 1 ] && [ -d "$top/lib" ]; then mv "$top"/* "jre-$abi"/ && rmdir "$top"; fi
    # The launcher loads lib/server/libjvm.so; 32-bit builds may only ship the client VM.
    if [ ! -f "jre-$abi/lib/server/libjvm.so" ] && [ -f "jre-$abi/lib/client/libjvm.so" ]; then
      echo "  using the client VM as lib/server"
      mv "jre-$abi/lib/client" "jre-$abi/lib/server"
    fi
    [ -f "jre-$abi/lib/server/libjvm.so" ] || { echo "jre-$abi has no libjvm.so" >&2; find "jre-$abi" -maxdepth 3 | head -50; exit 1; }
    file "jre-$abi/lib/server/libjvm.so" "jre-$abi/bin/java" || true
  fi
done

cat > versions.json <<EOF
{"kotlin": "$KOTLIN_VERSION", "r8": "$(cat r8.version)", "ecj": "$ECJ_VERSION", "aapt2": "$AAPT2_RELEASE", "jdk": "17"}
EOF
echo "Toolchain inputs ready in $D"
