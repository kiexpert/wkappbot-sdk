"""CI runner for disposable emulator only. Sends no audio and records no samples."""
import re
import subprocess
import time
import xml.etree.ElementTree as ET

def command(*argv, timeout=20):
    return subprocess.check_output(argv, timeout=timeout, text=True)

keys = [line.split() for line in command("adb","devices").splitlines()[1:] if line.strip()]
assert len(keys) == 1 and keys[0][1] == "device" and re.fullmatch(r"emulator-\d+", keys[0][0]), "one disposable emulator required"
SERIAL = keys[0][0]
def adb(*args,timeout=20):
    return command("adb","-s",SERIAL,*args,timeout=timeout)

assert adb("shell","getprop","ro.kernel.qemu").strip() == "1", "not a disposable emulator"
PREFIX = "test.appbot.micfixture.endpoint"
ACTIVITY = "test.appbot.micfixture.MainActivity"
TMP_UI = "/data/local/tmp/appbot-mic-fixture-only-ui.xml"
START, STOP = "Start synthetic arbitration probe", "Stop probe and close"

def launch(side):
    result = adb("shell","am","start","-W","-n",f"{PREFIX}{side}/{ACTIVITY}")
    assert "Status: ok" in result, "fixture activity did not start"

def ui():
    try:
        adb("shell","rm","-f",TMP_UI)
        adb("shell","uiautomator","dump",TMP_UI,timeout=12)
        data = adb("exec-out","cat",TMP_UI)
        return list(ET.fromstring(data).iter("node"))
    finally:
        adb("shell","rm","-f",TMP_UI)

def tap(node):
    coords = tuple(int(x) for x in re.findall(r"\d+",node.get("bounds","")))
    assert len(coords) == 4 and coords[2] > coords[0] and coords[3] > coords[1]
    adb("shell","input","tap",str((coords[0]+coords[2])//2),str((coords[1]+coords[3])//2))

def wait_for(predicate,reason,max_seconds=24):
    end = time.monotonic() + max_seconds
    while time.monotonic() < end:
        try:
            result = predicate(ui())
            if result is not None and result is not False: return result
        except subprocess.CalledProcessError:
            pass
        time.sleep(0.25)
    raise AssertionError(reason)

def by_text(text):
    return lambda nodes: next((n for n in nodes if n.get("text")==text),None)
def by_owner_state(side, test):
    def find(nodes):
        for node in nodes:
            text=node.get("text","")
            if node.get("package")==f"{PREFIX}{side}" and text.startswith("recorderStarts="):
                if "START_ERROR" in text:
                    raise AssertionError(f"{side}: normal emulator MIC probe start failed")
                if test(text): return text
        return None
    return find

def activate(side,n):
    launch(side)
    tap(wait_for(by_text(START),f"{side}: start not visible"))
    def permission_or_start(nodes):
        button=next((x for x in nodes if x.get("resource-id","").endswith(":id/permission_allow_foreground_only_button")),None)
        if button is not None: return ("permission",button)
        state=by_owner_state(side, lambda t:t.startswith(f"recorderStarts={n} ") and t.endswith("OS_ACTIVE"))(nodes)
        return ("capture",state) if state else None
    result=wait_for(permission_or_start,f"{side}: permission or active probe did not appear")
    if result[0]=="permission":
        tap(result[1])
        tap(wait_for(by_text(START),f"{side}: fixture not visible after explicit permission"))
    wait_for(by_owner_state(side,lambda t:t.startswith(f"recorderStarts={n} ") and t.endswith("OS_ACTIVE")),
             f"{side}: OS ACTIVE callback absent; host audio remains disabled")

try:
    activate("A",1)
    print("PASS: A own AudioRecordingConfiguration OS_ACTIVE, recorderStarts=1",flush=True)
    expected=["REQUEST_STARTED","OS_ACTIVE"]
    for i in range(1,4):
        activate("B",i)
        # Wait for a second stable snapshot of the visible B before releasing it.
        wait_for(by_owner_state("B",lambda t:t.startswith(f"recorderStarts={i} ") and t.endswith("OS_ACTIVE")),
                 f"B: cycle {i} did not remain active")
        print(f"PASS: B own OS_ACTIVE at cycle {i}",flush=True)
        tap(wait_for(by_text(STOP),"B stop not visible"))
        expected += ["OS_SILENCED","OS_ACTIVE"]
        a = wait_for(by_owner_state("A",lambda t:
            t.startswith("recorderStarts=1 ") and t.split("states=",1)[1].split(",")==expected),
            f"A: cycle {i} did not observe exact OS_SILENCED -> OS_ACTIVE with same recorder")
        print(f"PASS: cycle {i}, A {a}",flush=True)
    tap(wait_for(by_text(STOP),"A stop not visible"))
    launch("A")  # Observe stop; do not click Start again.
    wait_for(by_owner_state("A",lambda t:t.startswith("recorderStarts=1 ") and t.endswith("REQUEST_STOPPED")),
             "A did not cleanly release microphone service")
    print("PASS: three two-UID Android arbitration cycles and clean stop; no PCM read",flush=True)
finally:
    for side in ("B","A"):
        adb("shell","am","force-stop",PREFIX+side)
        adb("uninstall",PREFIX+side)
