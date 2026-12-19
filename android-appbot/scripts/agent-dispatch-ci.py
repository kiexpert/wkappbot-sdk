#!/usr/bin/env python3
"""Emulator case for `exec Agent.cmd`: a sector brief goes to a paired, subscribed AI (no model CLI runs on the phone), a brief without
three skill reads is refused on the device, and background=true returns a task id at once with a task_done/task_failed notice in ai_recv.
Prints "AGENT RESULT n/n"."""
import json, os, sys, time, urllib.request

if not os.environ.get("TOKEN"):
    print("SKIP: TOKEN not provided; emulator-only case")
    sys.exit(0)
URL, TOK, RECIPIENT = os.environ["URL"], os.environ["TOKEN"], os.environ["TOKEN2"]
assert TOK and RECIPIENT and TOK != RECIPIENT
checks = total = 0


def call(name, args, sid=None, token=TOK):
    h = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if sid: h["Mcp-Session-Id"] = sid
    body = {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": name, "arguments": args}}
    with urllib.request.urlopen(urllib.request.Request(URL, json.dumps(body).encode(), h), timeout=30) as r:
        res = json.loads(r.read())["result"]
    try: return res, json.loads(res["content"][0]["text"])
    except Exception: return res, {"text": res["content"][0]["text"]}


def check(name, ok):
    global checks, total
    total += 1; checks += bool(ok)
    print(("PASS: " if ok else "FAIL: ") + name, flush=True)
    if not ok:
        print("AGENT RESULT %d/%d" % (checks, total)); sys.exit(1)


# the sector AI subscribes by name (a caller without a session gets its own recipient per name)
_, r = call("ai_recv", {"timeoutMs": 0, "name": "Codex"}, token=RECIPIENT)
check("the sector AI Codex subscribed", r.get("ok") is True)
brief = "\n".join("wkappbot skill read s%d" % i for i in (1, 2, 3)) + "\nReport the Settings title."
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", brief]})
check("exec Agent.cmd delivers the brief and returns a sector id", r.get("ok") is True and r.get("sectorId"))
_, r2 = call("ai_recv", {"timeoutMs": 0, "name": "Codex"}, token=RECIPIENT)
msgs = r2.get("messages", [])
check("the sector AI receives it as kind=sector_task", len(msgs) == 1 and msgs[0].get("kind") == "sector_task" and r["sectorId"] in msgs[0].get("text", ""))
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", "wkappbot skill read a\nwkappbot skill read b\nDo it."]})
check("a brief without three skill reads is refused on the device (brief_guard)", res.get("isError") and r.get("error") == "brief_guard")
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "nonexistent-ai", "--brief", brief]})
check("a model with no paired AI is refused with a reason", res.get("isError") and r.get("error") == "no_paired_ai_for_model")

def start_session(label):
    h = {"Authorization": "Bearer " + TOK, "Content-Type": "application/json"}
    body = json.dumps({"jsonrpc": "2.0", "id": 6, "method": "initialize", "params": {
        "protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": label, "version": "1"},
    }}).encode()
    with urllib.request.urlopen(urllib.request.Request(URL, body, h), timeout=15) as r:
        sid = r.headers.get("Mcp-Session-Id")
        assert sid and len(sid) == 32
        return sid

# Pending work and notices are tied to the verified original session, including two sessions on the same credential.
a, b = start_session("background-owner"), start_session("background-sibling")
check("two verified sessions are distinct", a != b)
_, empty = call("a11y_wait", {"text": "Settings", "timeoutMs": 3000, "background": True})
check("stateless background request cannot queue a pairing-wide notice", empty.get("error") == "verified_session_required")
t0 = time.time()
_, r = call("a11y_wait", {"text": "Settings", "timeoutMs": 3000, "background": True}, sid=a)
check("verified background returns a task id at once", r.get("status") == "running" and r.get("task_id") and time.time() - t0 < 2.5)
tid = r["task_id"]
_, foreign = call("task_status", {"task_id": tid}, sid=b)
check("sibling session cannot read result", foreign.get("error") == "not_found")
deadline = time.time() + 20; st = ""
while time.time() < deadline:
    _, own = call("task_status", {"task_id": tid}, sid=a)
    st = own.get("status", "")
    if st != "running": break
    time.sleep(0.5)
check("same-session task_status reaches final state", st in ("done", "failed"))
# The verified direct-local route exposes ai_receive with no arguments. OAuth's
# ai_recv is the separate paired mailbox and is deliberately not a fallback.
def local_messages(session):
    res, value = call("ai_receive", {}, sid=session)
    assert not res.get("isError") and value.get("ok") is True and isinstance(value.get("messages"), list), "local mailbox route did not answer"
    return value["messages"]

def completions(rows):
    return [m for m in rows if m.get("kind") in ("task_done", "task_failed")]

# A worker records terminal task status before running its completion consumer.
# Allow that enqueue to finish, but keep strict count, label, and entire body checks.
notes = []
for _ in range(24):
    notes = completions(local_messages(a))
    if notes:
        break
    time.sleep(0.25)
expect_kind = "task_done" if st == "done" else "task_failed"
check("same-session receives exactly one status-only completion notice",
      len(notes) == 1 and notes[0].get("kind") == expect_kind and notes[0].get("from") == "AppBot" and
      notes[0].get("text") == f"task {tid} (a11y_wait) {st}" and notes[0].get("trust") == "data" and
      isinstance(notes[0].get("messageId"), str) and bool(notes[0]["messageId"]))
mid = notes[0]["messageId"]
# Recheck isolation after the notice exists (an early empty poll is not evidence).
check("sibling receives no completion notice", completions(local_messages(b)) == [])
_, sibling_status = call("task_status", {"task_id": tid}, sid=b)
check("sibling still cannot read completed task", sibling_status.get("error") == "not_found")
_, sibling_ack = call("ai_ack", {"messageId": mid}, sid=b)
check("sibling cannot ACK exact notice", sibling_ack.get("error") == "not_found")
_, paired = call("ai_recv", {"timeoutMs": 0})
check("legacy paired mailbox gets no local completion fallback",
      paired.get("ok") is True and completions(paired.get("messages", [])) == [])
check("before ACK the same notice is the only completion", completions(local_messages(a)) == notes)
_, ack = call("ai_ack", {"messageId": mid}, sid=a)
check("same-session ACK works and removes notice", ack.get("state") == "delivered" and completions(local_messages(a)) == [])
_, r = call("a11y_wait", {"text": "no-such-text-xyz", "timeoutMs": 20000, "background": True}, sid=a)
cid = r["task_id"]
_, wrong = call("task_cancel", {"task_id": cid}, sid=b)
check("sibling cannot cancel", wrong.get("error") == "not_found")
_, c = call("task_cancel", {"task_id": cid}, sid=a)
_, s = call("task_status", {"task_id": cid}, sid=a)
check("original session can cancel", c.get("status") == "cancelled" and s.get("status") == "cancelled")
print("AGENT RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
