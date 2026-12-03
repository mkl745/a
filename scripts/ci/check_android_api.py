#!/usr/bin/env python3
"""Check that compiled engine bytecode only uses JDK APIs that exist on Android.

engine-core runs inside the app process on ART, not on a desktop JVM, so every
java.*/javax.*/org.w3c.*/org.xml.* class, method or field it references must be
available at the app's minSdk. Host tests run on a JDK 17 and cannot catch e.g.
List.of() (API 30), String.strip() (API 33) or InputStream.transferTo() (API 33).

Usage:
  check_android_api.py --api-versions <sdk>/platforms/android-36/data/api-versions.xml \
      --min-sdk 26 <classes-dir-or-jar>...
  check_android_api.py --android-jar android-28.jar <classes-dir-or-jar>...   (presence only)
"""
from __future__ import annotations

import argparse
import struct
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

CHECKED_PREFIXES = ("java/", "javax/", "org/w3c/", "org/xml/", "org/json/")
# Signature-polymorphic methods: their descriptors at call sites never match the declaration.
POLYMORPHIC = {("java/lang/invoke/MethodHandle", "invoke"), ("java/lang/invoke/MethodHandle", "invokeExact"),
               ("java/lang/invoke/VarHandle", None)}
# invokedynamic bootstrap classes that D8 always desugars (lambdas, string concat, records).
DESUGARED_CLASSES = {"java/lang/invoke/LambdaMetafactory", "java/lang/invoke/StringConcatFactory",
                     "java/lang/runtime/ObjectMethods"}


# ---------------------------------------------------------------- class files
class ClassInfo:
    __slots__ = ("name", "super", "interfaces", "methods", "fields", "refs")

    def __init__(self):
        self.name = ""
        self.super = None
        self.interfaces: list[str] = []
        self.methods: set[str] = set()   # name+descriptor
        self.fields: set[str] = set()
        self.refs: list[tuple[str, str, str | None, str | None]] = []  # (kind, owner, member, desc)


def parse_class(data: bytes, want_refs: bool) -> ClassInfo:
    if data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("not a class file")
    pos = 8
    (count,) = struct.unpack_from(">H", data, pos)
    pos += 2
    cp: list = [None] * count
    i = 1
    while i < count:
        tag = data[pos]
        pos += 1
        if tag == 1:
            (ln,) = struct.unpack_from(">H", data, pos)
            pos += 2
            cp[i] = ("utf8", data[pos:pos + ln].decode("utf-8", "replace"))
            pos += ln
        elif tag in (3, 4):
            pos += 4
        elif tag in (5, 6):
            pos += 8
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            (idx,) = struct.unpack_from(">H", data, pos)
            cp[i] = ({7: "class", 8: "string", 16: "mtype", 19: "module", 20: "package"}[tag], idx)
            pos += 2
        elif tag in (9, 10, 11, 12, 17, 18):
            a, b = struct.unpack_from(">HH", data, pos)
            cp[i] = ({9: "field", 10: "method", 11: "imethod", 12: "nat", 17: "dyn", 18: "indy"}[tag], a, b)
            pos += 4
        elif tag == 15:
            pos += 3
        else:
            raise ValueError(f"bad constant pool tag {tag}")
        i += 1

    def utf(idx):
        return cp[idx][1]

    def cls(idx):
        return utf(cp[idx][1]) if idx else None

    info = ClassInfo()
    pos += 2  # access flags
    this_idx, super_idx, n_if = struct.unpack_from(">HHH", data, pos)
    pos += 6
    info.name = cls(this_idx)
    info.super = cls(super_idx)
    for _ in range(n_if):
        (idx,) = struct.unpack_from(">H", data, pos)
        pos += 2
        info.interfaces.append(cls(idx))
    for target in (info.fields, info.methods):
        (n,) = struct.unpack_from(">H", data, pos)
        pos += 2
        for _ in range(n):
            _acc, name_idx, desc_idx, n_attr = struct.unpack_from(">HHHH", data, pos)
            pos += 8
            target.add(utf(name_idx) + ("" if target is info.fields else utf(desc_idx)))
            for _ in range(n_attr):
                _an, alen = struct.unpack_from(">HI", data, pos)
                pos += 6 + alen

    if want_refs:
        for entry in cp:
            if not entry:
                continue
            if entry[0] == "class":
                name = utf(entry[1])
                while name.startswith("["):
                    name = name[1:]
                if name.startswith("L") and name.endswith(";"):
                    name = name[1:-1]
                info.refs.append(("class", name, None, None))
            elif entry[0] in ("field", "method", "imethod"):
                owner = cls(entry[1])
                while owner and owner.startswith("["):
                    owner = None  # array clone() etc.
                if owner is None:
                    continue
                nat = cp[entry[2]]
                info.refs.append((entry[0], owner, utf(nat[1]), utf(nat[2])))
    return info


def iter_class_bytes(path: Path):
    if path.is_dir():
        for f in sorted(path.rglob("*.class")):
            yield str(f.relative_to(path)), f.read_bytes()
    elif zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            for n in z.namelist():
                if n.endswith(".class") and not n.startswith("META-INF/"):
                    yield n, z.read(n)
    else:
        raise SystemExit(f"error: {path} is neither a directory nor a jar")


