#!/usr/bin/env python3
"""
Compiles every regular expression literal in the Kotlin sources with ICU - the engine behind
java.util.regex on Android - and fails on patterns that only desktop Java accepts.

Android's regex engine is stricter than OpenJDK's. For example, an unescaped literal '}' is a
syntax error on Android ("Syntax error in regexp pattern"), but fine on a desktop JVM, so host
tests cannot catch it.

Checked call sites: Regex("..."), Regex(\"\"\"...\"\"\"), "...".toRegex(), Pattern.compile("..."),
String.matches("...") - with string templates replaced by a plain placeholder.

Usage: check_android_regex.py [src-dir ...]      (needs: pip install pyicu-wheels)
"""
import os
import re
import sys

try:
    import icu
except ImportError:
    sys.exit("PyICU is required: pip install pyicu-wheels")

CALLS_BEFORE = re.compile(r"(?:\bRegex|Pattern\.compile|\.matches)\s*\(\s*$")
CALL_AFTER = re.compile(r"^\s*\.toRegex\s*\(")
PLACEHOLDER = "x"


def skip_template(src, i):
    """src[i] is just after '${'; returns the index after the matching '}'."""
    depth = 1
    while i < len(src) and depth:
        c = src[i]
        if c == '"':
            i = read_string(src, i)[0]
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
        i += 1
    return i


def read_string(src, i):
    """src[i] is the opening quote. Returns (end_index, value, is_raw)."""
    if src.startswith('"""', i):
        j, out = i + 3, []
        while j < len(src):
            if src.startswith('"""', j):
                while src.startswith('""""', j):  # extra quotes belong to the content
                    out.append('"')
                    j += 1
                return j + 3, "".join(out), True
            if src.startswith("${'$'}", j):
                out.append("$")
                j += 6
            elif src.startswith("${", j):
                out.append(PLACEHOLDER)
                j = skip_template(src, j + 2)
            elif src[j] == "$" and j + 1 < len(src) and (src[j + 1].isalpha() or src[j + 1] == "_"):
                out.append(PLACEHOLDER)
                j += 1
                while j < len(src) and (src[j].isalnum() or src[j] == "_"):
                    j += 1
            else:
                out.append(src[j])
                j += 1
        return j, "".join(out), True
    j, out = i + 1, []
    escapes = {"n": "\n", "t": "\t", "r": "\r", "b": "\b", "\\": "\\", '"': '"', "'": "'", "$": "$"}
    while j < len(src) and src[j] != '"':
        c = src[j]
        if c == "\\":
            nxt = src[j + 1]
            if nxt == "u":
                out.append(chr(int(src[j + 2:j + 6], 16)))
                j += 6
            else:
                out.append(escapes.get(nxt, nxt))
                j += 2
            continue
        if src.startswith("${", j):
            out.append(PLACEHOLDER)
            j = skip_template(src, j + 2)
            continue
        if c == "$" and j + 1 < len(src) and (src[j + 1].isalpha() or src[j + 1] == "_"):
            out.append(PLACEHOLDER)
            j += 1
            while j < len(src) and (src[j].isalnum() or src[j] == "_"):
                j += 1
            continue
        out.append(c)
        j += 1
    return j + 1, "".join(out), False


def literals(src):
    i = 0
    while i < len(src):
        if src.startswith("//", i):
            i = src.find("\n", i)
            i = len(src) if i < 0 else i
        elif src.startswith("/*", i):
            i = src.find("*/", i + 2)
            i = len(src) if i < 0 else i + 2
        elif src[i] == "'":  # char literal such as '"' or '\''
            i = src.find("'", i + 2 if src[i + 1] == "\\" else i + 1) + 1
        elif src[i] == '"':
            end, value, raw = read_string(src, i)
            yield i, end, value
            i = end
        else:
            i += 1


def main():
    roots = sys.argv[1:] or ["engine-core/src/main/kotlin", "app/src/main/java"]
    checked, bad = 0, []
    for root in roots:
        for dirpath, _, files in os.walk(root):
            for f in sorted(files):
                if not f.endswith(".kt"):
                    continue
                path = os.path.join(dirpath, f)
                src = open(path, encoding="utf-8").read()
                for start, end, value in literals(src):
                    if not (CALLS_BEFORE.search(src[max(0, start - 40):start]) or CALL_AFTER.match(src[end:end + 20])):
                        continue
                    checked += 1
                    try:
                        icu.RegexPattern.compile(value)
                    except icu.ICUError as e:
                        line = src.count("\n", 0, start) + 1
                        bad.append("%s:%d: %r  (%s)" % (path, line, value, e.args[0] if e.args else e))
    print("Compiled %d regex literals with ICU %s" % (checked, icu.ICU_VERSION))
    for b in bad:
        print("error: " + b)
    if bad:
        print("These patterns work on a desktop JVM but throw PatternSyntaxException on Android. Escape literal '{' and '}' as \\{ \\}.")
        sys.exit(1)


if __name__ == "__main__":
    main()
