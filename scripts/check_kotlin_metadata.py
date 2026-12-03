#!/usr/bin/env python3
"""
Fails if a Maven repository contains Kotlin code the bundled compiler cannot read.

The bundled kotlinc (2.2.x) reads Kotlin metadata up to version 2.3.0. A library built with a
newer Kotlin would fail the on-device build with "compiled with an incompatible version of
Kotlin". This script finds such libraries before they are packaged.

The metadata version is read from META-INF/*.kotlin_module (a big-endian int count followed by
the version ints) in every .jar and in the classes.jar of every .aar.

Usage: check_kotlin_metadata.py <repo> [<repo> ...] [--max 2.3.0]
"""
import argparse
import io
import os
import struct
import sys
import zipfile


def module_versions(zf):
    for name in zf.namelist():
        if name.startswith("META-INF/") and name.endswith(".kotlin_module"):
            data = zf.read(name)
            if len(data) < 4:
                continue
            n = struct.unpack(">i", data[:4])[0]
            if 0 < n <= 5 and len(data) >= 4 + 4 * n:
                yield name, struct.unpack(">%di" % n, data[4:4 + 4 * n])


def scan(path):
    try:
        with zipfile.ZipFile(path) as z:
            if path.endswith(".aar"):
                if "classes.jar" not in z.namelist():
                    return
                with zipfile.ZipFile(io.BytesIO(z.read("classes.jar"))) as inner:
                    yield from module_versions(inner)
            else:
                yield from module_versions(z)
    except zipfile.BadZipFile:
        print("warning: not a zip file: %s" % path)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("repos", nargs="+")
    ap.add_argument("--max", default="2.3.0", help="highest metadata version the bundled compiler reads")
    a = ap.parse_args()
    limit = tuple(int(x) for x in a.max.split("."))
    bad, checked, newest = [], 0, (0,)
    for repo in a.repos:
        for dirpath, _, files in os.walk(repo):
            for f in sorted(files):
                if not (f.endswith(".jar") or f.endswith(".aar")) or f.endswith(("-sources.jar", "-javadoc.jar")):
                    continue
                path = os.path.join(dirpath, f)
                for entry, version in scan(path):
                    checked += 1
                    newest = max(newest, version)
                    if version[:3] > limit:
                        bad.append((os.path.relpath(path, repo), entry, version))
    print("Checked %d Kotlin modules; newest metadata %s; limit %s" % (checked, ".".join(map(str, newest)), a.max))
    if bad:
        for path, entry, version in bad:
            print("error: %s (%s) has Kotlin metadata %s > %s" % (path, entry, ".".join(map(str, version)), a.max))
        print("Pin these libraries to versions built with Kotlin <= %s, or upgrade the bundled kotlinc and R8 together." % a.max)
        sys.exit(1)


if __name__ == "__main__":
    main()
