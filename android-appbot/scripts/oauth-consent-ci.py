#!/usr/bin/env python3
"""Emulator walk of the whole connect road with ONE owner tap: dynamic register, authorize (the phone shows the consent
card), the test taps "Allow" through accessibility by name like the owner, token, initialize, first tool call.
Prints "PAIRING RESULT n/n" and "OWNER TAPS k"; fails when k > 1. Saves the card screenshot to consent-render/."""
import base64, hashlib, json, os, re, subprocess, sys, time, urllib.error, urllib.parse, urllib.request
import xml.etree.ElementTree as ET

if not os.environ.get("APPBOT_PKG"):
    print("SKIP: APPBOT_PKG not provided; emulator-only walk")
    sys.exit(0)

BASE = "http://127.0.0.1:8765"
REDIRECT = "https://claude.ai/api/mcp/auth_callback"  # labelled "Claude": keeps the later single-"ChatGPT"-recipient OAuth probe unambiguous
PKG = os.environ.get("APPBOT_PKG", "kr.kivilab.appbot.debug")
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
        if (n.get("text") or "").casefold() == "allow tools and inbox" and n.get("package") in (PKG, "com.android.systemui"):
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
check("the consent card shows the exact scoped inbox approval button", point is not None)
os.makedirs("consent-render", exist_ok=True)
with open("consent-render/consent-card.png", "wb") as f:
    f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
subprocess.run(["adb", "shell", "input", "tap", str(point[0]), str(point[1])], check=True); taps += 1

redirect = ""
for _ in range(20):
    status, _, body = req("/authorize/status?id=" + pend)
    j = json.loads(body)
    if j.get("state") == "approved" and j.get("redirect"): redirect = j["redirect"]; break
    time.sleep(0.5)
code = urllib.parse.parse_qs(urllib.parse.urlparse(redirect).query).get("code", [""])[0]
check("one explicit tools and inbox tap approves the connection (code issued)", len(code) == 64)
check("the approval cannot be replayed into a second code", json.loads(req("/authorize/status?id=" + pend)[2]).get("redirect") in (None, ""))

status, _, body = req("/token", "POST", {"grant_type": "authorization_code", "client_id": client_id, "code": code,
                                          "redirect_uri": REDIRECT, "code_verifier": verifier, "resource": BASE + "/mcp"})
issued = json.loads(body)
access = issued.get("access_token", "")
refresh_token = issued.get("refresh_token", "")
check("bearer token issued", status == 200 and len(access) == 64)

auth = {"Authorization": "Bearer " + access}
status, headers, _ = req("/mcp", "POST", json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
    "protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "CI Dot", "version": "1"}}}).encode(), auth)
sid = next((v for k, v in headers.items() if k.lower() == "mcp-session-id"), "")
check("initialize issues a session", status == 200 and sid != "")
status, _, body = req("/mcp", "POST", json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "core_status", "arguments": {}}}).encode(), dict(auth, **{"Mcp-Session-Id": sid}))
check("first tool call", status == 200 and "result" in json.loads(body))

def mcp(token, method, params, session=None):
    hdr = {"Authorization": "Bearer " + token}
    if session:
        hdr["Mcp-Session-Id"] = session
    return req("/mcp", "POST", json.dumps(dict(jsonrpc="2.0", id=3, method=method, params=params)).encode(), hdr)

# Actual approved OAuth route, through request parsing and the Android mailbox, not a mocked token store.
# Both OAuth sessions share one approved pairing; sender C is a separate emulator-local named pairing.
def audit_session(label):
    code, hdr, _ = mcp(access, "initialize", {
        "protocolVersion": "2025-11-25", "capabilities": {},
        "clientInfo": {"name": label, "version": "1"},
    })
    sid = next((v for k, v in hdr.items() if k.lower() == "mcp-session-id"), "")
    check("verified OAuth notification session " + label, code == 200 and bool(re.fullmatch(r"[0-9a-f]{32}", sid)))
    return sid

def audit_call(token, session, name, args, expect_error=False):
    status, _, body = mcp(token, "tools/call", {"name": name, "arguments": args}, session)
    check("notification RPC accepted: " + name, status == 200 and "result" in json.loads(body))
    result = json.loads(body)["result"]
    check("expected notification result: " + name, (result.get("isError") is True) == expect_error)
    return result

def audit_data(token, session, name, args, expect_error=False):
    return json.loads(audit_call(token, session, name, args, expect_error)["content"][0]["text"])

def audit_recv(token, session):
    received = audit_data(token, session, "ai_recv", {"timeoutMs": 0})
    check("actual ai_recv returned message list", received.get("ok") is True and isinstance(received.get("messages"), list))
    return received["messages"]

