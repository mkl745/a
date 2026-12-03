#!/usr/bin/env python3
"""Drives the engine-built planner sample on an emulator and reports every crash.

Usage: planner-ui-smoke.py <apk> [<apk> ...]   (needs `adb` with one device attached)

For each APK: install, open the dashboard, open Settings and exercise every control there
(theme radio buttons, sort spinner, sample data, clear completed, share, export, import,
rotation, "don't keep activities"), then the other screens. After every step the crash
buffer is checked; a crash is printed in full, reported as a GitHub error annotation (so it
shows up on the run page), and the app is restarted so later steps still run.
Exit status: 1 if anything crashed, else 0.
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

crashes = []
log_lines = []


def log(msg):
    print(msg, flush=True)
    log_lines.append(msg)


def adb(*args, check=False, timeout=60):
    r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {r.stderr.strip()}")
    return r.stdout


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def package_of(apk):
    # Debug builds use the ".debug" applicationId suffix; read the real id from the APK.
    aapt2 = os.environ.get("AAPT2", "aapt2")
    out = subprocess.run([aapt2, "dump", "packagename", apk], capture_output=True, text=True)
    if out.returncode != 0 or not out.stdout.strip():
        raise RuntimeError(f"cannot read package name of {apk}: {out.stderr}")
    return out.stdout.strip()


class Ui:
    def __init__(self):
        self.nodes = []

    def dump(self):
        for _ in range(4):
            sh("rm -f /sdcard/ui.xml")
            sh("uiautomator dump /sdcard/ui.xml", timeout=40)
            xml = sh("cat /sdcard/ui.xml")
            if xml.strip().startswith("<?xml"):
                try:
                    root = ET.fromstring(xml)
                    self.nodes = list(root.iter("node"))
                    return self.nodes
                except ET.ParseError:
                    pass
            time.sleep(1)
        self.nodes = []
        return self.nodes

    @staticmethod
    def center(node):
        m = re.findall(r"\d+", node.get("bounds", ""))
        x1, y1, x2, y2 = map(int, m)
        return (x1 + x2) // 2, (y1 + y2) // 2

    def find(self, text=None, desc=None, rid=None, contains=False):
        for n in self.nodes:
            def match(value, wanted):
                if wanted is None:
                    return True
                value = (value or "").lower()
                wanted = wanted.lower()
                return wanted in value if contains else value == wanted
            if match(n.get("text"), text) and match(n.get("content-desc"), desc) and \
                    (rid is None or (n.get("resource-id") or "").endswith(":id/" + rid)):
                return n
        return None

    def wait(self, timeout=10, **kw):
        end = time.time() + timeout
        while time.time() < end:
            self.dump()
            n = self.find(**kw)
            if n is not None:
                return n
            time.sleep(0.7)
        return None

    def tap(self, timeout=10, **kw):
        n = self.wait(timeout=timeout, **kw)
        if n is None:
            return False
        x, y = self.center(n)
        sh(f"input tap {x} {y}")
        return True

    def texts(self):
        return [t for t in ((n.get("text") or n.get("content-desc") or "") for n in self.nodes) if t][:40]


ui = Ui()


def check(pkg, step):
    """Returns True if the app crashed (and records it)."""
    time.sleep(1.5)
    buf = adb("logcat", "-b", "crash", "-d")
    if "FATAL EXCEPTION" in buf or "AndroidRuntime" in buf:
        trace = buf.strip()
        log(f"!! CRASH after step: {step}\n{trace}\n")
        crashes.append((pkg, step, trace))
        adb("logcat", "-b", "crash", "-c")
        enc = trace[:6000].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
        print(f"::error title=Planner crash ({pkg}) after: {step}::{enc}", flush=True)
        sh(f"am force-stop {pkg}")
        return True
    anr = sh("dumpsys activity processes | grep -i 'notResponding' || true")
    if pkg in anr:
        log(f"!! ANR after step: {step}")
        crashes.append((pkg, step, "ANR\n" + anr))
        print(f"::error title=Planner ANR ({pkg}) after: {step}::{anr.strip()[:2000]}", flush=True)
        sh(f"am force-stop {pkg}")
        return True
    return False


def start(pkg):
    sh(f"am force-stop {pkg}")
    sh(f"am start -W -n {pkg}/com.example.planner.ui.MainActivity")
    time.sleep(2)


def open_settings(pkg):
    start(pkg)
    if check(pkg, "launch dashboard"):
        start(pkg)
    ok = ui.tap(desc="Settings") or ui.tap(text="Settings", timeout=3)
    if not ok:
        # Overflow menu fallback.
        sh("input keyevent KEYCODE_MENU")
        ok = ui.tap(text="Settings", timeout=5)
    if not ok or ui.wait(text="Default sort order", timeout=10) is None:
        log(f"   could not open Settings; screen shows: {ui.texts()}")
        print(f"::warning title=UI smoke::could not open Settings in {pkg}", flush=True)
        return False
    return not check(pkg, "open Settings")


def step(pkg, name, action):
    log(f"-- {name}")
    if not open_settings_if_needed(pkg):
        return
    try:
        action()
    except Exception as e:  # driver problem, not an app crash
        log(f"   driver error: {e!r}")
    if check(pkg, name):
        return
    if ui.wait(text="Default sort order", timeout=4) is None:
        log(f"   (not on Settings afterwards; screen: {ui.texts()})")


def open_settings_if_needed(pkg):
    ui.dump()
    if ui.find(text="Default sort order") is not None:
        return True
    return open_settings(pkg)


def back():
    sh("input keyevent KEYCODE_BACK")
    time.sleep(1)


def exercise(apk):
    pkg = package_of(apk)
    log(f"==== {apk} ({pkg})")
    adb("uninstall", pkg)
    out = adb("install", "-r", "-t", apk, timeout=180)
    log("   install: " + out.strip().splitlines()[-1] if out.strip() else "   install: (no output)")
    adb("logcat", "-b", "crash", "-c")
    adb("logcat", "-c")

    if not open_settings(pkg):
        return

    step(pkg, "theme: Dark", lambda: ui.tap(text="Dark"))
    step(pkg, "theme: Light", lambda: ui.tap(text="Light"))
    step(pkg, "theme: Follow system", lambda: ui.tap(text="Follow system"))

    def rotate():
        sh("settings put system accelerometer_rotation 0")
        sh("settings put system user_rotation 1")
        time.sleep(2)
        sh("settings put system user_rotation 0")
    step(pkg, "rotate Settings", rotate)

    for label in ("Title", "Priority", "Newest first", "Due date"):
        step(pkg, f"sort: {label}", lambda label=label: (ui.tap(rid="sort"), time.sleep(1), ui.tap(text=label)))

    step(pkg, "Add sample data", lambda: ui.tap(text="Add sample data"))

    def clear():
        ui.tap(text="Clear completed")
        time.sleep(1)
        # The dialog's positive button has the same label (shown in caps).
        ui.dump()
        buttons = [n for n in ui.nodes if (n.get("text") or "").lower() == "clear completed" and (n.get("resource-id") or "").endswith("button1")]
        if buttons:
            sh("input tap %d %d" % ui.center(buttons[0]))
        else:
            ui.tap(rid="button1", timeout=3)
    step(pkg, "Clear completed", clear)

    def share():
        ui.tap(text="Share backup…")
        time.sleep(3)
        back()
    step(pkg, "Share backup (open chooser, back)", share)

    def export_cancel():
        ui.tap(text="Export backup to a file…")
        time.sleep(4)
        back()
    step(pkg, "Export backup (open picker, cancel)", export_cancel)

    def export_save():
        ui.tap(text="Export backup to a file…")
        time.sleep(4)
        if not ui.tap(text="save", timeout=8):
            log(f"   no SAVE button in picker; screen: {ui.texts()}")
            back()
        time.sleep(3)
    step(pkg, "Export backup (save)", export_save)

    def import_file():
        ui.tap(text="Import backup from a file…")
        time.sleep(4)
        if ui.tap(text="planner-", contains=True, timeout=8):
            time.sleep(2)
            if not ui.tap(text="merge", timeout=6):
                log(f"   no import dialog; screen: {ui.texts()}")
        else:
            log(f"   backup file not found in picker; screen: {ui.texts()}")
            back()
        time.sleep(2)
    step(pkg, "Import backup (merge)", import_file)

    def import_cancel():
        ui.tap(text="Import backup from a file…")
        time.sleep(4)
        back()
    step(pkg, "Import backup (open picker, cancel)", import_cancel)

    # Activities destroyed as soon as they are left: the picker result arrives in a fresh instance.
    sh("settings put global always_finish_activities 1")
    step(pkg, "[don't keep activities] Export (cancel)", export_cancel)
    step(pkg, "[don't keep activities] Share (back)", share)
    step(pkg, "[don't keep activities] theme: Dark", lambda: ui.tap(text="Dark"))
    step(pkg, "[don't keep activities] theme: Follow system", lambda: ui.tap(text="Follow system"))
    sh("settings put global always_finish_activities 0")

    step(pkg, "theme: Dark, then back to dashboard", lambda: (ui.tap(text="Dark"), time.sleep(2), back()))
    log("-- dashboard after theme change")
    check(pkg, "dashboard after theme change")
    step(pkg, "Up arrow from Settings", lambda: ui.tap(desc="Navigate up", timeout=4))
    step(pkg, "theme: Follow system (reset)", lambda: ui.tap(text="Follow system"))

    # Quick pass over the other screens, for completeness.
    for name, desc in (("Search", "Search"),):
        start(pkg)
        log(f"-- open {name}")
        ui.tap(desc=desc, timeout=6)
        check(pkg, f"open {name}")
        back()
    start(pkg)
    for label in ("Projects", "Today", "All tasks"):
        log(f"-- dashboard: {label}")
        if ui.tap(text=label, contains=True, timeout=4):
            check(pkg, f"dashboard -> {label}")
            back()

    sh(f"am force-stop {pkg}")


def main():
    apks = sys.argv[1:]
    if not apks:
        sys.exit(__doc__)
    sh("settings put global window_animation_scale 0")
    sh("settings put global transition_animation_scale 0")
    sh("settings put global animator_duration_scale 0")
    for apk in apks:
        try:
            exercise(apk)
        except Exception as e:
            log(f"driver failure on {apk}: {e!r}")
            print(f"::warning title=UI smoke driver failure::{apk}: {e!r}", flush=True)
    with open("planner-ui-smoke.log", "w") as f:
        f.write("\n".join(log_lines) + "\n")
    with open("logcat.txt", "w") as f:
        f.write(adb("logcat", "-d", "-v", "threadtime", timeout=120))
    # The log as notices too, so the steps are visible on the run page without downloading artifacts.
    text = "\n".join(l for l in log_lines if not l.startswith("!! CRASH"))
    for i in range(0, min(len(text), 24000), 3500):
        enc = text[i:i + 3500].replace("%", "%25").replace("\r", "").replace("\n", "%0A")
        print(f"::notice title=UI smoke log part {i // 3500 + 1}::{enc}", flush=True)
    if crashes:
        print(f"{len(crashes)} crash(es):")
        for pkg, s, _ in crashes:
            print(f"  {pkg}: {s}")
        sys.exit(1)
    print("no crashes")


if __name__ == "__main__":
    main()
