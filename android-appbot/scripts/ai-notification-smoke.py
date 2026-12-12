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
A = os.environ["APPBOT_TEST_SENDER"]
B = os.environ["APPBOT_TEST_RECEIVER"]
assert A != B, "Use distinct named pairings"


def rpc(token, method, params=None):
    payload = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}
    req = urllib.request.Request(f"{BASE}/mcp", json.dumps(payload).encode(), {
        "Authorization": "Bearer " + token, "Content-Type": "application/json",
    })
    with OPENER.open(req, timeout=8) as resp:
        return json.load(resp)["result"]


def tool(token, name, **args):
    r = rpc(token, "tools/call", {"name": name, "arguments": args})
    return json.loads(r["content"][0]["text"])


def via_cli(token, *argv):
    return tool(token, "wkappbot_cli", args=["ai-notification", *argv])


def pending(token, forbidden_text):
    req = urllib.request.Request(f"{BASE}/mcp/events", headers={"Authorization": "Bearer " + token})
    with OPENER.open(req, timeout=8) as resp:
        for raw in resp:
            if raw.startswith(b"data:"):
                assert forbidden_text.encode() not in raw, "Mailbox text appeared in SSE"
                return json.loads(raw[5:])["aiNotificationsPending"]
    raise AssertionError("No mailbox event snapshot")


if sys.argv[1:] == ["pairing-id"]:
    peers = tool(B, "ai_recipients")["recipients"]
    print(next(p["recipientId"] for p in peers if p["name"] == "proof-second"))
    sys.exit(0)
if sys.argv[1:] == ["ui-ready"]:
    assert tool(B, "ai_notification_receive")["ok"]
    sys.exit(0)
if sys.argv[1:] == ["ui-verify"]:
    msgs = tool(B, "ai_notification_receive")["messages"]
    assert len(msgs) == 1
    assert msgs[0]["text"] == "android-ui-fixture"
    assert tool(B, "ai_notification_ack", messageId=msgs[0]["messageId"])["state"] == "delivered"
    print("PASS: Android Settings sent a message to the selected paired receiver")
    sys.exit(0)
if sys.argv[1:]:
    raise SystemExit("Unknown smoke test phase")

for token in (A, B):
    rpc(token, "initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                              "clientInfo": {"name": "disposable notification smoke", "version": "1"}})
tools = {t["name"]: t for t in rpc(A, "tools/list")["tools"]}
assert {"ai_recipients", "ai_notification_send", "ai_notification_receive",
        "ai_notification_ack", "ai_notification_status", "ai_send", "ai_inbox"} <= tools.keys()
for alias, legacy in (("ai_send", "ai_notification_send"), ("ai_inbox", "ai_notification_receive")):
    assert tools[alias]["inputSchema"] == tools[legacy]["inputSchema"]
    assert tools[alias]["annotations"] == tools[legacy]["annotations"]
# Receiver and sender fixtures must have fresh, exclusively assigned pairings.
assert not tool(B, "ai_notification_receive")["messages"]
peers = [p for p in tool(A, "ai_recipients")["recipients"] if p["canReceive"]]
assert len(peers) == 1, "Fixture must have exactly one receiver"
assert via_cli(A, "list")["recipients"] == tool(A, "ai_recipients")["recipients"]
args = {"recipientId": peers[0]["recipientId"], "text": "fixture notification",
        "requestId": str(uuid.uuid4())}
sent = tool(A, "ai_send", **args)
assert sent.get("state") == "queued", sent.get("error", "unexpected state")
msg = sent["messageId"]
assert tool(A, "ai_notification_send", **args) == sent, "Old and short send names must deduplicate together"
assert via_cli(A, "send", args["recipientId"], args["text"], args["requestId"]) == sent
assert pending(A, args["text"]) == 0
assert pending(B, args["text"]) == 1
assert not tool(A, "ai_notification_receive")["messages"], "Cross-recipient leak"
assert tool(B, "ai_notification_status", messageId=msg)["error"] == "not_found"
assert tool(B, "ai_notification_ack", messageId=msg)["error"] == "not_found"
messages = tool(B, "ai_inbox")["messages"]
assert len(messages) == 1 and messages[0]["text"] == args["text"]
assert tool(B, "ai_notification_receive")["messages"] == messages
assert not tool(A, "ai_inbox")["messages"], "Short inbox name must not leak recipient data"
assert tool(A, "ai_notification_status", messageId=msg)["state"] == "queued"
assert tool(B, "ai_notification_ack", messageId=msg)["state"] == "delivered"
assert tool(A, "ai_notification_status", messageId=msg)["state"] == "delivered"
assert not tool(B, "ai_notification_receive")["messages"]
assert pending(B, args["text"]) == 0
print("PASS: named MCP pairs, idempotent send, recipient isolation, delivery receipt")
