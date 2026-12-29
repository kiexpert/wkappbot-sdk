#!/usr/bin/env python3
"""Emulator walk of the whole connect road with ONE owner tap: dynamic register, authorize (the phone shows the consent
card), the test taps "Allow" by name like the owner and confirms a test screen lock, token, initialize, first tool call.
Also proves that without a screen lock the tap approves nothing.
Prints "PAIRING RESULT n/n" and "OWNER TAPS k"; fails when k > 1. Saves the card screenshot to consent-render/."""
import atexit, base64, hashlib, json, os, re, subprocess, sys, time, urllib.error, urllib.parse, urllib.request
import xml.etree.ElementTree as ET

if not os.environ.get("APPBOT_PKG"):
    print("SKIP: APPBOT_PKG not provided; emulator-only walk")
    sys.exit(0)

BASE = "http://127.0.0.1:8765"
REDIRECT = "https://claude.ai/api/mcp/auth_callback"  # labelled "Claude": keeps the later single-"ChatGPT"-recipient OAuth probe unambiguous
PKG = os.environ.get("APPBOT_PKG", "kr.kivilab.appbot.debug")
PIN = "1234"  # a throwaway emulator lock, cleared on exit
taps = 0
checks = 0
total = 0


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k): return None


opener = urllib.request.build_opener(NoRedirect)


def req(path, method="GET", data=None, headers=None):
    h = {"Accept": "application/json, text/event-stream"}
    h.update(headers or {})
    if isinstance(data, dict):
        data = urllib.parse.urlencode(data).encode(); h["Content-Type"] = "application/x-www-form-urlencoded"
    elif isinstance(data, (bytes, bytearray)):
        h.setdefault("Content-Type", "application/json")
    r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with opener.open(r, timeout=15) as resp: return resp.status, dict(resp.headers), resp.read().decode()
    except urllib.error.HTTPError as e: return e.code, dict(e.headers), e.read().decode()


def check(name, ok):
    global checks, total
    total += 1
    if ok: checks += 1
    print(("PASS: " if ok else "FAIL: ") + name, flush=True)
    if not ok:
        print("PAIRING RESULT %d/%d" % (checks, total)); sys.exit(1)


def find_allow():
    subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/consent-ui.xml"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    xml = subprocess.run(["adb", "shell", "cat", "/sdcard/consent-ui.xml"], capture_output=True).stdout.decode(errors="replace")
    try: tree = ET.fromstring(xml)
    except ET.ParseError: return None
    for n in tree.iter("node"):
        # the card itself, or the Allow action of AppBot's own heads-up / shade notification (never another app's dialog)
        if n.get("text") in ("Allow", "ALLOW") and n.get("package") in (PKG, "com.android.systemui"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
            if m: l, t, r, b = map(int, m.groups()); return (l + r) // 2, (t + b) // 2
    return None


status, _, body = req("/register", "POST", json.dumps({"redirect_uris": [REDIRECT], "client_name": "CI Dot", "token_endpoint_auth_method": "none"}).encode())
client_id = json.loads(body)["client_id"]
check("OAuth dynamic registration", status == 201 and client_id.startswith("appbot_"))

verifier = "w" * 64
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
params = {"response_type": "code", "client_id": client_id, "redirect_uri": REDIRECT, "code_challenge": challenge,
          "code_challenge_method": "S256", "resource": BASE + "/mcp", "scope": "appbot:control offline_access", "state": "ci"}
status, _, html = req("/authorize?" + urllib.parse.urlencode(params))
m = re.search(r'const id="([0-9a-f]{32})"', html)
check("authorize shows a waiting page with no PIN field required", status == 200 and m is not None and "Waiting for approval" in html)
pend = m.group(1)

point = None
for _ in range(30):
    point = find_allow()
    if point: break
    time.sleep(1)
if not point:
    print("NOTE: the card did not take the screen; the Allow action is in the notification shade")
    subprocess.run(["adb", "shell", "cmd", "statusbar", "expand-notifications"], check=False, stdout=subprocess.DEVNULL)
    time.sleep(2)
    for _ in range(15):
        point = find_allow()
        if point: break
        time.sleep(1)
check("the consent card shows an Allow button", point is not None)
os.makedirs("consent-render", exist_ok=True)
with open("consent-render/consent-card.png", "wb") as f:
    f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
def adb(*args):
    subprocess.run(["adb", "shell"] + list(args), check=False, stdout=subprocess.DEVNULL)


# no screen lock on this emulator: the tap must leave the request waiting
adb("input", "tap", str(point[0]), str(point[1]))
time.sleep(3)
check("without a screen lock the tap approves nothing", json.loads(req("/authorize/status?id=" + pend)[2]).get("state") == "pending")

adb("locksettings", "set-pin", PIN)
atexit.register(adb, "locksettings", "clear", "--old", PIN)
point = None
for _ in range(15):
    point = find_allow()
    if point: break
    time.sleep(1)
check("the card is still there after the refusal", point is not None)
adb("input", "tap", str(point[0]), str(point[1])); taps += 1
time.sleep(4)
check("the tap alone still waits for the screen lock", json.loads(req("/authorize/status?id=" + pend)[2]).get("state") == "pending")
adb("input", "text", PIN)
adb("input", "keyevent", "66")

redirect = ""
for _ in range(20):
    status, _, body = req("/authorize/status?id=" + pend)
    j = json.loads(body)
    if j.get("state") == "approved" and j.get("redirect"): redirect = j["redirect"]; break
    time.sleep(0.5)
code = urllib.parse.parse_qs(urllib.parse.urlparse(redirect).query).get("code", [""])[0]
check("one Allow tap and the screen lock approve the connection (code issued)", len(code) == 64)
check("the approval cannot be replayed into a second code", json.loads(req("/authorize/status?id=" + pend)[2]).get("redirect") in (None, ""))

status, _, body = req("/token", "POST", {"grant_type": "authorization_code", "client_id": client_id, "code": code,
                                          "redirect_uri": REDIRECT, "code_verifier": verifier, "resource": BASE + "/mcp"})
access = json.loads(body).get("access_token", "")
check("bearer token issued", status == 200 and len(access) == 64)

auth = {"Authorization": "Bearer " + access}
status, headers, _ = req("/mcp", "POST", json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
    "protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "CI Dot", "version": "1"}}}).encode(), auth)
sid = next((v for k, v in headers.items() if k.lower() == "mcp-session-id"), "")
check("initialize issues a session", status == 200 and sid != "")
status, _, body = req("/mcp", "POST", json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "core_status", "arguments": {}}}).encode(), dict(auth, **{"Mcp-Session-Id": sid}))
check("first tool call", status == 200 and "result" in json.loads(body))

print("OWNER TAPS %d" % taps)
check("exactly one owner consent tap and no PIN or copy-paste screen", taps == 1)
print("PAIRING RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
