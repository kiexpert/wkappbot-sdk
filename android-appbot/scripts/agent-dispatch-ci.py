#!/usr/bin/env python3
"""Emulator case for `exec Agent.cmd`: a sector brief goes to a paired, subscribed AI (no model CLI runs on the phone), a brief without
three skill reads is refused on the device, and background=true returns a task id at once with a task_done/task_failed notice in ai_recv.
Prints "AGENT RESULT n/n"."""
import json, os, sys, time, urllib.request

if not os.environ.get("TOKEN"):
    print("SKIP: TOKEN not provided; emulator-only case")
    sys.exit(0)
URL, TOK = os.environ["URL"], os.environ["TOKEN"]
checks = total = 0


def call(name, args, sid=None):
    h = {"Authorization": "Bearer " + TOK, "Content-Type": "application/json"}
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
_, r = call("ai_recv", {"timeoutMs": 0, "name": "Codex"})
check("the sector AI Codex subscribed", r.get("ok") is True)
brief = "wkappbot skill read gpt-reflection\n" + "\n".join("wkappbot skill read s%d" % i for i in (1, 2, 3)) + "\nReport the Settings title."
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", brief]})
check("exec Agent.cmd delivers the brief and returns a sector id", r.get("ok") is True and r.get("sectorId"))
_, r2 = call("ai_recv", {"timeoutMs": 0, "name": "Codex"})
msgs = r2.get("messages", [])
check("the sector AI receives it as kind=sector_task", len(msgs) == 1 and msgs[0].get("kind") == "sector_task" and r["sectorId"] in msgs[0].get("text", ""))
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", "wkappbot skill read a\nwkappbot skill read b\nDo it."]})
check("a brief without three skill reads is refused on the device (brief_guard)", res.get("isError") and r.get("error") == "brief_guard")
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo it."]})
check("a brief without the model's own reflection is refused (REFUSED[reflection-lock])", res.get("isError") and r.get("error") == "brief_guard" and "REFUSED[reflection-lock]" in r.get("message", "") and "gpt-reflection" in r.get("message", ""))
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", "wkappbot skill read a\nwkappbot skill read b\nwkappbot skill read c\nDo it."]})
check("the next codex call stays blocked (reflection-lock debt)", res.get("isError") and "REFUSED[reflection-lock]" in r.get("message", "") and "wkappbot skill read gpt-reflection" in r.get("message", ""))
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "codex", "--brief", brief]})
check("a brief carrying the reflection line clears the debt and is delivered", r.get("ok") is True and r.get("sectorId"))
res, r = call("wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "nonexistent-ai", "--brief", brief]})
check("a model with no paired AI is refused with a reason", res.get("isError") and r.get("error") == "no_paired_ai_for_model")

# background task: returns at once, then task_status / ai_recv notice
t0 = time.time()
_, r = call("a11y_wait", {"text": "Settings", "timeoutMs": 3000, "background": True})
check("background=true returns a task id at once", r.get("status") == "running" and r.get("task_id") and time.time() - t0 < 2.5)
tid = r["task_id"]
deadline = time.time() + 20; st = ""
while time.time() < deadline:
    _, s = call("task_status", {"task_id": tid}); st = s.get("status", "")
    if st != "running": break
    time.sleep(0.5)
check("task_status reaches a final state", st in ("done", "failed"))
_, r = call("ai_recv", {"timeoutMs": 0})
kinds = [m.get("kind") for m in r.get("messages", [])]
check("the completion notice (task_done/task_failed) arrives in ai_recv", any(k in ("task_done", "task_failed") for k in kinds))
_, r = call("a11y_wait", {"text": "no-such-text-xyz", "timeoutMs": 20000, "background": True})
cid = r["task_id"]; time.sleep(1)
_, c = call("task_cancel", {"task_id": cid})
_, s = call("task_status", {"task_id": cid})
check("task_cancel stops a running task", c.get("status") == "cancelled" and s.get("status") == "cancelled")
print("AGENT RESULT %d/%d" % (checks, total))
sys.exit(0 if checks == total else 1)
