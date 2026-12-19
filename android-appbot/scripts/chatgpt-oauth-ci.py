#!/usr/bin/env python3
"""Full owner-approved OAuth -> MCP flow, exercised against a real Android emulator.
Run only with APPBOT_PAIRING_CODE set by the device UI. Never print credentials.
"""
import base64
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

if not os.getenv("APPBOT_PAIRING_CODE"):
    print("SKIP: pairing code not provided; emulator-only probe")
    sys.exit(0)

BASE = "http://127.0.0.1:8765"
REDIRECT = "https://chatgpt.com/connector_platform_oauth_redirect"
PAIRING = os.environ["APPBOT_PAIRING_CODE"]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


opener = urllib.request.build_opener(NoRedirect)
checks = 0


def req(path, method="GET", data=None, token=None, session=None):
    headers = {"Accept": "application/json, text/event-stream"}
    if data is not None:
        if isinstance(data, dict):
            data = urllib.parse.urlencode(data).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        elif isinstance(data, str):
            data = data.encode()
        else:
            headers["Content-Type"] = "application/json"
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    if session is not None:
        headers["Mcp-Session-Id"] = session
    request = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with opener.open(request, timeout=10) as response:
            return response.status, dict(response.headers), response.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode()


def check(name, condition):
    global checks
    assert condition, "FAIL: " + name
    checks += 1
    print("PASS:", name, flush=True)


code, _, body = req("/.well-known/oauth-protected-resource")
meta = json.loads(body)
check("protected resource metadata", code == 200 and meta["resource"] == BASE + "/mcp"
      and BASE in meta["authorization_servers"])

code, _, body = req("/.well-known/oauth-authorization-server")
auth = json.loads(body)
check("authorization metadata", code == 200 and auth["issuer"] == BASE
      and "S256" in auth["code_challenge_methods_supported"]
      and auth["token_endpoint_auth_methods_supported"] == ["none"])

bad = json.dumps({"redirect_uris": ["https://evil.example/steal"]}).encode()
check("DCR rejects malicious redirect", req("/register", "POST", bad)[0] == 400)

registration = json.dumps({
    "redirect_uris": [REDIRECT],
    "token_endpoint_auth_method": "none",
    "grant_types": ["authorization_code", "refresh_token"],
}).encode()
status, _, body = req("/register", "POST", registration)
client_id = json.loads(body)["client_id"]
check("DCR registers ChatGPT redirect", status == 201 and client_id.startswith("appbot_"))

verifier = "v" * 64
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
auth_params = {
    "response_type": "code", "client_id": client_id,
    "redirect_uri": REDIRECT, "code_challenge": challenge,
    "code_challenge_method": "S256", "resource": BASE + "/mcp",
    "scope": "appbot:control offline_access", "state": "test-state",
}

def authorize(method, extras=None):
    params = dict(auth_params)
    params.update(extras or {})
    if method == "GET":
        return req("/authorize?" + urllib.parse.urlencode(params))
    return req("/authorize", "POST", params)


check("reject missing PKCE", authorize("GET", {"code_challenge": ""})[0] == 400)
check("reject wrong resource", authorize("GET", {"resource": "https://evil.example"})[0] == 400)
check("reject unknown client", authorize("GET", {"client_id": "unknown"})[0] == 400)
check("reject excessive scope", authorize("GET", {"scope": "admin"})[0] == 400)
status, _, html = authorize("GET")
check("owner approval form", status == 200 and "one-time" in html.lower())
check("wrong owner code rejected", authorize("POST", {"owner_code": "incorrect"})[0] == 403)
status, headers, _ = authorize("POST", {"owner_code": PAIRING})
location = headers.get("Location", "")
parsed = urllib.parse.urlparse(location)
response_params = urllib.parse.parse_qs(parsed.query)
grant_code = response_params.get("code", [""])[0]
check("physical owner approval redirect", status == 302 and location.startswith(REDIRECT)
      and response_params.get("state") == ["test-state"]
      and response_params.get("iss") == [BASE] and len(grant_code) == 64)
