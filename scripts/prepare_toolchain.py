#!/usr/bin/env python3
"""
Packages the embedded build toolchain into the Android app.

Reads a JSON config (see docs/toolchain.example.json) that points at locally available,
*Android-host* toolchain pieces and produces:

  app/src/main/assets/toolchain/manifest.json     component list + SHA-256 + sizes
  app/src/main/assets/toolchain/<id>[-<abi>].tlzma
  app/src/main/jniLibs/<abi>/lib*.so               native executables (aapt2, Dart, gen_snapshot)

Architecture-independent components (Kotlin compiler, R8, ECJ, android.jar, Maven repos)
are stored once; JDK and Flutter engine pieces are per ABI. Native executables go to
jniLibs so the package manager extracts them into nativeLibraryDir, the only location an
app targeting SDK >= 29 may exec() from.

Every ELF file is checked: it must match the ABI it is packaged for and must be linked
against Android's Bionic (interpreter /system/bin/linker[64] or static), never glibc.
Use --allow-host-binaries only to produce a desktop test bundle.

Python 3.8+, standard library only. Runs on Linux/macOS/Windows.
"""
import argparse
import hashlib
import io
import json
import lzma
import os
import re
import shutil
import struct
import sys
import tarfile
import tempfile
import zipfile

ABI_MACHINE = {"arm64-v8a": (183, True), "armeabi-v7a": (40, False), "x86_64": (62, True), "x86": (3, False)}
BIONIC_INTERPRETERS = {"/system/bin/linker64", "/system/bin/linker"}
# Libraries an app process may link against on every supported Android version (NDK stable APIs).
ANDROID_SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libandroid.so", "libjnigraphics.so",
    "libstdc++.so", "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so", "libGLESv3.so", "libOpenSLES.so",
    "libOpenMAXAL.so", "libmediandk.so", "libvulkan.so", "libnativewindow.so", "libsync.so",
    "libcamera2ndk.so", "libaaudio.so", "libamidi.so", "libbinder_ndk.so", "libneuralnetworks.so",
}
# Only what the engine runs or passes to kotlinc (see KotlinDistribution in engine-core):
# the compiler classpath, the Compose/Parcelize/Serialization plugins and runtime shims.
# Everything else in kotlinc/lib (scripting, main-kts, kapt, test libs, daemon, other
# plugins) is ~13 MB that is never used.
KOTLIN_LIB_KEEP = {
    "kotlin-compiler.jar", "kotlin-stdlib.jar", "kotlin-reflect.jar", "kotlinx-coroutines-core-jvm.jar",
    "annotations-13.0.jar", "trove4j.jar", "kotlin-script-runtime.jar",
    "compose-compiler-plugin.jar", "parcelize-compiler.jar", "parcelize-runtime.jar",
    "kotlinx-serialization-compiler-plugin.jar",
    "kotlin-stdlib-jdk7.jar", "kotlin-stdlib-jdk8.jar", "kotlin-annotations-jvm.jar",
}
# Entries removed from jars while they are repacked (see stored_copy). Each rule is safe by
# construction, not by testing alone:
#  - android.jar res/: framework drawables/layouts. aapt2 links against resources.arsc only, and
#    kotlinc/ECJ/D8/R8 read classes only. ~11 MB of the android-sdk archive.
#  - kotlin-compiler.jar natives: JNA/LZ4/Jansi binaries for other operating systems and CPUs.
#    They can never be loaded on Android or on a Linux x86-64 host; the Linux arm/aarch64/x86-64
#    files are kept so the libraries behave exactly as before.
_FOREIGN_NATIVE = re.compile(
    r"^(com/sun/jna/(darwin|win32|freebsd|openbsd|sunos|aix|linux-(armel|mips|ppc|riscv|s390|x86/|loongarch))"
    r"|net/jpountz/util/(win32|darwin|linux/(i386|ppc64le|s390x))"
    r"|org/fusesource/jansi/internal/native/(Windows|Mac|FreeBSD|Linux/(ppc64|x86/)))")
