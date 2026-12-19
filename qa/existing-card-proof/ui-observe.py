"""Operation against the disposable emulator's own test-only app and OS permission dialogs."""
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PKG = "test.appbot.existingcard"
ACT = PKG + "/.ProofActivity"
TAG = "ExistingCardProbe"
UI = "/sdcard/existing-card-fixture-ui.xml"


def adb(*args, timeout=25):
    return subprocess.check_output(["adb", *args], timeout=timeout, text=True, stderr=subprocess.STDOUT)


def dump():
    adb("shell", "uiautomator", "dump", "--compressed", UI, timeout=12)
    return ET.fromstring(adb("exec-out", "cat", UI))


def click(predicate, reason):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        try:
            match = next((n for n in dump().iter("node") if predicate(n.attrib)), None)
            if match is not None:
                geometry = list(map(int, re.findall(r"\d+", match.attrib["bounds"])))
                if len(geometry) != 4:
                    raise AssertionError(f"non-tappable {reason}")
                x1, y1, x2, y2 = geometry
                adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))
                return
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(0.25)
    raise AssertionError(f"could not find visible emulator control: {reason}")


def button(label):
    click(lambda a: a.get("package") == PKG and a.get("text") == label, label)


def normal_permission(resource, label):
    click(lambda a: ("permissioncontroller" in a.get("package", "")) and
          (a.get("resource-id", "").endswith(":id/" + resource) or a.get("text") == label),
          "Android permission dialog: " + label)


def logs():
    return adb("logcat", "-d", "-s", TAG + ":I", "*:S")


def wait_phase(phase, after=0, mask=None):
    end = time.monotonic() + 22
    last = ""
    while time.monotonic() < end:
        last = logs()
        lines = [x for x in last.splitlines() if f"{phase} count=1 " in x]
        if len(lines) > after:
            row = lines[-1].split(f"{phase} ", 1)[1]
            fields = dict(x.split("=", 1) for x in row.split())
            if mask is None or fields["mask"] == mask:
                print(phase, row, flush=True)
                return fields
        if "FIXTURE_TERMINAL" in last:
            break
        time.sleep(0.2)
    raise AssertionError(f"missing {phase}; exact fixture logs:\n{last}")


def platform_mask(expected):
    data = adb("shell", "dumpsys", "activity", "services", PKG)
    row = next((l.strip() for l in data.splitlines()
                if "isForeground=true foregroundId=8765" in l), "")
    assert re.search(r"\btypes=(?:0x)?" + expected + r"\b", row, re.I), (
        "platform ServiceRecord mask not observed", row)
    print("SYSTEM SERVICE RECORD:", row.split(" foregroundNoti=", 1)[0], flush=True)


def same_card(baseline, row):
    for field in ("count", "id", "channel", "actions", "key", "card", "bridge"):
        assert baseline[field] == row[field], f"{field} changed"


def shade(phase):
    adb("shell", "cmd", "statusbar", "expand-notifications")
    end = time.monotonic() + 12
    while time.monotonic() < end:
        try:
            a = [str(n.attrib.get(k, "")) for n in dump().iter("node") for k in ("text", "content-desc")]
            if any("AppBot waiting" in x for x in a):
                print("ANDROID SHADE: existing synthetic title visible at " + phase, flush=True)
                adb("shell", "cmd", "statusbar", "collapse")
                return
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(.2)
    adb("shell", "cmd", "statusbar", "collapse")
    raise AssertionError(f"Android shade did not visibly show expected synthetic card at {phase}")


assert adb("shell", "getprop", "ro.build.version.sdk").strip() == "34"
print("Android fixture API34 ABI", adb("shell", "getprop", "ro.product.cpu.abi").strip(), flush=True)
adb("logcat", "-c")
adb("shell", "am", "start", "-W", "-n", ACT)
try:
    button("Request notification permission")
    normal_permission("permission_allow_button", "Allow")
    button("Post one unchanged baseline fixture card")
    base = wait_phase("BASELINE", mask="40000000")
    platform_mask("40000000")
    shade("BASELINE")
    button("Tap to add microphone type (no capture)")
    same_card(base, wait_phase("MIC_PERMISSION_DENIED", mask="40000000"))

    button("Request microphone permission for type proof")
    normal_permission("permission_allow_foreground_only_button", "While using the app")
    button("Schedule hidden negative probe")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    same_card(base, wait_phase("HIDDEN_START_BLOCKED", mask="40000000"))
    platform_mask("40000000")
    adb("shell", "am", "start", "-W", "-n", ACT)
    button("Add type with pending baseline refresh")
    same_card(base, wait_phase("TYPE_ADDED", mask="40000080"))
    same_card(base, wait_phase("REFRESH_VERIFIED", mask="40000080"))
    platform_mask("40000080")
    shade("MIC TYPE ACTIVE")
    bg_before = logs().count("APP_BACKGROUND count=1")
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    same_card(base, wait_phase("APP_BACKGROUND", after=bg_before, mask="40000080"))
    platform_mask("40000080")
    adb("shell", "am", "start", "-W", "-n", ACT)
    button("Stop microphone type only")
    same_card(base, wait_phase("TYPE_REMOVED", mask="40000000"))
    platform_mask("40000000")
    shade("MIC TYPE REMOVED")
    print("PASS: actual Android type transition, exact one-card metrics, background mask and mic-only Stop; no recorder/PCM", flush=True)
finally:
    print(logs(), flush=True)
    adb("shell", "rm", "-f", UI)
    adb("shell", "am", "force-stop", PKG)