check("owner code cannot be reused", authorize("POST", {"owner_code": PAIRING})[0] == 403)

token_params = {"grant_type": "authorization_code", "client_id": client_id,
                "code": grant_code, "redirect_uri": REDIRECT,
                "code_verifier": verifier, "resource": BASE + "/mcp"}
status, _, body = req("/token", "POST", token_params)
tokens = json.loads(body)
access = tokens["access_token"]
refresh = tokens["refresh_token"]
check("PKCE code exchange", status == 200 and len(access) == 64 and len(refresh) == 64)
check("authorization code replay denied", req("/token", "POST", token_params)[0] == 400)

def mcp(token=None, method="tools/list", params=None, session=None):
    payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method,
                          "params": params or {}}).encode()
    return req("/mcp", "POST", payload, token, session)


def oauth_pairing_id(token):
    status, _, body = mcp(token, "tools/call", {"name": "ai_list", "arguments": {}})
    if status != 200:
        return None
    result = json.loads(json.loads(body)["result"]["content"][0]["text"])
    ids = [p["recipientId"] for p in result.get("recipients", []) if p["name"] == "ChatGPT"]
    return ids[0] if len(ids) == 1 else None

status, headers, _ = mcp()
check("unauthenticated challenge", status == 401 and "resource_metadata=" in next((v for k, v in headers.items() if k.lower() == "www-authenticate"), ""))
check("invalid OAuth access rejected", mcp("0" * 64)[0] == 401)
status, _, body = mcp(access)
expected_names = json.loads(Path(__file__).with_name("mcp-tools-contract.json").read_text(encoding="utf-8"))
expected_tools = set(expected_names)
check("expected MCP contract has unique names", len(expected_names) == len(expected_tools))
advertised = json.loads(body)["result"]["tools"] if status == 200 else []
by_name = {tool["name"]: tool for tool in advertised}
check("authenticated tools/list", status == 200 and len(advertised) == len(expected_tools) and set(by_name) == expected_tools and
      all(by_name.get(n, {}).get("annotations", {}).get("readOnlyHint") is True
          for n in ("a11y_windows", "a11y_window_tree", "ime_status")) and
      set(by_name["a11y_window_tree"]["inputSchema"]["required"]) == {"packageName", "displayId", "windowId"})
status, _, body = mcp(access, "initialize", {
    "protocolVersion": "2025-11-25",
    "clientInfo": {"name": "chatgpt-ci", "version": "1"},
    "capabilities": {},
})
check("modern MCP initialize negotiation", status == 200 and
      json.loads(body)["result"]["protocolVersion"] == "2025-11-25")
status, _, body = mcp(access, "ping")
check("MCP ping", status == 200 and json.loads(body)["result"] == {})
check("GET /mcp correctly reports unsupported SSE", req("/mcp")[0] == 405)
pairing_id = oauth_pairing_id(access)
check("explicit OAuth enrollment has its own AI pairing address", pairing_id is not None)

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

status, _, body = mcp(access, "tools/call", {
    "name": "a11y_find", "arguments": {"query": "__appbot_oauth_probe_not_found__"}
})
check("authenticated read-only tools/call", status == 200 and
      "result" in json.loads(body))

status, _, health = req("/health")
check("health does not leak secrets", status == 200 and
      all(value not in health for value in (PAIRING, access, refresh, grant_code)))

refresh_args = {"grant_type": "refresh_token", "client_id": client_id,
                "refresh_token": refresh, "resource": BASE + "/mcp"}
check("access token lives 365 days (expires_in)", tokens["expires_in"] == 31536000)

# Time travel on the emulator (userdebug image: adb root works). The device clock is the one the app's token checks read.
def adb(*args, **kw):
    return subprocess.run(["adb", *args], check=True, stdout=subprocess.PIPE, text=True, **kw).stdout.strip()