JAR_DROP = [
    (re.compile(r"^platforms/android-\d+/android\.jar$"), lambda n: n.startswith("res/")),
    (re.compile(r"^lib/kotlin-compiler\.jar$"), lambda n: bool(_FOREIGN_NATIVE.match(n)) and not n.endswith(".class")),
]
# JDK files never used by a headless compiler JVM: AWT/Java2D/font/sound/splash natives (only loaded
# when java.awt/javax.sound actually run; kotlinc touches javax.swing.Icon and java.beans only, which
# need no native code), headers, man pages, demos, sources and debug info. lib/modules is untouched.
JDK_DROP = re.compile(
    r"^(include|man|demo|sample|jmods)/"
    r"|^lib/(src\.zip|ct\.sym)$"
    r"|\.(debuginfo|diz)$"
    r"|^lib/lib(awt|awt_headless|awt_xawt|jawt|fontmanager|freetype|lcms|mlib_image|javajpeg|jsound|splashscreen)\.so$")

# Archives: tar -> LZMA ("alone" format, decoded by engine-core's LzmaInputStream). A 16 MiB
# dictionary is within 3% of 64 MiB here and keeps the decoder's window small on phones.
LZMA_FILTERS = [{"id": lzma.FILTER_LZMA1, "preset": 9, "dict_size": 16 << 20}]
# Zip extra field ("MN") marking entries that were STORED in the original jar (see TarExtractor).
ORIGINALLY_STORED_EXTRA = struct.pack("<HHB", 0x4E4D, 1, 0)


def die(msg):
    sys.stderr.write("error: %s\n" % msg)
    sys.exit(1)