# ---------------------------------------------------------------- API databases
class ApiDb:
    """Maps class -> (since, supers, {member: since})."""

    def __init__(self):
        self.classes: dict[str, tuple[int, list[str], dict[str, int]]] = {}

    @classmethod
    def from_api_versions(cls, path: Path) -> "ApiDb":
        db = cls()
        for c in ET.parse(path).getroot().iter("class"):
            since = int(c.get("since", "1"))
            if c.get("removed"):
                continue
            supers = [e.get("name") for e in c if e.tag in ("extends", "implements") and not e.get("removed")]
            members: dict[str, int] = {}
            for m in c:
                if m.tag in ("method", "field") and not m.get("removed"):
                    members[m.get("name")] = int(m.get("since", since))
            db.classes[c.get("name")] = (since, supers, members)
        return db

    @classmethod
    def from_android_jar(cls, path: Path) -> "ApiDb":
        db = cls()
        for _n, data in iter_class_bytes(path):
            ci = parse_class(data, want_refs=False)
            supers = ([ci.super] if ci.super else []) + ci.interfaces
            db.classes[ci.name] = (1, supers, {m: 1 for m in ci.methods | ci.fields})
        return db

    def class_since(self, name: str) -> int | None:
        c = self.classes.get(name)
        return c[0] if c else None

    def member_since(self, owner: str, member: str, is_field: bool) -> int | None:
        """Lowest API level at which `member` resolves on `owner` (walking supertypes)."""
        best = None
        seen = set()
        stack = [owner]
        while stack:
            cur = stack.pop()
            if cur in seen or cur not in self.classes:
                continue
            seen.add(cur)
            csince, supers, members = self.classes[cur]
            hit = members.get(member)
            if hit is not None:
                level = max(hit, csince)
                best = level if best is None else min(best, level)
            stack.extend(supers)
            if not supers and cur != "java/lang/Object":
                stack.append("java/lang/Object")
        return best


# ---------------------------------------------------------------- main
def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--api-versions", type=Path)
    src.add_argument("--android-jar", type=Path)
    ap.add_argument("--min-sdk", type=int, default=26)
    ap.add_argument("--backported", type=Path,
                    help="output of `java -cp r8.jar com.android.tools.r8.BackportedMethodList --min-api N`; "
                         "methods D8 rewrites for older devices are accepted")
    ap.add_argument("inputs", nargs="+", type=Path)
    args = ap.parse_args()

    if args.api_versions:
        db = ApiDb.from_api_versions(args.api_versions)
        min_sdk = args.min_sdk
        mode = f"api-versions.xml, minSdk {min_sdk}"
    else:
        db = ApiDb.from_android_jar(args.android_jar)
        min_sdk = 10**6  # presence only
        mode = f"presence in {args.android_jar.name}"

    backported: set[str] = set()
    if args.backported:
        for line in args.backported.read_text().splitlines():
            line = line.strip()
            if "#" in line:
                backported.add(line)  # java/util/List#of()Ljava/util/List;

    own: dict[str, ClassInfo] = {}
    for inp in args.inputs:
        for _n, data in iter_class_bytes(inp):
            ci = parse_class(data, want_refs=True)
            own[ci.name] = ci

    problems: dict[str, set[str]] = {}
    checked = 0
    for ci in own.values():
        for kind, owner, member, desc in ci.refs:
            if not owner.startswith(CHECKED_PREFIXES) or owner in own:
                continue
            if (owner, member) in POLYMORPHIC or (owner, None) in POLYMORPHIC or owner in DESUGARED_CLASSES:
                continue
            if kind != "class" and f"{owner}#{member}{desc if kind != 'field' else ''}" in backported:
                continue
            checked += 1
            csince = db.class_since(owner)
            if csince is None:
                problems.setdefault(f"class {owner} does not exist on Android", set()).add(ci.name)
                continue
            if csince > min_sdk:
                problems.setdefault(f"class {owner} requires API {csince}", set()).add(ci.name)
                continue
            if kind == "class":
                continue
            key = member if kind == "field" else member + desc
            since = db.member_since(owner, key, kind == "field")
            pretty = f"{owner.replace('/', '.')}.{member}{'' if kind == 'field' else desc}"
            if since is None:
                problems.setdefault(f"{pretty} does not exist on Android", set()).add(ci.name)
            elif since > min_sdk:
                problems.setdefault(f"{pretty} requires API {since}", set()).add(ci.name)

    print(f"Checked {checked} JDK references from {len(own)} classes ({mode})")
    for msg in sorted(problems):
        users = sorted(problems[msg])
        shown = ", ".join(u.split("/")[-1] for u in users[:4]) + (" …" if len(users) > 4 else "")
        print(f"::error title=Android API::{msg}  (used by {shown})")
    if problems:
        print(f"{len(problems)} JDK API(s) unavailable on Android at minSdk {args.min_sdk}", file=sys.stderr)
        return 1
    print("All referenced JDK APIs are available on Android.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
