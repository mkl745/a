#!/usr/bin/env python3
"""
Checks that a built compiler-app APK really carries a usable embedded toolchain for <abi>:
  * assets/toolchain/manifest.json exists, and every archive it lists for <abi> is present,
    stored uncompressed (streamable by AssetManager) and has the size recorded in the manifest
  * lib/<abi>/ contains the toolchain executables (libaapt2.so, libmnbe_java.so, ...) and
    every ELF there is built for <abi>; no other ABI is packed
Prints a summary (also to $GITHUB_STEP_SUMMARY and as a ::notice annotation).

Usage: verify-apk.py <apk> <abi>
"""
import json
import os
import struct
import sys
import zipfile

MACHINE = {"arm64-v8a": (183, 2), "armeabi-v7a": (40, 1), "x86_64": (62, 2), "x86": (3, 1)}
REQUIRED_NATIVES = ["libaapt2.so", "libmnbe_java.so"]


def main():
    apk, abi = sys.argv[1], sys.argv[2]
    problems, lines = [], []
    z = zipfile.ZipFile(apk)
    names = {i.filename: i for i in z.infolist()}

    manifest_entry = names.get("assets/toolchain/manifest.json")
    if manifest_entry is None:
        problems.append("assets/toolchain/manifest.json is missing (APK built without the toolchain)")
        manifest = {"components": [], "nativeExecutables": {}}
    else:
        manifest = json.loads(z.read(manifest_entry))
        lines.append("toolchain %s, versions %s" % (manifest.get("toolchainVersion"), manifest.get("versions")))

    total = 0
    for c in manifest["components"]:
        if c.get("abi") not in (None, abi):
            continue
        e = names.get("assets/toolchain/" + c["archive"])
        if e is None:
            problems.append("archive %s is missing" % c["archive"])
            continue
        if e.compress_type != zipfile.ZIP_STORED:
            problems.append("archive %s is compressed in the APK (must be stored)" % c["archive"])
        if e.file_size != c["archiveSize"]:
            problems.append("archive %s has %d bytes, manifest says %d" % (c["archive"], e.file_size, c["archiveSize"]))
        total += e.file_size
        lines.append("  %-28s %7.1f MB -> %s" % (c["archive"], e.file_size / 1e6, c["installDir"]))

    assets = sorted(n for n in names if n.startswith("assets/toolchain/"))
    lines.append("assets/toolchain: " + ", ".join("%s (%s, %.1f MB)" % (n[len("assets/toolchain/"):],
                 "stored" if names[n].compress_type == zipfile.ZIP_STORED else "deflated", names[n].file_size / 1e6) for n in assets))
    abis = sorted({n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2})
    if abis != [abi]:
        problems.append("native libraries for %s packed, expected only %s" % (abis, abi))
    natives = sorted(n.split("/")[-1] for n in names if n.startswith("lib/%s/" % abi))
    for req in REQUIRED_NATIVES + sorted(manifest.get("nativeExecutables", {}).get(abi, {})):
        if req not in natives:
            problems.append("lib/%s/%s is missing" % (abi, req))
    # The app re-hashes these after installation; anything that rewrites them during packaging
    # (e.g. AGP's debug-symbol stripping) makes the toolchain fail verification on the device.
    import hashlib
    for so, sha in sorted(manifest.get("nativeExecutables", {}).get(abi, {}).items()):
        entry = "lib/%s/%s" % (abi, so)
        if sha and entry in names:
            actual = hashlib.sha256(z.read(entry)).hexdigest()
            if actual != sha:
                problems.append("%s was modified during packaging (SHA-256 %s, manifest %s)" % (entry, actual[:12], sha[:12]))
            else:
                lines.append("%s: SHA-256 matches manifest" % entry)
    want_machine, want_class = MACHINE[abi]
    for n in natives:
        head = z.read("lib/%s/%s" % (abi, n))[:20]
        if head[:4] != b"\x7fELF":
            problems.append("lib/%s/%s is not an ELF file" % (abi, n))
            continue
        machine = struct.unpack_from("<H", head, 18)[0]
        if machine != want_machine or head[4] != want_class:
            problems.append("lib/%s/%s is ELF machine %d class %d, expected %d/%d" % (abi, n, machine, head[4], want_machine, want_class))
    lines.append("lib/%s: %s" % (abi, ", ".join(natives)))

    summary = "%s: %.1f MB APK, %.1f MB toolchain archives, %d native libs" % (
        os.path.basename(apk), os.path.getsize(apk) / 1e6, total / 1e6, len(natives))
    print(summary)
    print("\n".join(lines))
    step = os.environ.get("GITHUB_STEP_SUMMARY")
    if step:
        with open(step, "a") as f:
            f.write("### %s\n```\n%s\n```\n" % (summary, "\n".join(lines + ["problems: %s" % (problems or "none")])))
    if os.environ.get("GITHUB_ACTIONS"):
        body = (summary + "\n" + "\n".join(lines)).replace("%", "%25").replace("\n", "%0A")
        print("::notice title=APK contents (%s)::%s" % (abi, body))
    if problems:
        for p in problems:
            print("::error::%s" % p if os.environ.get("GITHUB_ACTIONS") else "error: " + p)
        sys.exit(1)


if __name__ == "__main__":
    main()