# ---------------------------------------------------------------- ELF checks
def elf_info(path):
    """Returns (machine, is64, interpreter or None, [DT_NEEDED]) or None if not ELF."""
    with open(path, "rb") as f:
        data = f.read()
    if data[:4] != b"\x7fELF":
        return None
    is64 = data[4] == 2
    end = "<" if data[5] == 1 else ">"
    machine = struct.unpack_from(end + "H", data, 18)[0]
    if is64:
        phoff, = struct.unpack_from(end + "Q", data, 32)
        phentsize, phnum = struct.unpack_from(end + "HH", data, 54)
    else:
        phoff, = struct.unpack_from(end + "I", data, 28)
        phentsize, phnum = struct.unpack_from(end + "HH", data, 42)
    interp, dynamic, loads = None, None, []
    for i in range(phnum):
        off = phoff + i * phentsize
        if is64:
            p_type, _flags, p_offset, p_vaddr, _paddr, p_filesz = struct.unpack_from(end + "IIQQQQ", data, off)
        else:
            p_type, p_offset, p_vaddr, _paddr, p_filesz = struct.unpack_from(end + "IIIII", data, off)
        if p_type == 3:
            interp = data[p_offset:p_offset + p_filesz].rstrip(b"\0").decode("ascii", "replace")
        elif p_type == 2:
            dynamic = (p_offset, p_filesz)
        elif p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
    needed = []
    if dynamic:
        entries, strtab = [], None
        size = 16 if is64 else 8
        for j in range(dynamic[1] // size):
            tag, val = struct.unpack_from(end + ("qQ" if is64 else "iI"), data, dynamic[0] + j * size)
            if tag == 0:
                break
            if tag == 5:
                strtab = val
            if tag == 1:
                entries.append(val)
        if strtab is not None:
            # DT_STRTAB is a virtual address; map it to a file offset through PT_LOAD.
            str_off = next((o + strtab - v for v, o, s in loads if v <= strtab < v + s), None)
            if str_off is not None:
                for e in entries:
                    n = data[str_off + e:data.index(b"\0", str_off + e)]
                    needed.append(n.decode("ascii", "replace"))
    return machine, is64, interp, needed


def check_elf(path, abi, allow_host):
    info = elf_info(path)
    if info is None:
        return
    machine, is64, interp, needed = info
    want_machine, want64 = ABI_MACHINE[abi]
    if machine != want_machine or is64 != want64:
        die("%s is ELF machine %d (%s-bit) but is packaged for %s" % (path, machine, 64 if is64 else 32, abi))
    if allow_host:
        return
    if interp is not None and interp not in BIONIC_INTERPRETERS:
        die("%s uses interpreter %s - it is a desktop Linux (glibc/musl) binary and cannot run on Android" % (path, interp))
    glibc = [n for n in needed if n.startswith("libc.so.") or n.startswith("ld-linux") or n in ("libpthread.so.0", "libdl.so.2", "libm.so.6")]
    if glibc:
        die("%s links against glibc libraries %s; rebuild it for Android (Bionic)" % (path, ", ".join(glibc)))
    # Android's dynamic linker (5+) refuses non-PIE executables: a dynamically linked program must be
    # ET_DYN (3). Fully static executables (no interpreter) are loaded by the kernel and may be ET_EXEC.
    with open(path, "rb") as f:
        head = f.read(18)
    e_type = struct.unpack_from("<H" if head[5] == 1 else ">H", head, 16)[0]
    if e_type == 2 and interp is not None:
        die("%s is a non-PIE executable (ET_EXEC); Android only runs position-independent executables" % path)


# Loaded by every compiler run (class loading, jimage, zip/jar access, NIO, launcher support).
JVM_CORE_LIBS = {"libjvm.so", "libjava.so", "libjimage.so", "libzip.so", "libnio.so", "libnet.so", "libjli.so", "libverify.so"}


def check_jdk(home, abi):
    """The embedded JVM is loaded with dlopen(<jdk>/lib/server/libjvm.so) and LD_LIBRARY_PATH=lib:lib/server:lib/jli.
    Every DT_NEEDED of libjvm.so and the other JVM_CORE_LIBS must be inside the JDK or a public Android system library; for other
    libraries a missing dependency only matters if they are ever loaded (e.g. AWT), so it is a warning."""
    libjvm = os.path.join(home, "lib", "server", "libjvm.so")
    if not os.path.isfile(libjvm):
        die("%s: lib/server/libjvm.so not found (the launcher loads exactly this file)" % home)
    present, elfs = set(), []
    for dirpath, _, filenames in os.walk(home):
        for name in filenames:
            full = os.path.join(dirpath, name)
            if os.path.islink(full) or not os.path.isfile(full):
                continue
            info = elf_info(full)
            if info is not None:
                present.add(name)
                elfs.append((full, info[3]))
    warned = 0
    for full, needed in elfs:
        missing = [n for n in needed if n not in present and n not in ANDROID_SYSTEM_LIBS]
        if not missing:
            continue
        if os.path.basename(full) in JVM_CORE_LIBS:
            die("%s needs %s, which is neither in the JDK nor a public Android library" % (full, ", ".join(missing)))
        warned += 1
        print("  warning: %s needs %s (only a problem if the JVM loads it)" % (os.path.relpath(full, home), ", ".join(missing)))
    print("  jdk-%s: libjvm.so dependencies OK (%d ELF files, %d with optional missing deps)" % (abi, len(elfs), warned))


# ---------------------------------------------------------------- packaging
class LzmaWriter(io.RawIOBase):
    """Write-only stream that LZMA-compresses into another stream."""

    def __init__(self, f):
        self.f, self.c = f, lzma.LZMACompressor(format=lzma.FORMAT_ALONE, filters=LZMA_FILTERS)

    def writable(self):
        return True

    def write(self, b):
        self.f.write(self.c.compress(bytes(b)))
        return len(b)

    def close(self):
        if not self.closed:
            self.f.write(self.c.flush())
        super().close()


def jdk_filter(home):
    """Filter for the JDK tree: drops JDK_DROP files, except any library a kept ELF file links to."""
    elfs, dropped = {}, {}
    for dirpath, _, filenames in os.walk(home):
        for name in filenames:
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, home).replace(os.sep, "/")
            if JDK_DROP.search(rel):
                dropped[rel] = os.path.getsize(full) if os.path.isfile(full) else 0
            elif os.path.isfile(full) and not os.path.islink(full):
                info = elf_info(full)
                if info is not None:
                    elfs[rel] = info[3]
    needed = {n for deps in elfs.values() for n in deps}
    for rel in [r for r in dropped if os.path.basename(r) in needed]:
        print("  jdk: keeping %s (a kept library links to it)" % rel)
        del dropped[rel]
    print("  jdk: leaving out %d files (%.1f MB): %s" % (len(dropped), sum(dropped.values()) / 1e6,
                                                       ", ".join(sorted(os.path.basename(r) for r in dropped)[:20])))
    sizes = []
    for dirpath, _, filenames in os.walk(home):
        for name in filenames:
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, home).replace(os.sep, "/")
            if rel not in dropped and os.path.isfile(full) and not os.path.islink(full):
                sizes.append((os.path.getsize(full), rel))
    print("  jdk: largest kept files: " + ", ".join("%s %.1f MB" % (r, n / 1e6) for n, r in sorted(sizes, reverse=True)[:10]))
    return lambda rel: rel not in dropped