def device_epoch():
    return int(adb("shell", "date", "+%s"))

def set_device_epoch(epoch):
    stamp = time.strftime("%m%d%H%M%Y.%S", time.gmtime(epoch))
    adb("shell", "date", "-u", stamp)

adb("root"); adb("wait-for-device")
adb("forward", "tcp:8765", "tcp:8765")
adb("shell", "settings", "put", "global", "auto_time", "0")
t_issue = device_epoch()
wall_issue = time.time()

# 1. Two hours later: past the OLD one-hour access TTL. The same access token must still work.
set_device_epoch(t_issue + 2 * 3600)
check("after 2 h (old TTL was 1 h) the access token still lists tools", mcp(access)[0] == 200)

# 2. Refresh does not consume the refresh token: a retry (lost response) gets another valid access token.
status, _, body = req("/token", "POST", refresh_args)
reply = json.loads(body)
new_access = reply["access_token"]
check("refresh returns the same refresh token and a new access token",
      status == 200 and reply["refresh_token"] == refresh and new_access != access)
status, _, body = req("/token", "POST", refresh_args)
retry_access = json.loads(body)["access_token"]
check("retrying the same refresh (lost response) still works", status == 200 and retry_access not in (access, new_access))
check("earlier access tokens stay valid until their own expiry",
      mcp(access)[0] == 200 and mcp(new_access)[0] == 200 and mcp(retry_access)[0] == 200)

# 3. 366 days later: past the access token TTL and far past the old 30-day refresh TTL.
set_device_epoch(t_issue + 366 * 86400)
check("after 366 days the first access token has expired", mcp(access)[0] == 401)
status, _, body = req("/token", "POST", refresh_args)
late_access = json.loads(body)["access_token"]
check("after 366 days the refresh token still works", status == 200)
check("tools/list with the freshly refreshed token", mcp(late_access)[0] == 200)
check("OAuth refresh preserves the AI pairing address", oauth_pairing_id(late_access) == pairing_id)

new_access = late_access

# Restore the device clock to real time, then hand root back.
set_device_epoch(t_issue + int(time.time() - wall_issue))
# Handing root back is teardown, not an assertion: retry, and warn (keeping every check above) if the emulator still refuses.
for attempt in range(1, 4):
    try:
        adb("unroot"); adb("wait-for-device"); break
    except subprocess.CalledProcessError as e:
        print(f"WARN: adb unroot failed (attempt {attempt}/3, exit {e.returncode})")
        subprocess.run(["adb", "wait-for-device"], check=False); time.sleep(2)
else:
    print("WARN: adb unroot still failing after 3 attempts; continuing (all assertions above already passed)")
    subprocess.run(["adb", "wait-for-device"], check=False)
adb("forward", "tcp:8765", "tcp:8765")

# The owner revokes OAuth on the actual app Settings screen, not through an HTTP test hook.
def tap_ui(tag):
    subprocess.run(["adb", "shell", "uiautomator", "dump", "/sdcard/appbot-oauth-ui.xml"],
                   check=True, stdout=subprocess.DEVNULL)
    xml = subprocess.check_output(["adb", "shell", "cat", "/sdcard/appbot-oauth-ui.xml"]).decode()
    tree = ET.fromstring(xml)
    for element in tree.iter("node"):
        if element.get("resource-id") == tag:
            left, top, right, bottom = map(int, re.findall(r"\d+", element.get("bounds", "")))
            subprocess.run(["adb", "shell", "input", "tap",
                            str((left + right) // 2), str((top + bottom) // 2)], check=True)
            return True
    return False

check("owner revoke button present", tap_ui("chatgpt_revoke_oauth"))
check("owner revoke stops authenticated MCP", mcp(new_access)[0] == 401)
print("ALL PASS:", checks, "OAuth + MCP end-to-end checks")