sender = os.environ.pop("APPBOT_OAUTH_TEST_SENDER", "")
check("separate emulator named pairing provided", bool(sender) and sender != access)
label_a, label_b = "oauth-audit-A", "oauth-audit-B"
session_a, session_b = audit_session(label_a), audit_session(label_b)
check("different OAuth sessions", session_a != session_b)
peers = audit_data(sender, None, "ai_list", {})["recipients"]
destinations = [p for p in peers if p["name"].startswith(label_a + " (")]
check("approved exact session visible without opting into a receive lease",
      len(destinations) == 1 and destinations[0].get("canReceive") is False)
dest_a = destinations[0]["recipientId"]

def audit_send(suffix):
    sent = audit_data(sender, None, "ai_send", {
        "recipientId": dest_a, "requestId": "oauth-notification-ci-" + suffix, "text": "synthetic " + suffix,
    })
    check("synthetic isolated message queued", sent.get("ok") is True and sent.get("state") == "queued")
    return sent["messageId"]

def isolated(obj, mid):
    return all(x.get("messageId") != mid for x in obj)

msg = audit_send("poll")
check("same-credential second session cannot fetch exact A note", isolated(audit_recv(access, session_b), msg))
check("distinct approved pairing cannot fetch exact A note", isolated(audit_recv(sender, None), msg))
check("A fetches its exact note via ai_recv",
      [n["text"] for n in audit_recv(access, session_a) if n["messageId"] == msg] == ["synthetic poll"])
check("same-credential second session cannot ACK A note",
      audit_data(access, session_b, "ai_ack", {"messageId": msg}, True).get("error") == "not_found")
check("A ACKs its exact received note",
      audit_data(access, session_a, "ai_ack", {"messageId": msg}).get("state") == "delivered")

pushed = audit_send("inbox")
check("second session has no piggyback note",
      isolated(audit_call(access, session_b, "core_status", {}).get("inbox", []), pushed))
check("A collects exact note via ordinary tool result",
      [n["text"] for n in audit_call(access, session_a, "core_status", {}).get("inbox", [])
       if n["messageId"] == pushed] == ["synthetic inbox"])
check("same canonical A seat can ACK piggyback note",
      audit_data(access, session_a, "ai_ack", {"messageId": pushed}).get("state") == "delivered")
check("ACKed notes do not return via ai_recv",
      all(isolated(audit_recv(access, session_a), mid) for mid in (msg, pushed)))
print("PASS: explicit OAuth inbox uses one verified seat for registration, ai_recv, piggyback and ACK; other seats isolated")

check("inbox-only approval cannot request outbound notification privileges",
      audit_data(access, session_a, "ai_list", {}, True).get("error") == "inbox_receive_only")
for run_background in (False, True):
    denied_agent = audit_data(access, session_a, "wkappbot_cli",
        {"args": ["agent", "--model", "synthetic-worker", "--file", "nonexistent-proof-brief"],
         **({"background": True} if run_background else {})}, True)
    check("inbox-only Agent fails before brief lookup or task launch", denied_agent.get("error") == "inbox_receive_only"
          and "task_id" not in denied_agent)
check("inbox-only approval cannot arm wake",
      audit_data(access, session_a, "ai_recv", {
          "timeoutMs": 0, "wakeApp": "org.example.synthetic", "wakeInput": "fixture_input",
          "wakeSend": "fixture_send", "wakeText": "fixture accept no wake",
      }, True).get("error") == "wake_not_authorized")
status, _, body = req("/token", "POST", {"grant_type": "refresh_token", "client_id": client_id,
                                        "refresh_token": refresh_token, "resource": BASE + "/mcp"})
renewed = json.loads(body).get("access_token", "")
check("authorized grant refreshes without a second approval", status == 200 and len(renewed) == 64 and renewed != access)
access = renewed
refreshed_sid = audit_session("oauth-audit-refresh")
check("refresh preserves the original receive-only authorization", audit_recv(access, refreshed_sid) == [])
check("refresh still cannot arm wake", audit_data(access, refreshed_sid, "ai_recv", {
    "timeoutMs": 0, "wakeApp": "org.example.synthetic", "wakeInput": "fixture_input",
    "wakeSend": "fixture_send", "wakeText": "fixture setup denied",
}, True).get("error") == "wake_not_authorized")
print("PASS: one phone approval grants addressed inbox receive and ACK only; other seats isolated and refresh preserves scope")

print("OWNER TAPS %d" % taps)
check("exactly one owner consent tap and no PIN or copy-paste screen", taps == 1)
print("PAIRING RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