def stored_copy(jar, drop=None):
    """Returns a temp file with jar's entries re-written uncompressed, or None if the jar is not a
    plain zip we can round-trip (then it is shipped unchanged). LZMA then compresses the class
    files themselves (~2.5x smaller than the deflated jar); the installer re-deflates them.
    Entries for which drop(name) is true are left out."""
    try:
        src = zipfile.ZipFile(jar)
        infos = src.infolist()
    except (zipfile.BadZipFile, OSError):
        if drop:
            die("%s must be a plain zip so entries can be removed" % jar)
        return None
    if drop:
        removed = [i for i in infos if drop(i.filename)]
        if removed:
            print("  %s: removed %d entries (%.1f MB)" % (os.path.basename(jar), len(removed), sum(i.file_size for i in removed) / 1e6))
        infos = [i for i in infos if not drop(i.filename)]
    names = [i.filename for i in infos]
    if len(set(names)) != len(names) or any(i.file_size >= 0xFFFFFFFF for i in infos) or src.comment:
        return None
    fd, tmp = tempfile.mkstemp(suffix=".jar")
    os.close(fd)
    with zipfile.ZipFile(tmp, "w", zipfile.ZIP_STORED, allowZip64=False) as out:
        for i in infos:
            n = zipfile.ZipInfo(i.filename, i.date_time)
            n.external_attr, n.compress_type = i.external_attr, zipfile.ZIP_STORED
            if i.compress_type == zipfile.ZIP_STORED and not i.is_dir():
                n.extra = ORIGINALLY_STORED_EXTRA
            out.writestr(n, src.read(i))
    # Round-trip check: same entries, same CRCs.
    with zipfile.ZipFile(tmp) as chk:
        if [(i.filename, i.CRC) for i in chk.infolist()] != [(i.filename, i.CRC) for i in infos] or chk.testzip():
            die("stored copy of %s does not round-trip" % jar)
    return tmp


class Hashing(io.RawIOBase):
    def __init__(self, f):
        self.f, self.h, self.n = f, hashlib.sha256(), 0

    def writable(self):
        return True

    def write(self, b):
        self.h.update(b)
        self.n += len(b)
        return self.f.write(b)


