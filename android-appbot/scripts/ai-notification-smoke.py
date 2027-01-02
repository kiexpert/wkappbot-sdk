"""Run against a disposable Android fixture with two distinct named pairings; never use real messages."""
import json
import os
import sys
import urllib.parse
import urllib.request
import uuid

BASE = os.environ.get("APPBOT_SMOKE_BASE", "http://127.0.0.1:8765")
url = urllib.parse.urlsplit(BASE)
if (url.scheme != "http" or url.hostname != "127.0.0.1" or url.port is None or
        url.username is not None or url.password is not None or url.path not in ("", "/") or
        url.query or url.fragment):
    raise SystemExit("Use a loopback port forwarded to a disposable AppBot fixture")
BASE = BASE.rstrip("/")
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
if not (os.getenv("APPBOT_TEST_SENDER") and os.getenv("APPBOT_TEST_RECEIVER")):
    print("SKIP: sender/receiver fixture tokens not provided; emulator-only smoke")
    sys.exit(0)
A = os.environ["APPBOT_TEST_SENDER"]
B = os.environ["APPBOT_TEST_RECEIVER"]
assert A != B, "Use distinct named pairings"


def rpc(token, method, params=None):
    payload = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}
    req = urllib.request.Request(f"{BASE}/mcp", json.dumps(payload).encode(), {
        "Authorization": "Bearer " + token, "Content-Type": "application/json",
    })
    with OPENER.open(req, timeout=25) as resp:
        return json.load(resp)["result"]


def tool(token, tool_name, /, **args):
    # Positional-only, so a tool argument may itself be called `name`.
    r = rpc(token, "tools/call", {"name": tool_name, "arguments": args})
    return json.loads(r["content"][0]["text"])


def via_cli(token, *argv):
    return tool(token, "wkappbot_cli", args=["ai", *argv])


def pending(token, forbidden_text):
    req = urllib.request.Request(f"{BASE}/mcp/events", headers={"Authorization": "Bearer " + token})
    with OPENER.open(req, timeout=8) as resp:
        for raw in resp:
            if raw.startswith(b"data:"):
                assert forbidden_text.encode() not in raw, "Mailbox text appeared in SSE"
                return json.loads(raw[5:])["aiNotificationsPending"]
    raise AssertionError("No mailbox event snapshot")


if sys.argv[1:] == ["pairing-id"]:
    peers = tool(B, "ai_list")["recipients"]
    print(next(p["recipientId"] for p in peers if p["name"] == "proof-second"))
    sys.exit(0)
if sys.argv[1:] == ["ui-ready"]:
    assert tool(B, "ai_recv", timeoutMs=0)["ok"]
    sys.exit(0)
if sys.argv[1:] == ["ui-verify"]:
    msgs = tool(B, "ai_recv")["messages"]
    assert len(msgs) == 1
    assert msgs[0]["text"] == "android-ui-fixture"
    assert tool(B, "ai_ack", messageId=msgs[0]["messageId"])["state"] == "delivered"
    print("PASS: Android Settings sent a message to the selected paired receiver")
    sys.exit(0)
if sys.argv[1:]:
    raise SystemExit("Unknown smoke test phase")

