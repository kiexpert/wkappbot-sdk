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
COUNT = int(os.getenv("BROWSER_STRESS_COUNT", "20"))
GROUP = os.getenv("STRESS_GROUP", "roads")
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
    print("  answer lent=%s stuck=%s" % (result.get("lent") is True, result.get("stuck") is True), flush=True)
    if result.get("lent") is True:
        diagnostics()  # the record of a stall the lending met
    return finished, elapsed, result.get("title") == title, bool(answer.get("error") or result.get("error"))


def diagnostics():
    rows = adb("logcat", "-d", "-s", "AppBotBrowserProof:D", "*:S", check=False)
    for line in re.findall(r"(open_(?:wait|doc|more|lend) [A-Za-z0-9_=\- ]+)", rows)[-3:]:
        print("  " + line, flush=True)


def tool(name, arguments):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": arguments}}).encode()
    request = urllib.request.Request("http://127.0.0.1:8765/mcp", body,
                                     {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with OPENER.open(request, timeout=120) as response:
        return json.load(response)["result"]["content"][0]["text"]


def top():
    return next((line for line in adb("dumpsys", "activity", "activities").splitlines() if "topResumedActivity=" in line), "")


def wait_top(word, present=True):
    for _ in range(60):
        if (word in top()) == present:
            return
        time.sleep(.5)
    raise RuntimeError("the screen never changed: " + word)


def app_front():
    adb("am", "start", "-W", "-n", MAIN)
    wait_top("MainActivity")


def owner_screen_and_back():
    """Road a: BrowserActivity takes the page, BACK detaches it."""
    tool("browser_need_human", {"reason": "measure", "touchToTakeover": True})
    wait_top("BrowserActivity")
    time.sleep(1)
    adb("input", "keyevent", "BACK")
    wait_top("BrowserActivity", present=False)
    time.sleep(1)


def sdk_tab_then_owner_screen():
    """The page is in Home's SDK tab when the browser screen takes it."""
    app_front()
    if not tap("appbot_sdk_tab"):
        raise RuntimeError("no SDK tab")
    time.sleep(1)
    owner_screen_and_back()


def sdk_tab_then_leave():
    """Home's SDK tab shows the page, the guide tab takes it off the screen."""
    app_front()
    if not tap("appbot_sdk_tab"):
        raise RuntimeError("no SDK tab")
    time.sleep(2)
    if not tap("appbot_guide_tab"):
        raise RuntimeError("no guide tab")
    time.sleep(1)


def page_process_killed():
    """The page process dies: the app throws the view away."""
    rows = adb("ps", "-A", "-o", "PID,NAME").splitlines()
    pids = [r.split()[0] for r in rows if "sandboxed_process" in r]
    if not pids:
        print("  no page process found", flush=True)
    for pid in pids:
        adb("su", "0", "kill", "-9", pid, check=False)
    time.sleep(1)


def extra_tab_closed():
    tool("wkappbot_cli", {"args": ["cdp", "open", "data:text/html,<title>two</title>", "--tab", "2"]})
    tool("wkappbot_cli", {"args": ["cdp", "close", "--tab", "2"]})


def covered_screenshot():
    """Road d: a picture while another app is in front lends the page to a private window and takes it back."""
    adb("input", "keyevent", "HOME")
    wait_top("launcher")
    time.sleep(2)
    tool("browser_screenshot", {})


def suite_order():
    """Road e: the real suite's browser calls before the red open, in its order."""
    page = ("data:text/html,<title>wk-browser-selftest</title><textarea id=t></textarea>"
            "<button id=b onclick=document.title='clicked'>go</button>")
    tool("browser_open", {"url": page})
    tool("browser_type", {"selector": "#t", "text": "hello"})
    tool("browser_eval", {"js": "document.getElementById('t').value"})
    tool("browser_click", {"selector": "#b"})
    tool("browser_screenshot", {})
    proof = subprocess.run(["python3", ".github/workflows/scripts/android-appbot-browser-shot-proof.py"],
                           env=dict(os.environ, URL="http://127.0.0.1:8765/mcp", TOKEN=TOKEN), timeout=400)
    if proof.returncode:
        raise RuntimeError("the screenshot proof failed rc=%d, so the suite's order was not walked" % proof.returncode)
    tool("browser_open", {"url": "https://chat.deepseek.com"})
    app_front()


def idle(seconds):
    """A data: page, then the same view left alone, off every screen, for [seconds] before the measured open."""
    def walk():
        tool("browser_open", {"url": "data:text/html,<title>before the wait</title>"})
        time.sleep(seconds)
    return walk


def shown_then_web_then_idle(seconds):
    """The view was on a screen and taken off it, then holds a web page of our own site, then is left alone."""
    wait = seconds

    def walk():
        tool("browser_open", {"url": "data:text/html,<title>first</title>"})
        owner_screen_and_back()
        answer = tool("browser_open", {"url": "https://kiexpert.github.io/wkappbot-sdk/"})
        if '"finished":true' not in answer.replace(" ", "").replace("\\", ""):
            raise RuntimeError("our own web page did not finish loading")
        time.sleep(wait)
    return walk


# (row, what happens before each measured open, how often)
ROADS = {"idle-short": (("idle-30s", idle(30), 5), ("idle-4min", idle(240), 3)),
         "idle-long": (("idle-6min30s", idle(390), 5),),
         "shown-web-idle": (("shown-web-30s", shown_then_web_then_idle(30), 2),
                            ("shown-web-6min30s", shown_then_web_then_idle(390), 3))}
failures = 0
number = 0
for road, prepare, rounds in ROADS[GROUP]:
    red, wrong_title, times, broke = 0, 0, [], 0
    cold()  # every road starts with a new process: a view that was never on a screen
    for attempt in range(1, rounds + 1):
        number += 1
        try:
            prepare()
        except Exception as e:  # a road that cannot be walked is reported, not counted as an open
            broke += 1
            print("road=%s n=%d setup failed: %s" % (road, attempt, e), flush=True)
            if broke >= 3:
                break
            cold()
            continue
        finished, elapsed, title_ok, error = open_page(number)
        times.append(elapsed)
        print("road=%s n=%d finished=%s ms=%d titleOk=%s error=%s" % (road, attempt, finished, elapsed, title_ok, error), flush=True)
        wrong_title += not title_ok
        if not finished:
            red += 1
            diagnostics()
            if red >= 5:
                break
    times.sort()
    print("STRESS RESULT road=%s opens=%d unfinished=%d wrongTitle=%d setupFailed=%d medianMs=%d maxMs=%d"
          % (road, len(times), red, wrong_title, broke, times[len(times) // 2] if times else -1, times[-1] if times else -1), flush=True)
    failures += red + wrong_title
sys.exit(1 if failures else 0)