def add_tree(tar, src, arcname, abi, allow_host, filt=None):
    """Adds src (file or directory) deterministically. Returns installed byte count."""
    total = 0
    paths = []
    if os.path.isdir(src):
        for dirpath, dirnames, filenames in os.walk(src):
            dirnames.sort()
            for name in sorted(filenames):
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, src).replace(os.sep, "/")
                if filt and not filt(rel):
                    continue
                paths.append((full, rel if arcname in (".", "") else arcname + "/" + rel))
    else:
        paths.append((src, arcname))
    root = os.path.realpath(src if os.path.isdir(src) else os.path.dirname(src))
    for full, arc in paths:
        if os.path.islink(full):
            target = os.readlink(full)
            resolved = os.path.realpath(full)
            inside = not os.path.isabs(target) and (resolved == root or resolved.startswith(root + os.sep))
            if inside:
                ti = tarfile.TarInfo(arc)
                ti.type, ti.linkname, ti.mtime, ti.mode = tarfile.SYMTYPE, target, 0, 0o777
                tar.addfile(ti)
                continue
            # The installer rejects links that leave the install dir (and the target would not
            # exist on a phone anyway): store the target's contents instead.
            if not os.path.isfile(resolved):
                die("%s is a symlink to %s, which is outside the tree and not a regular file" % (full, target))
            print("  note: %s -> %s stored as a file" % (arc, target))
            full = resolved
        if abi:
            check_elf(full, abi, allow_host)
        mode = 0o755 if os.access(full, os.X_OK) else 0o644
        drop = next((d for pattern, d in JAR_DROP if pattern.match(arc)), None)
        stored = stored_copy(full, drop) if arc.endswith(".jar") else None
        ti = tar.gettarinfo(stored or full, arc)
        ti.mtime, ti.uid, ti.gid, ti.uname, ti.gname = 0, 0, 0, "", ""
        ti.mode = mode
        if stored:
            ti.pax_headers = {"MNBE.repack": "1"}
        try:
            with open(stored or full, "rb") as f:
                tar.addfile(ti, f)
        finally:
            if stored:
                os.unlink(stored)
        total += ti.size
    return total


def write_component(out_dir, cid, abi, install_dir, entries, allow_host, optional=False):
    """entries: list of (src, arcname, filter). Returns manifest entry."""
    # Never "*.gz": Android asset packaging treats *.gz assets specially (they did not survive
    # under their original names), which would break AssetManager.open(manifest name).
    name = cid + ("-" + abi if abi else "") + ".tlzma"
    path = os.path.join(out_dir, name)
    installed = 0
    with open(path, "wb") as raw:
        hashing = Hashing(raw)
        with LzmaWriter(hashing) as lz:
            with tarfile.open(fileobj=lz, mode="w|", format=tarfile.PAX_FORMAT) as tar:
                for src, arc, filt in entries:
                    if not os.path.exists(src):
                        die("missing input for %s: %s" % (cid, src))
                    installed += add_tree(tar, src, arc, abi, allow_host, filt)
        digest, size = hashing.h.hexdigest(), hashing.n
    # Re-hash from disk: the manifest must describe the exact asset bytes.
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    assert h.hexdigest() == digest, "hash mismatch"
    print("  %-28s %8.1f MB archive, %8.1f MB installed" % (name, size / 1e6, installed / 1e6))
    return {"id": cid, "abi": abi, "archive": name, "sha256": digest, "archiveSize": size,
            "installedSize": installed, "installDir": install_dir, "optional": optional}