for token in (A, B):
    rpc(token, "initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                              "clientInfo": {"name": "disposable notification smoke", "version": "1"}})
tools = {t["name"] for t in rpc(A, "tools/list")["tools"]}
assert {"ai_list", "ai_send", "ai_recv",
        "ai_ack", "ai_status", "ai_inbox"} <= tools
# Receiver and sender fixtures must have fresh, exclusively assigned pairings.
assert not tool(B, "ai_recv", timeoutMs=0)["messages"]
peers = [p for p in tool(A, "ai_list")["recipients"] if p["canReceive"]]
assert len(peers) == 1, "Fixture must have exactly one receiver"
assert via_cli(A, "list")["recipients"] == tool(A, "ai_list")["recipients"]
# The older connector's list name is accepted but never advertised.
assert "ai_recipients" not in tools
assert tool(A, "ai_recipients") == tool(A, "ai_list")
args = {"recipientId": peers[0]["recipientId"], "text": "fixture notification",
        "requestId": str(uuid.uuid4())}
sent = tool(A, "ai_send", **args)
assert sent.get("state") == "queued", sent.get("error", "unexpected state")
msg = sent["messageId"]
assert via_cli(A, "send", args["recipientId"], args["text"], args["requestId"]) == sent
assert pending(A, args["text"]) == 0
assert pending(B, args["text"]) == 1
assert not tool(A, "ai_recv", timeoutMs=0)["messages"], "Cross-recipient leak"
assert tool(B, "ai_status", messageId=msg)["error"] == "not_found"
assert tool(B, "ai_ack", messageId=msg)["error"] == "not_found"
assert tool(B, "ai_recv")["messages"][0]["text"] == args["text"]
assert tool(A, "ai_status", messageId=msg)["state"] == "queued"
assert tool(B, "ai_ack", messageId=msg)["state"] == "delivered"
assert tool(A, "ai_status", messageId=msg)["state"] == "delivered"
assert not tool(B, "ai_recv", timeoutMs=0)["messages"]
assert pending(B, args["text"]) == 0
print("PASS: named MCP pairs, idempotent send, recipient isolation, delivery receipt")

# A caller without a session header that passes `name` gets its own seat on the same credential.
assert not tool(B, "ai_recv", timeoutMs=0, name="smoke-named")["messages"]
named = [p for p in tool(A, "ai_list")["recipients"] if " · smoke-named (" in p["name"]]
assert len(named) == 1 and named[0]["canReceive"], named
args = {"recipientId": named[0]["recipientId"], "text": "fixture named notification",
        "requestId": str(uuid.uuid4())}
msg = tool(A, "ai_send", **args)["messageId"]
assert not tool(B, "ai_recv", timeoutMs=0)["messages"], "Named seat leaked to the plain seat"
# Read-only inbox: the named caller reads the pending message through ai_inbox (and its CLI verb) without acknowledging it.
assert tool(B, "ai_inbox", name="smoke-named")["messages"][0]["text"] == args["text"]
assert via_cli(B, "inbox", "0", "smoke-named")["messages"][0]["text"] == args["text"]
assert tool(B, "ai_inbox", timeoutMs=15001)["error"] == "invalid_arguments"
assert tool(B, "ai_inbox", name="smoke-named", wakeApp="com.anthropic.aibo")["error"] == "invalid_arguments"
assert tool(B, "ai_ack", messageId=msg)["error"] == "not_found"
assert via_cli(B, "recv", "0", "smoke-named")["messages"][0]["text"] == args["text"]
assert via_cli(B, "ack", msg, "smoke-named")["state"] == "delivered"
assert tool(B, "ai_recv", timeoutMs=0, name="x" * 41)["error"] == "invalid_arguments"
print("PASS: a named caller without a session gets its own recipient")

# A recipient that only reads inside its own app registers a wake target with ai_recv; it stays listed with wake=true.
# The phrase is the recipient's own text; a bad or partial target is refused, and AppBot's own app is never a target.
WAKE = dict(wakeApp="com.anthropic.aibo", wakeInput="wake_input_fixture", wakeSend="wake_send_fixture", wakeText="wake-fixture-phrase")
assert tool(B, "ai_recv", timeoutMs=0, name="smoke-wake", wakeApp=WAKE["wakeApp"])["error"] == "invalid_wake_target"
assert tool(B, "ai_recv", timeoutMs=0, name="smoke-wake", **{**WAKE, "wakeText": "two\nlines"})["error"] == "invalid_wake_target"
assert tool(B, "ai_recv", timeoutMs=0, name="smoke-wake", **WAKE)["ok"]
woken = [p for p in tool(A, "ai_list")["recipients"] if " · smoke-wake (" in p["name"]]
assert len(woken) == 1 and woken[0].get("wake") is True, woken
assert tool(A, "ai_send", recipientId=woken[0]["recipientId"], text="body never typed", requestId=str(uuid.uuid4()))["state"] == "queued"
assert via_cli(B, "recv", "0", "smoke-wake2", "--wake-app", WAKE["wakeApp"], "--wake-input", WAKE["wakeInput"],
               "--wake-send", WAKE["wakeSend"], "--wake-text", WAKE["wakeText"])["ok"]
assert any(" · smoke-wake2 (" in p["name"] and p.get("wake") for p in tool(A, "ai_list")["recipients"])
print("PASS: a recipient registers a wake target with ai_recv (MCP args and CLI flags), stays listed, bad targets are refused")
