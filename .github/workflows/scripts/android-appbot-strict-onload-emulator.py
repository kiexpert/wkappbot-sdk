#!/usr/bin/env python3
"""Create only a disposable Android emulator Documents grant; never target a phone."""
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
import xml.etree.ElementTree as ET

PKG = "kr.kivilab.appbot.onloadproof"
ACT = PKG + "/kr.kivilab.appbot.MainActivity"
DEVICE_FILE = "/sdcard/Documents/appbot/strict-onload-proof.txt"
DEVICE_XML = "/sdcard/strict-onload-window.xml"
PORT = "8876"
argv = subprocess.check_output(["adb", "devices"], timeout=15).decode().splitlines()
devices = [line.split()[0] for line in argv[1:] if line.strip()]
assert len(devices) == 1 and re.fullmatch(r"emulator-\d+", devices[0]), "one disposable emulator required"
serial = devices[0]


def adb(*args, check=True):
    cp = subprocess.run(["adb", "-s", serial, *args], capture_output=True, check=False, timeout=30)
    if check and cp.returncode:
        raise RuntimeError("Android fixture command failed: " + args[0])
    return cp


def poll(action, why, max_wait=40):
    until = time.monotonic() + max_wait
    while time.monotonic() < until:
        if action():
            return
        time.sleep(1)
    raise RuntimeError(why)


def read_screen():
    if adb("shell", "uiautomator", "dump", DEVICE_XML, check=False).returncode:
        return None
    try:
        return ET.fromstring(adb("exec-out", "cat", DEVICE_XML).stdout)
    except (RuntimeError, ET.ParseError):
        return None


def tap(marker, by_text=False):
    screen = read_screen()
    if screen is None:
        return False
    for node in screen.iter("node"):
        item = node.get("text" if by_text else "resource-id", "").split("/")[-1]
        if item.lower() != marker.lower():
            continue
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if bounds:
            x1, y1, x2, y2 = map(int, bounds.groups())
            adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            return True
    return False