def sha256_file(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("config", help="toolchain config JSON")
    ap.add_argument("--app-dir", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app"))
    ap.add_argument("--assets-out", help="override output dir for archives + manifest")
    ap.add_argument("--jnilibs-out", help="override output dir for native executables")
    ap.add_argument("--allow-host-binaries", action="store_true", help="skip the Bionic check (desktop test bundles only)")
    a = ap.parse_args()

    base = os.path.dirname(os.path.abspath(a.config))
    with open(a.config) as f:
        cfg = json.load(f)

    def p(v):
        return v if os.path.isabs(v) else os.path.normpath(os.path.join(base, v))

    assets = a.assets_out or os.path.join(a.app_dir, "src", "main", "assets", "toolchain")
    jnilibs = a.jnilibs_out or os.path.join(a.app_dir, "src", "main", "jniLibs")
    shutil.rmtree(assets, ignore_errors=True)
    os.makedirs(assets)
    comps, natives = [], {}
    print("Packaging toolchain %s" % cfg["toolchainVersion"])

    # --- architecture independent
    kotlin_lib = os.path.join(p(cfg["kotlinHome"]), "lib")
    comps.append(write_component(assets, "kotlinc", None, "kotlinc", [
        (kotlin_lib, "lib", lambda rel: rel in KOTLIN_LIB_KEEP),
        (os.path.join(p(cfg["kotlinHome"]), "build.txt"), "build.txt", None),
    ], a.allow_host_binaries))
    comps.append(write_component(assets, "r8", None, "r8", [(p(cfg["r8Jar"]), "r8.jar", None)], a.allow_host_binaries))
    if cfg.get("ecjJar"):
        comps.append(write_component(assets, "ecj", None, "ecj", [(p(cfg["ecjJar"]), "ecj.jar", None)], a.allow_host_binaries))
    sdk = [(p(cfg["androidJar"]), "platforms/android-%d/android.jar" % cfg.get("compileSdk", 36), None)]
    if cfg.get("coreLambdaStubs"):
        sdk.append((p(cfg["coreLambdaStubs"]), "build-tools/core-lambda-stubs.jar", None))
    comps.append(write_component(assets, "android-sdk", None, "android-sdk", sdk, a.allow_host_binaries))
    for name, repo in sorted(cfg.get("mavenRepos", {}).items()):
        comps.append(write_component(assets, "maven-" + name, None, "maven/" + name, [(p(repo), ".", None)], a.allow_host_binaries))
    fl = cfg.get("flutter")
    if fl:
        comps.append(write_component(assets, "flutter-sdk", None, "flutter/sdk", [(p(fl["sdk"]), ".", None)], a.allow_host_binaries, optional=True))
        comps.append(write_component(assets, "flutter-snapshots", None, "flutter/core-snapshots",
                                     [(p(fl["coreSnapshots"]), ".", None)], a.allow_host_binaries, optional=True))
        if fl.get("pubCache"):
            comps.append(write_component(assets, "pub-cache", None, "flutter/pub-cache", [(p(fl["pubCache"]), ".", None)],
                                         a.allow_host_binaries, optional=True))

    # --- per ABI
    for abi, spec in sorted(cfg["abis"].items()):
        if abi not in ABI_MACHINE:
            die("unknown ABI %s" % abi)
        if not a.allow_host_binaries:
            check_jdk(p(spec["jdk"]), abi)
        comps.append(write_component(assets, "jdk", abi, "jdk", [(p(spec["jdk"]), ".", jdk_filter(p(spec["jdk"])))], a.allow_host_binaries))
        libdir = os.path.join(jnilibs, abi)
        os.makedirs(libdir, exist_ok=True)
        exe = {"libaapt2.so": spec["aapt2"]}
        exe.update(spec.get("natives", {}))  # e.g. libdart.so, libgen_snapshot_arm64.so
        natives[abi] = {}
        for so_name, src in sorted(exe.items()):
            src = p(src)
            check_elf(src, abi, a.allow_host_binaries)
            dst = os.path.join(libdir, so_name)
            shutil.copyfile(src, dst)
            os.chmod(dst, 0o755)
            natives[abi][so_name] = sha256_file(dst)
            print("  jniLibs/%s/%s" % (abi, so_name))
        natives[abi]["libmnbe_java.so"] = ""  # built by Gradle (app/native); presence + ABI verified at runtime

    manifest = {
        "formatVersion": 1,
        "toolchainVersion": cfg["toolchainVersion"],
        "components": comps,
        "nativeExecutables": natives,
        "versions": cfg.get("versions", {}),
    }
    with open(os.path.join(assets, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2)
    total = sum(c["archiveSize"] for c in comps)
    print("Wrote %d components (%.1f MB compressed) to %s" % (len(comps), total / 1e6, assets))


if __name__ == "__main__":
    main()
