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
if "APPBOT_TEST_SENDER" not in os.environ or "APPBOT_TEST_RECEIVER" not in os.environ:
    # The changed-script self-test runs every script bare; this one needs the emulator fixture that
    # .github/workflows/scripts/android-appbot-mcp-check.sh starts, and it always sets both variables.
    print("Scope: syntax only here; android-appbot-mcp-check.sh runs this against a disposable emulator fixture.")
    sys.exit(0)
A = os.environ["APPBOT_TEST_SENDER"]
B = os.environ["APPBOT_TEST_RECEIVER"]
assert A != B, "Use distinct named pairings"


def post(token, method, params=None, session=None):
    payload = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}}
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if session:
        headers["Mcp-Session-Id"] = session
    req = urllib.request.Request(f"{BASE}/mcp", json.dumps(payload).encode(), headers)
    with OPENER.open(req, timeout=8) as resp:
        return resp.headers.get("Mcp-Session-Id"), json.load(resp)["result"]


def rpc(token, method, params=None, session=None):
    return post(token, method, params, session)[1]


def open_session(token):
    session, _ = post(token, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                            "clientInfo": {"name": "ai-notification-smoke", "version": "1"}})
    assert session, "initialize returned no Mcp-Session-Id"
    return session


def tool(token, name, session=None, **args):
    r = rpc(token, "tools/call", {"name": name, "arguments": args}, session)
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
tools = {t["name"] for t in rpc(A, "tools/list")["tools"]}
assert {"ai_recipients", "ai_notification_send", "ai_notification_receive",
        "ai_notification_ack", "ai_notification_status"} <= tools
# Receiver and sender fixtures must have fresh, exclusively assigned pairings.
assert not tool(B, "ai_notification_receive")["messages"]
peers = [p for p in tool(A, "ai_recipients")["recipients"] if p["canReceive"]]
assert len(peers) == 1, "Fixture must have exactly one receiver"
assert via_cli(A, "list")["recipients"] == tool(A, "ai_recipients")["recipients"]
args = {"recipientId": peers[0]["recipientId"], "text": "fixture notification",
        "requestId": str(uuid.uuid4())}
sent = tool(A, "ai_notification_send", **args)
assert sent.get("state") == "queued", sent.get("error", "unexpected state")
msg = sent["messageId"]
assert via_cli(A, "send", args["recipientId"], args["text"], args["requestId"]) == sent
assert pending(A, args["text"]) == 0
assert pending(B, args["text"]) == 1
assert not tool(A, "ai_notification_receive")["messages"], "Cross-recipient leak"
assert tool(B, "ai_notification_status", messageId=msg)["error"] == "not_found"
assert tool(B, "ai_notification_ack", messageId=msg)["error"] == "not_found"
assert tool(B, "ai_notification_receive")["messages"][0]["text"] == args["text"]
assert tool(A, "ai_notification_status", messageId=msg)["state"] == "queued"
assert tool(B, "ai_notification_ack", messageId=msg)["state"] == "delivered"
assert tool(A, "ai_notification_status", messageId=msg)["state"] == "delivered"
assert not tool(B, "ai_notification_receive")["messages"]
assert pending(B, args["text"]) == 0
print("PASS: named MCP pairs, idempotent send, recipient isolation, delivery receipt")

