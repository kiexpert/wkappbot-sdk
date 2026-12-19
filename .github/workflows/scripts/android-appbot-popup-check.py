"""End-to-end test of an AppBot WebView's own attached-window chrome on disposable emulator."""
import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.request
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PKG = "kr.kivilab.appbot.debug"
XML = "/data/local/tmp/wkappbot-browser-popup.xml"
HEAD = '<!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">'
pages = {
    "/root": """<title>WK Popup Root</title>
        <p id="state">root-initial</p>
        <button onclick="document.querySelector('#state').textContent='root-state-preserved';
          window.open('/script', 'wk-popup-script')">OPEN-SCRIPT</button>
        <p><a target="_blank" href="/link">OPEN-LINK</a></p>
        <p id="auto"></p><script>setTimeout(() => {
            window.open('/unsolicited'); document.querySelector('#auto').textContent =
                'unsolicited-attempt-finished';
        }, 1500)</script>""",
    "/sibling": "<title>WK Popup Sibling</title><p>SIBLING-BODY</p>",
    "/script": """<title>WK Script Child</title><p>SCRIPT-CHILD-BODY</p>
        <p id="opener"></p><script>document.querySelector('#opener').textContent =
            window.opener?.location.pathname === '/root' ? 'OPENER-ROOT' : 'NO-OPENER';</script>
        <button onclick="window.close()">SCRIPT-CLOSE</button>""",
    "/link": "<title>WK Link Child</title><p>LINK-CHILD-BODY</p>",
}
requested = set()
served = set()
FIXTURE_ROUTES = ("/root", "/sibling", "/script", "/link", "/unsolicited")
FIXTURE_RESOURCES = (
    "appbot_guide_tab", "appbot_sdk_tab", "appbot_sdk_page", "appbot_web_tab_2", "appbot_web_tab_3",
)
FIXTURE_LABELS = (
    "OPEN-SCRIPT", "OPEN-LINK", "root-initial", "root-state-preserved", "unsolicited-attempt-finished",
    "SCRIPT-CHILD-BODY", "LINK-CHILD-BODY", "SIBLING-BODY", "OPENER-ROOT", "NO-OPENER",
    "연결된 창 1개", "연결된 창 2개", "연결된 창 닫기", "확인된 웹 주소 없음",
)


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        requested.add(self.path)
        page = pages.get(self.path)
        if page is None:
            self.send_error(404)
            return
        data = (HEAD + page).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=UTF-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        served.add(self.path)

    def log_message(self, *_):
        pass


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=20).strip()


def cdp_open(url, slot):
    data = json.dumps({
        "jsonrpc": "2.0", "id": 1, "method": "tools/call",
        "params": {"name": "wkappbot_cli", "arguments": {"args": ["cdp", "open", url, "--tab", str(slot)]}},
    }).encode()
    req = urllib.request.Request(os.environ["WK_MCP_URL"], data=data, headers={
        "Authorization": "Bearer " + os.environ["WK_MCP_TOKEN"],
        "Content-Type": "application/json",
    })
    with urllib.request.urlopen(req, timeout=25) as response:
        result = json.load(response)["result"]
    assert not result.get("isError"), "emulator CDP call returned an MCP error"
    value = json.loads(result["content"][0]["text"])
    assert value.get("slot") == slot and value.get("tabId") == f"web-{slot}", value


def hierarchy():
    adb("shell", "rm", "-f", XML)
    adb("shell", "uiautomator", "dump", XML)
    return list(ET.fromstring(adb("exec-out", "cat", XML)).iter("node"))


def find(nodes, text=None, resource=None):
    for node in nodes:
        if text is not None and text not in (node.get("text"), node.get("content-desc")):
            continue
        if resource is not None and node.get("resource-id", "").rsplit("/", 1)[-1] != resource:
            continue
        return node
    return None


def diagnostics(nodes, labels, resource, samples, dump_errors):
    # Do not expose arbitrary UI text, package names, URLs, or error command output in CI logs.
    # Expected labels are represented by index (including the runtime fixture origin).
    return {
        "samples": samples,
        "dumpErrors": dump_errors,
        "expectedLabelPresent": [find(nodes, text=value) is not None for value in labels],
        "expectedResourcePresent": None if resource is None else find(nodes, resource=resource) is not None,
        "knownLabels": {value: find(nodes, text=value) is not None for value in FIXTURE_LABELS},
        "knownRows": {
            value: {
                "present": (row := find(nodes, resource=value)) is not None,
                "selected": row is not None and row.get("selected") == "true",
            }
            for value in FIXTURE_RESOURCES
        },
        "containsWebView": any(node.get("class") == "android.webkit.WebView" for node in nodes),
        "fixtureRequested": {route: route in requested for route in FIXTURE_ROUTES},
        "fixtureServed": {route: route in served for route in FIXTURE_ROUTES},
    }


