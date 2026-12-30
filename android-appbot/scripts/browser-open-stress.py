"""Measure how often browser_open fails to finish, per shape, on a disposable emulator (loopback, debug build).

Started by android-appbot-mcp-check.sh when BROWSER_STRESS=1, after its setup. Prints fixed words and numbers only.
"""
import json
import os
import re
import subprocess
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

if not os.getenv("APPBOT_TEST_LOCAL_TOKEN"):
    print("SKIP: local fixture token not provided; emulator-only stress")
    sys.exit(0)
TOKEN = os.environ["APPBOT_TEST_LOCAL_TOKEN"]
PKG = os.environ["APPBOT_PKG"]
NS = os.environ["APPBOT_NS"]
COUNT = int(os.getenv("BROWSER_STRESS_COUNT", "40"))
MAIN = PKG + "/" + NS + ".MainActivity"
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def adb(*args, check=True):
    done = subprocess.run(["adb", "shell", *args], timeout=30, text=True, capture_output=True)
    if check and done.returncode:
        raise RuntimeError("adb step failed: " + args[0])
    return done.stdout


def healthy():
    try:
        with OPENER.open("http://127.0.0.1:8765/health", timeout=2):
            return True
    except OSError:
        return False


def tap(resource_id):
    for _ in range(10):
        adb("uiautomator", "dump", "/sdcard/stress-ui.xml", check=False)
        try:
            root = ET.fromstring(adb("cat", "/sdcard/stress-ui.xml"))
        except ET.ParseError:
            root = None
        for node in root.iter("node") if root is not None else ():
            if (node.get("resource-id") or "").endswith(resource_id):
                left, top, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
                adb("input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                return True
        time.sleep(.5)
    return False


def wait_healthy(seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if healthy():
            return True
        time.sleep(.5)
    return False


def cold():
    """A new app process: force-stop drops the accessibility grant and the server, so put both back."""
    adb("am", "force-stop", PKG)
    adb("settings", "put", "secure", "enabled_accessibility_services", PKG + "/" + NS + ".AppBotA11yService")
    adb("settings", "put", "secure", "accessibility_enabled", "1")
    adb("am", "start", "-W", "-n", MAIN)
    if not wait_healthy(8):
        # The check script's own tap: the switch can sit under Home's collapsed section.
        subprocess.run(["bash", "-c", "tap_home_switch home_mcp_switch"], timeout=240)
        if not wait_healthy(30):
            raise RuntimeError("the MCP server did not come back after a restart")


def open_page(number):
    title = "stress %d" % number
    url = "data:text/html,%3Ctitle%3Estress%20" + str(number) + "%3C%2Ftitle%3E"
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                       "params": {"name": "browser_open", "arguments": {"url": url}}}).encode()
    request = urllib.request.Request("http://127.0.0.1:8765/mcp", body,
                                     {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    adb("logcat", "-c", check=False)
    began = time.monotonic()
    with OPENER.open(request, timeout=120) as response:
        answer = json.loads(json.load(response)["result"]["content"][0]["text"])
    elapsed = round((time.monotonic() - began) * 1000)
    result = answer.get("result") if isinstance(answer.get("result"), dict) else {}
    finished = answer.get("ok") is True and result.get("finished") is True
    return finished, elapsed, result.get("title") == title, bool(answer.get("error") or result.get("error"))


def diagnostics():
    rows = adb("logcat", "-d", "-s", "AppBotBrowserProof:D", "*:S", check=False)
    word = r"(?:none|asked|sdk-home|other-data|about|other-web|other)"
    for pattern in (r"open_wait finished=(?:true|false) started=(?:true|false) jump=(?:true|false) ignoredFinishes=\d+ "
                    r"dropped=(?:true|false) current=(?:true|false) errorPresent=(?:true|false)",
                    r"open_doc view=" + word + r" progress=\d+ ready=(?:loading|interactive|complete|unknown) "
                    r"titleLen=-?\d+ startedBy=" + word + r" starts=\d+ attached=(?:true|false) shown=(?:true|false)"):
        for line in re.findall(pattern, rows)[-2:]:
            print("  " + line, flush=True)


def sdk_loading():
    """A new process whose SDK tab has just begun loading its home page."""
    cold()
    if not tap("appbot_sdk_tab"):
        raise RuntimeError("the SDK tab was not on screen")


def after_home():
    """The real suite's shape: the app comes back from the background just before the open."""
    adb("input", "keyevent", "3")
    time.sleep(1)
    adb("am", "start", "-W", "-n", MAIN)


# cold (40/40 finished) and sdk-home-loading (25/25) were measured in the first run, which ran out of time there.
SHAPES = (("warm-after-data-page", lambda: None), ("back-from-launcher", after_home))
failures = 0
number = 0
for shape, prepare in SHAPES:
    red, wrong_title, times = 0, 0, []
    cold()
    for attempt in range(1, COUNT + 1):
        number += 1
        prepare()
        finished, elapsed, title_ok, error = open_page(number)
        times.append(elapsed)
        print("stress shape=%s n=%d finished=%s ms=%d titleOk=%s error=%s" % (shape, attempt, finished, elapsed, title_ok, error), flush=True)
        wrong_title += not title_ok
        if not finished:
            red += 1
            diagnostics()
            if red >= 5:
                break
    times.sort()
    print("STRESS RESULT shape=%s attempts=%d unfinished=%d wrongTitle=%d medianMs=%d maxMs=%d"
          % (shape, len(times), red, wrong_title, times[len(times) // 2], times[-1]), flush=True)
    failures += red + wrong_title
sys.exit(1 if failures else 0)
