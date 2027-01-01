#!/usr/bin/env python3
"""Starts the optimized release build on the running emulator and visits its main screens without a network.

The device tests use the debug build, so only this check sees what code shrinking removes. The APK is signed with a
throwaway key. Usage: smoke-release.py UNSIGNED_APK
"""
import os
import re
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ElementTree

APP = "jp.n624.takupoke.android"


def run(*command, check=True):
    done = subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=180)
    if check and done.returncode != 0:
        sys.exit(f"{' '.join(command[:4])} failed:\n{done.stdout}{done.stderr}")
    return done.stdout


def adb(*command, check=True):
    return run("adb", *command, check=check)


def install(unsigned):
    tools = os.path.join(os.environ["ANDROID_HOME"], "build-tools", "35.0.0")
    with tempfile.TemporaryDirectory() as folder:
        key, aligned = os.path.join(folder, "smoke.jks"), os.path.join(folder, "smoke.apk")
        run("keytool", "-genkeypair", "-keystore", key, "-storepass", "smoketest", "-keypass", "smoketest", "-alias", "smoke",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=smoke")
        run(os.path.join(tools, "zipalign"), "-f", "4", unsigned, aligned)
        run(os.path.join(tools, "apksigner"), "sign", "--ks", key, "--ks-pass", "pass:smoketest", aligned)
        adb("uninstall", APP, check=False)
        adb("install", aligned)


def alive():
    crashes = adb("logcat", "-d", "-b", "crash")
    if APP in crashes:
        sys.exit("The release build crashed:\n" + crashes[-8000:])
    if not adb("shell", "pidof", APP, check=False).strip():
        sys.exit("The release build is not running")


def nodes():
    # Dumping fails while the screen moves.
    adb("shell", "rm", "-f", "/sdcard/smoke.xml", check=False)
    adb("shell", "uiautomator", "dump", "/sdcard/smoke.xml", check=False)
    text = adb("shell", "cat", "/sdcard/smoke.xml", check=False)
    try:
        return list(ElementTree.fromstring(text).iter("node"))
    except ElementTree.ParseError:
        return []


def find(*texts, seconds=60):
    """The centre of the lowest node that shows one of [texts]; the tab bar is at the bottom."""
    end = time.time() + seconds
    seen = []
    while time.time() < end:
        alive()
        seen = nodes()
        found = []
        for node in seen:
            if node.get("text") in texts or node.get("content-desc") in texts:
                left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
                found.append(((top + bottom) // 2, (left + right) // 2))
        if found:
            y, x = max(found)
            return x, y
        time.sleep(1)
    shown = [node.get("text") for node in seen if node.get("text")]
    sys.exit(f"Not on the screen: {texts}. Shown: {shown}")


def tap(*texts):
    x, y = find(*texts)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(1)
    alive()


def scroll_down():
    width, height = map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1])
    middle = str(width // 2)
    adb("shell", "input", "swipe", middle, str(height * 7 // 10), middle, str(height * 4 // 10), "600")
    time.sleep(1)


def start():
    # After a forced stop, a start can be lost while the old process still ends.
    for _ in range(5):
        adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
        time.sleep(2)
        if APP in adb("logcat", "-d", "-b", "crash"):
            break
        if adb("shell", "pidof", APP, check=False).strip():
            return
    alive()


def main():
    # Nothing may reach the school site or the production services.
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
    time.sleep(3)
    if adb("shell", "ping -c 1 -W 2 8.8.8.8 >/dev/null 2>&1 && echo online", check=False).strip():
        sys.exit("The emulator is still online")
    install(sys.argv[1])
    adb("logcat", "-c", "-b", "crash")
    start()
    tap("Set Up Later", "あとで設定")
    for tab in (("Learning", "学習"), ("Timetable", "時間割"), ("Settings", "設定")):
        tap(*tab)
        print("Opened", tab[0], flush=True)
    # The row is below the first screen on small devices.
    scroll_down()
    tap("Countdown", "カウントダウン")
    print("Opened Countdown", flush=True)
    original_pid = adb("shell", "pidof", APP).strip()
    adb("shell", "am", "force-stop", APP)
    start()
    current_pid = adb("shell", "pidof", APP).strip()
    if not original_pid or not current_pid or original_pid == current_pid:
        sys.exit("Expected a new application process after the forced stop")
    # The saved settings are read again, so the first setup does not return.
    tap("Home", "ホーム")
    time.sleep(5)
    alive()
    if any(node.get("text") in ("Set Up Later", "あとで設定") for node in nodes()):
        sys.exit("The first setup returned after a restart")
    print("Release build: OK")


main()
