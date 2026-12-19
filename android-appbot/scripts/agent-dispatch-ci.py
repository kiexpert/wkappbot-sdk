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
_, sibling = call("ai_recv", {"timeoutMs": 0}, sid=b)
check("sibling receives no completion notice", all(m.get("kind") not in ("task_done", "task_failed") for m in sibling.get("messages", [])))
_, r = call("ai_recv", {"timeoutMs": 0}, sid=a)
notices = [m for m in r.get("messages", []) if m.get("kind") in ("task_done", "task_failed")]
check("same-session receives status-only completion notice", len(notices) == 1 and notices[0]["text"] in
      [f"task {tid} (a11y_wait) done", f"task {tid} (a11y_wait) failed"] and notices[0].get("trust") == "data")
_, ack = call("ai_ack", {"messageId": notices[0]["messageId"]}, sid=a)
check("same-session ACK works", ack.get("state") == "delivered")
_, r = call("a11y_wait", {"text": "no-such-text-xyz", "timeoutMs": 20000, "background": True}, sid=a)
cid = r["task_id"]
_, wrong = call("task_cancel", {"task_id": cid}, sid=b)
check("sibling cannot cancel", wrong.get("error") == "not_found")
_, c = call("task_cancel", {"task_id": cid}, sid=a)
_, s = call("task_status", {"task_id": cid}, sid=a)
check("original session can cancel", c.get("status") == "cancelled" and s.get("status") == "cancelled")
print("AGENT RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