# Round trip: each side finds itself in the list and replies to the address a message carries.
mine = [p for p in tool(A, "ai_recipients")["recipients"] if p.get("isSelf")]
assert len(mine) == 1 and mine[0]["recipientId"] != args["recipientId"], "Caller must see exactly its own entry"
assert not [p for p in tool(B, "ai_recipients")["recipients"] if p.get("isSelf") and p["recipientId"] == mine[0]["recipientId"]]
ping = tool(A, "ai_notification_send", recipientId=args["recipientId"], text="fixture ping", requestId=str(uuid.uuid4()))
got = tool(B, "ai_notification_receive")["messages"]
assert [m["messageId"] for m in got] == [ping["messageId"]] and got[0]["fromId"] == mine[0]["recipientId"]
assert tool(B, "ai_notification_ack", messageId=ping["messageId"])["state"] == "delivered"
assert not tool(A, "ai_notification_receive")["messages"]
pong = tool(B, "ai_notification_send", recipientId=got[0]["fromId"], text="fixture pong", requestId=str(uuid.uuid4()))
assert pong.get("state") == "queued", pong.get("error", "unexpected state")
back = tool(A, "ai_notification_receive")["messages"]
assert [(m["text"], m["fromId"]) for m in back] == [("fixture pong", args["recipientId"])]
assert tool(A, "ai_notification_ack", messageId=pong["messageId"])["state"] == "delivered"
assert tool(A, "ai_notification_send", recipientId=args["recipientId"], text="fixture",
            requestId="not.a.valid:id")["error"] == "invalid_request_id"
print("PASS: isSelf, reply by fromId, named request ID error")

# Two AIs sharing receiver B's credential each name a subscriber; one ack no longer hides it from the other.
for sub in ("smoke-one", "smoke-two"):
    assert not tool(B, "ai_notification_receive", subscriber=sub)["messages"]
fan = tool(A, "ai_notification_send", recipientId=args["recipientId"], text="fixture fan-out", requestId=str(uuid.uuid4()))
one = tool(B, "ai_notification_receive", subscriber="smoke-one")["messages"]
assert [m["messageId"] for m in one] == [fan["messageId"]]
assert tool(B, "ai_notification_ack", messageId=fan["messageId"], subscriber="smoke-one")["state"] == "delivered"
two = via_cli(B, "receive", "smoke-two")["messages"]
assert [m["messageId"] for m in two] == [fan["messageId"]], "First subscriber's ack hid the message from the second"
assert via_cli(B, "ack", fan["messageId"], "smoke-two")["state"] == "delivered"
assert not tool(B, "ai_notification_receive", subscriber="smoke-two")["messages"]
assert tool(B, "ai_notification_receive", subscriber="bad name")["error"] == "invalid_subscriber"
print("PASS: subscribers sharing one pairing each receive and acknowledge")

# One MCP session holds a name while it receives; another session is told so instead of splitting its messages.
s1, s2 = open_session(B), open_session(B)
assert tool(B, "ai_notification_receive", s1, subscriber="smoke-held")["ok"]
clash = tool(B, "ai_notification_receive", s2, subscriber="smoke-held")
assert clash["error"] == "subscriber_in_use" and 1 <= clash["retryAfterSeconds"] <= 45, clash
assert tool(B, "ai_notification_receive", s1, subscriber="smoke-held")["ok"]
listed = next(p for p in tool(A, "ai_recipients")["recipients"] if p["recipientId"] == args["recipientId"])
assert {"smoke-one", "smoke-two", "smoke-held"} <= {s["name"] for s in listed["subscribers"]}, listed
# A sender can address one of those subscribers; nobody else on the pairing gets it.
assert tool(A, "ai_notification_send", recipientId=args["recipientId"], text="fixture typo",
            requestId=str(uuid.uuid4()), subscriber="smoke-nobody")["error"] == "unknown_subscriber"
direct = tool(A, "ai_notification_send", recipientId=args["recipientId"], text="fixture direct",
              requestId=str(uuid.uuid4()), subscriber="smoke-two")
assert not tool(B, "ai_notification_receive", subscriber="smoke-one")["messages"]
assert [m["messageId"] for m in tool(B, "ai_notification_receive", subscriber="smoke-two")["messages"]] == [direct["messageId"]]
assert tool(B, "ai_notification_ack", messageId=direct["messageId"], subscriber="smoke-two")["state"] == "delivered"
print("PASS: a subscriber name is held by one session, and a sender can address one subscriber")
