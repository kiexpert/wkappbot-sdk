"""Same-device MCP check against a disposable Android fixture, loopback only."""
import json
import os
import re
import subprocess
import time
import urllib.request
import sys
import uuid

if not os.getenv("APPBOT_TEST_LOCAL_TOKEN"):
    print("SKIP: local fixture token not provided; emulator-only smoke")
    sys.exit(0)
TOKEN = os.environ["APPBOT_TEST_LOCAL_TOKEN"]
PORT = int(os.getenv("APPBOT_SMOKE_PORT", "8765"))
assert 1 <= PORT <= 65535


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def rpc(method, params=None, session=None):
    headers = {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"}
    if session:
        headers["Mcp-Session-Id"] = session
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}).encode()
    with OPENER.open(urllib.request.Request(f"http://127.0.0.1:{PORT}/mcp", body, headers), timeout=8) as res:
        return json.load(res)["result"], res.headers.get("Mcp-Session-Id")


def start(name):
    _, sid = rpc("initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                              "clientInfo": {"name": name, "version": "1"}})
    assert re.fullmatch(r"[0-9a-f]{32}", sid or "")
    return sid


def call(sid, name, **params):
    res, _ = rpc("tools/call", {"name": name, "arguments": params}, sid)
    return json.loads(res["content"][0]["text"])


a, b, c = [start("local-proof-" + i) for i in "ABC"]
assert len({a, b, c}) == 3
peers = call(a, "ai_list")
own = peers["self"]
target = call(b, "ai_list")["self"]["recipientId"]
row = next(x for x in peers["recipients"] if x["recipientId"] == target)
assert row["route"] == "local" and row["machineIdHint"] == own["machineIdHint"]
assert re.fullmatch(r"[0-9a-f]{8}", row["machineIdHint"])
assert not any(k in json.dumps(peers) for k in (a, b, c))
assert call(None, "ai_receive")["error"] == "local_session_required"
# Without a local session the shared ai_* names reach the pairing tools, not the local mailbox.
assert "self" not in call(None, "ai_list")
payload = dict(route="local", recipientId=target, text="synthetic local proof", requestId=uuid.uuid4().hex)
sent = call(a, "ai_send", **payload)
assert sent["state"] == "queued" and call(a, "ai_send", **payload) == sent
mid = sent["messageId"]
assert call(b, "ai_ack", messageId=mid)["error"] == "not_found"
assert not call(c, "ai_receive")["messages"]
assert call(c, "ai_ack", messageId=mid)["error"] == "not_found"
received = call(b, "ai_receive")["messages"]
assert len(received) == 1 and received[0]["messageId"] == mid and received[0]["trust"] == "data"
assert call(b, "ai_ack", messageId=mid)["state"] == "delivered"
assert call(a, "ai_status", messageId=mid)["state"] == "delivered"
assert call(a, "ai_send", **{**payload, "route": "pr_comment"})["error"] == "unsupported_route"
note = call(a, "ai_send", **{**payload, "recipientId": own["recipientId"], "requestId": uuid.uuid4().hex})
assert any(x["messageId"] == note["messageId"] for x in call(a, "ai_receive")["messages"])
assert call(a, "ai_ack", messageId=note["messageId"])["state"] == "delivered"
print("PASS: same-device machine hint, exact recipient, isolation, retry, self-send, ACK")


main_activity = os.getenv("APPBOT_TEST_BROWSER_ACTIVITY")
if main_activity:
    def adb(*args):
        return subprocess.check_output(["adb", "shell", *args], timeout=12, text=True)

    def eventually(check, message):
        for _ in range(25):
            value = check()
            if value:
                return value
            time.sleep(.3)
        raise AssertionError(message)

    browser_activity = main_activity.replace(".MainActivity", ".BrowserActivity").split("/")[-1]
    adb("am", "start", "-W", "-n", main_activity)
    opened = call(a, "browser_open", url="data:text/html,%3Ctitle%3EAppBot%20control%20fixture%3C%2Ftitle%3E")
    assert opened["ok"] and opened["result"]["finished"]
    assert call(a, "browser_need_human", reason="Synthetic browser-control fixture")["ok"]

    def browser_on_top():
        return any("topResumedActivity" in line and browser_activity in line
                   for line in adb("dumpsys", "activity", "activities").splitlines())

    eventually(browser_on_top, "fixture never entered the human browser")
    assert not call(a, "ai_receive")["messages"]
    adb("input", "keyevent", "4")  # the owner closes the human UI and hands back control
    messages = eventually(lambda: call(a, "ai_receive")["messages"], "opener did not receive handoff")
    assert len(messages) == 1, messages
    event = messages[0]
    assert event["event"] == "browser_control_returned" and event["tabSlot"] == 1
    assert event["from"] == "AppBot" and event["trust"] == "data"
    assert not call(b, "ai_receive")["messages"]
    assert call(b, "ai_ack", messageId=event["messageId"])["error"] == "not_found"
    assert call(a, "ai_ack", messageId=event["messageId"])["state"] == "delivered"
    assert not call(a, "ai_receive")["messages"]
    print("PASS: real browser handoff is notified once to the opening AI only")
