#!/usr/bin/env python3
"""
Writes the toolchain config for one ABI from the inputs fetched by fetch-tools.sh and runs
prepare_toolchain.py, which fills app/src/main/assets/toolchain and app/src/main/jniLibs.

Usage: bundle-toolchain.py <abi> [--tools toolchain-build] [--version <toolchainVersion>]
Needs ANDROID_HOME (platforms;android-36, build-tools;36.0.0) and, if the JRE needs
libc++_shared.so without shipping it, ANDROID_NDK_HOME / the NDK under ANDROID_HOME.
"""
import argparse
import glob
import json
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import prepare_toolchain as pt  # noqa: E402

NDK_TRIPLE = {"arm64-v8a": "aarch64-linux-android", "armeabi-v7a": "arm-linux-androideabi"}


def ndk_dir():
    for c in [os.environ.get("ANDROID_NDK_HOME"), os.environ.get("ANDROID_NDK_ROOT")]:
        if c and os.path.isdir(c):
            return c
    found = sorted(glob.glob(os.path.join(os.environ["ANDROID_HOME"], "ndk", "*")))
    return found[-1] if found else None


def add_cxx_runtime_if_needed(jre, abi):
    present, needs = set(), False
    for dirpath, _, files in os.walk(jre):
        for f in files:
            full = os.path.join(dirpath, f)
            if os.path.islink(full):
                continue
            info = pt.elf_info(full)
            if info is None:
                continue
            present.add(f)
            needs |= "libc++_shared.so" in info[3]
    if needs and "libc++_shared.so" not in present:
        ndk = ndk_dir() or sys.exit("JRE needs libc++_shared.so but no NDK was found")
        src = os.path.join(ndk, "toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib", NDK_TRIPLE[abi], "libc++_shared.so")
        shutil.copyfile(src, os.path.join(jre, "lib", "libc++_shared.so"))
        print("Added libc++_shared.so from the NDK to jre-%s/lib" % abi)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("abi", choices=sorted(NDK_TRIPLE))
    ap.add_argument("--tools", default="toolchain-build")
    ap.add_argument("--version", default="dev")
    a = ap.parse_args()
    tools = os.path.abspath(a.tools)
    sdk = os.environ["ANDROID_HOME"]
    jre = os.path.join(tools, "jre-" + a.abi)
    add_cxx_runtime_if_needed(jre, a.abi)
    with open(os.path.join(tools, "versions.json")) as f:
        versions = json.load(f)
    cfg = {
        "toolchainVersion": a.version,
        "compileSdk": 36,
        "kotlinHome": os.path.join(tools, "kotlinc"),
        "r8Jar": os.path.join(tools, "r8.jar"),
        "ecjJar": os.path.join(tools, "ecj.jar"),
        "androidJar": os.path.join(sdk, "platforms", "android-36", "android.jar"),
        "coreLambdaStubs": os.path.join(sdk, "build-tools", "36.0.0", "core-lambda-stubs.jar"),
        "abis": {a.abi: {"jdk": jre, "aapt2": os.path.join(tools, "aapt2-" + a.abi)}},
        "versions": versions,
    }
    path = os.path.join(tools, "toolchain-%s.json" % a.abi)
    with open(path, "w") as f:
        json.dump(cfg, f, indent=2)
    subprocess.check_call([sys.executable, os.path.join(os.path.dirname(HERE), "prepare_toolchain.py"), path])


if __name__ == "__main__":
    main()