def scroll_home_down():
    dimensions = re.findall(rb"(\d+)x(\d+)", adb("shell", "wm", "size").stdout)
    assert dimensions, "emulator screen dimensions unavailable"
    width, height = map(int, dimensions[-1])
    adb("shell", "input", "swipe", str(width // 2), str(height * 4 // 5),
        str(width // 2), str(height * 2 // 5), "420")


def find_home_control(marker):
    # Wizard sits above the settings button; LazyColumn does not expose off-screen tags.
    for attempt in range(8):
        if tap(marker):
            return True
        if attempt < 2 and tap("consent_continue_button"):
            time.sleep(2)
            continue
        scroll_home_down()
        time.sleep(1)
    screen = read_screen()
    tags = {node.get("resource-id", "").split("/")[-1] for node in screen.iter("node")} if screen is not None else set()
    print("Visible app fixture control tags:", sorted(tag for tag in tags if tag.startswith(("home_", "consent_", "appbot_guide"))), flush=True)
    return False


def token():
    prefs = adb("exec-out", "run-as", PKG, "cat", "shared_prefs/appbot.xml", check=False)
    if prefs.returncode:
        return None
    items = ET.fromstring(prefs.stdout)
    raw = next((item.text for item in items if item.get("name") == "named_tokens"), None)
    data = json.loads(raw) if raw else []
    return data[0]["token"] if data else None


def import_driver():
    path = Path(__file__).with_name("android-appbot-strict-onload-proof.py")
    spec = importlib.util.spec_from_file_location("strict_onload_driver", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


assert adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() == b"1", "not an emulator"
assert not adb("shell", "pm", "path", PKG, check=False).stdout.strip(), "proof APK must start fresh"
assert adb("shell", "test", "!", "-e", DEVICE_FILE, check=False).returncode == 0, "fixture file already exists"
installed = forwarded = seeded = False
try:
    adb("install", str(Path(sys.argv[1]).resolve()))
    installed = True
    assert adb("shell", "run-as", PKG, "test", "!", "-e", "files/gate-bypass").returncode == 0
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    # Existing debug-only fixture flag suppresses the automatic Settings launch after
    # consent; it neither accepts consent nor grants an accessibility/SAF permission.
    adb("shell", "am", "start", "-n", ACT, "--ez", "debug_skip_first_setup", "true")
    time.sleep(6)
    tap("consent_continue_button")
    poll(token, "no bearer from fresh proof APK")
    os.environ["WK_STRICT_ONLOAD_TOKEN"] = token()
    os.environ["ANDROID_SERIAL"] = serial
    os.environ["WK_STRICT_ONLOAD_URL"] = "http://127.0.0.1:" + PORT + "/mcp"
    adb("forward", "--no-rebind", "tcp:" + PORT, "tcp:8765")
    forwarded = True

    def ready():
        try:
            with urllib.request.urlopen("http://127.0.0.1:" + PORT + "/health", timeout=2) as response:
                return json.load(response).get("mcpPortListening") is True
        except (OSError, ValueError):
            return False

    if not ready() and not tap("home_mcp_switch"):
        assert find_home_control("home_advanced_toggle"), "MCP settings not visible"
        assert find_home_control("home_mcp_switch"), "MCP switch not visible"
    poll(ready, "proof APK did not open the local MCP port")
    with tempfile.TemporaryDirectory(prefix="strict-onload-") as tmp:
        seed = Path(tmp) / "proof.txt"
        seed.write_bytes(b"onload-original")
        adb("shell", "mkdir", "-p", "/sdcard/Documents/appbot")
        seeded = True
        adb("push", str(seed), DEVICE_FILE)
    driver = import_driver()
    seat = driver.init("strict-onload-disposable-fixture-setup")
    setup_search = driver.tool("wkappbot_cli", {"args": ["skill", "search", "fixture", "grant", "documents"]}, seat)
    assert setup_search["isError"] is False, "fixture setup bootstrap search failed"
    driver.serve(seat, driver.ONE)
    driver.serve(seat, driver.TWO)
    grant = driver.tool("saf_grant", {"label": "documents"}, seat)
    assert grant["isError"] is False and json.loads(grant["content"][0]["text"])["launched"], "SAF picker did not start"
    grant_verified = False
    try:
        attempt = 0
        while attempt < 3:
            poll(lambda: tap("Use this folder", by_text=True), "Documents picker button unavailable")
            try:
                poll(lambda: tap("Allow", by_text=True), "Documents picker confirmation unavailable", max_wait=6)
                break
            except RuntimeError:
                attempt += 1
        if attempt == 3:
            raise RuntimeError("Documents picker never granted the disposable folder")

        def granted():
            ls = driver.tool("saf_list", {"label": "documents"}, seat)
            return not ls["isError"] and json.loads(ls["content"][0]["text"]).get("ok") is True

        poll(granted, "disposable Documents grant not persisted")
        grant_verified = True
        print("PASS: disposable proof package, local bearer and Documents grant prepared")
        # No real or production device bridge: use a loopback-only Worker runtime in this CI job.
        gateway_script = Path(__file__).with_name("android-hosted-onload-loopback.mjs")
        worker = subprocess.Popen(["node", str(gateway_script)])
        try:
            loopback_health = "http://127.0.0.1:8877/health"
            def worker_ready():
                if worker.poll() is not None:
                    raise RuntimeError("loopback Worker fixture exited")
                try:
                    with urllib.request.urlopen(loopback_health, timeout=2) as reply:
                        status = json.load(reply)
                    return status.get("gateway") is True and status.get("deviceOnline") is True
                except (OSError, ValueError):
                    return False
            poll(worker_ready, "loopback Worker not ready")
            os.environ["WK_STRICT_ONLOAD_URL"] = "http://127.0.0.1:8877/mcp"
            os.environ["WK_STRICT_ONLOAD_HOSTED_FIXTURE"] = "1"
            import_driver().run_proof()
            print("PASS: actual Worker and DeviceConnection route to real Android with isolated sessions")
        finally:
            worker.terminate()
            try:
                worker.wait(timeout=5)
            except subprocess.TimeoutExpired:
                worker.kill()
                worker.wait(timeout=5)
    finally:
        test_failed = sys.exc_info()[0] is not None
        try:
            revoked = driver.tool("saf_revoke", {"label": "documents"}, seat)
            row = json.loads(revoked["content"][0]["text"])
            assert revoked["isError"] is False and row["ok"], "test grant cleanup failed"
            if grant_verified:
                assert row["revoked"] is True, "grant no longer persisted before cleanup"
                ungranted = driver.tool("saf_list", {"label": "documents"}, seat)
                assert ungranted["isError"] and json.loads(ungranted["content"][0]["text"])["needsGrant"], "grant retained after revoke"
                print("PASS: disposable test grant revoked and no longer available")
        except Exception:
            if not test_failed:
                raise
            print("Fixture cleanup continued by uninstall after a test failure", flush=True)
finally:
    if forwarded:
        adb("forward", "--remove", "tcp:" + PORT, check=False)
    if seeded:
        adb("shell", "rm", "-f", DEVICE_FILE, check=False)
        adb("shell", "rmdir", "/sdcard/Documents/appbot", check=False)
    adb("shell", "rm", "-f", DEVICE_XML, check=False)
    if installed:
        adb("uninstall", PKG, check=False)