def app_focus():
    try:
        windows = adb("shell", "dumpsys", "window", "windows")
    except (OSError, subprocess.SubprocessError):
        return "unavailable"
    focused = next((line for line in windows.splitlines() if "mCurrentFocus=" in line), None)
    if not focused or focused.split("mCurrentFocus=", 1)[1].strip() == "null":
        return "none"
    if f"{PKG}/kr.kivilab.appbot.MainActivity" in focused or f"{PKG}/.MainActivity" in focused:
        return "appbot_main"
    return "other"


def observe(*labels, resource=None):
    deadline = time.monotonic() + 30
    nodes = []
    samples = dump_errors = 0
    while time.monotonic() < deadline:
        try:
            nodes = hierarchy()
            samples += 1
            if all(find(nodes, text=t) is not None for t in labels) and (
                resource is None or find(nodes, resource=resource) is not None
            ):
                return nodes
        except (subprocess.SubprocessError, ET.ParseError):
            dump_errors += 1
        time.sleep(0.4)
    state = diagnostics(nodes, labels, resource, samples, dump_errors)
    state["focus"] = app_focus()
    raise AssertionError("popup fixture UI did not reach expected state (booleans in assertion order): "
                         + json.dumps(state, ensure_ascii=False, sort_keys=True))


def tap(text=None, resource=None):
    nodes = observe(*(tuple([text]) if text else ()), resource=resource)
    hit = find(nodes, text=text, resource=resource)
    assert hit is not None, (text, resource)
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", hit.get("bounds", "")))
    assert x2 > x1 and y2 > y1, (text, resource)
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def launch_fixture_ui():
    # The shared suite uses secondary displays before this check. Wake the
    # disposable emulator and launch the real home UI on the primary display.
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    launch = adb("shell", "am", "start", "-W", "--display", "0", "-a",
                 "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                 "-n", PKG + "/kr.kivilab.appbot.MainActivity")
    assert re.search(r"^Status: ok\s*$", launch, re.MULTILINE), "primary-display launch failed"
    # Do not start tapping until the tab row actually exists in the app UI.
    observe(resource="appbot_web_tab_2")


def run():
    if not os.environ.get("WK_MCP_URL") and not os.environ.get("WK_MCP_TOKEN") and shutil.which("adb") is None:
        print("SKIP: no adb on PATH (standalone script self-test; emulator CI requires adb)")
        return
    assert adb("shell", "getprop", "ro.kernel.qemu") == "1", "disposable emulator required"
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        serving = threading.Thread(target=server.serve_forever, daemon=True)
        serving.start()
        try:
            origin = f"http://10.0.2.2:{server.server_port}"
            cdp_open(origin + "/root", 2)
            cdp_open(origin + "/sibling", 3)
            launch_fixture_ui()
            tap(resource="appbot_web_tab_2")
            nodes = observe("OPEN-SCRIPT", "unsolicited-attempt-finished", origin)
            assert find(nodes, text="연결된 창 1개") is None and "/unsolicited" not in requested

            tap("OPEN-SCRIPT")
            observe("SCRIPT-CHILD-BODY", "OPENER-ROOT", "연결된 창 1개", origin)
            tap("연결된 창 1개")
            tap(f"원본 탭 · WK Popup Root · {origin}")
            observe("root-state-preserved", "OPEN-LINK")

            tap("OPEN-LINK")
            observe("LINK-CHILD-BODY", "연결된 창 2개", origin)
            tap(resource="appbot_web_tab_3")
            sibling = observe("SIBLING-BODY", origin)
            assert find(sibling, text="연결된 창 2개") is None and find(sibling, text="LINK-CHILD-BODY") is None
            tap(resource="appbot_web_tab_2")
            observe("LINK-CHILD-BODY", "연결된 창 2개")
            tap("연결된 창 닫기")
            observe("root-state-preserved", "연결된 창 1개")
            tap("연결된 창 1개")
            tap(f"WK Script Child · {origin}")
            tap("SCRIPT-CLOSE")
            nodes = observe("root-state-preserved", "OPEN-LINK", origin)
            assert find(nodes, text="연결된 창 1개") is None and find(nodes, text="연결된 창 닫기") is None
            assert "/unsolicited" not in requested, "automatic popup reached the fixture"
            tap(resource="appbot_guide_tab")
            print("PASS: connected WebView popup windows preserve the opener, reject unsolicited windows, and stay inside their tab")
        finally:
            server.shutdown()
            serving.join(timeout=5)
            adb("shell", "rm", "-f", XML)


if __name__ == "__main__":
    run()
