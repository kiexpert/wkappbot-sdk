#!/usr/bin/env python3
"""H3 proof against the JVM host (env URL = its /mcp endpoint, TOKEN = its main token): the phone's real McpDispatcher over HTTP -- the AI mailbox tools and
the inbox that rides on tool results, background tasks (task_status / task_cancel / the task_done notice), agent dispatch (brief guard, sector_task) and
code_wait routing. Prints one PASS/FAIL line per check and 'HOST DISPATCH RESULT n/n'."""
import json, os, sys, time, urllib.error, urllib.request

if "URL" not in os.environ or "TOKEN" not in os.environ:
    # Script Self-Test runs every changed script with no arguments: this one needs the /mcp endpoint and a bearer token.
    print("SKIP: needs URL (the /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host gate proof / Emulator MCP check)")
    sys.exit(0)
URL, TOK = os.environ["URL"], os.environ["TOKEN"]
BASE = URL.rsplit("/mcp", 1)[0]
done = ok = 0


def req(path, body=None, token=None, sid=None):
    h = {"Content-Type": "application/json"}
    if token: h["Authorization"] = "Bearer " + token
    if sid: h["Mcp-Session-Id"] = sid
    r = urllib.request.Request(BASE + path, json.dumps(body).encode() if body is not None else None, h, method="POST")
    with urllib.request.urlopen(r) as resp:
        raw = resp.read()
        return resp.headers.get("Mcp-Session-Id"), (json.loads(raw) if raw else None)


def init(token, name):
    sid, _ = req("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": name, "version": "1"}}}, token)
    assert sid
    return sid


def call(token, sid, name, args):
    return req("/mcp", {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": name, "arguments": args}}, token, sid)[1]["result"]


def text(r): return r["content"][0]["text"]
def js(r): return json.loads(text(r))


def check(label, good):
    global done, ok
    done += 1; ok += bool(good)
    print(("PASS: " if good else "FAIL: ") + label, flush=True)


def unlock(token, sid):
    # the on-load lock refuses the first action once (and serves the briefing); a 3-word skill search satisfies the intent lock
    call(token, sid, "wkappbot_cli", {"args": ["skill", "search", "prove", "host", "dispatch"]})
    call(token, sid, "a11y_click", {})
    call(token, sid, "wkappbot_cli", {"args": ["skill", "search", "prove", "host", "dispatch"]})


_, j = req("/admin/token", {"name": "proof-second"}, TOK)
SECOND = j["token"]
A = init(TOK, "dispatch-a"); B = init(SECOND, "proof-second")
unlock(TOK, A); unlock(SECOND, B)
js(call(SECOND, B, "ai_recv", {"timeoutMs": 0}))  # B subscribes: it becomes a receiving recipient

# 1. the mailbox tools see both pairings
peers = js(call(TOK, A, "ai_list", {})).get("recipients", [])
bpeer = next((p for p in peers if "proof-second" in p["name"]), None)
check("ai_list shows the second pairing as a recipient (%d recipients)" % len(peers), bpeer is not None)

# 2. a message to B rides on B's next tool result (the inbox), as data
sent = js(call(TOK, A, "ai_send", {"recipientId": bpeer["recipientId"], "text": "hello from the host proof", "requestId": "req-1"}))
r = call(SECOND, B, "a11y_windows", {})
inbox = json.dumps(r.get("inbox", ""))
check("a queued message reaches the recipient inbox on its next tool result (send %s)" % sent.get("state"), sent.get("ok") and "hello from the host proof" in inbox)

# 3. a background call returns a task id at once, finishes, and its completion notice arrives in ai_recv
bg = js(call(TOK, A, "a11y_wait", {"timeoutMs": 300, "background": True}))
tid = bg.get("task_id")
status = {}
for _ in range(40):
    status = js(call(TOK, A, "task_status", {"task_id": tid}))
    if status.get("status") != "running": break
    time.sleep(0.1)
# the task is marked done first and its notice is posted right after. A session-bound client gets the notice addressed to its own session, and it rides on
# that session's next tool result (the inbox) -- the documented route; ai_recv is the subscribing seat of the pairing, so wait for the inbox, never assume it is there
notices = []
for _ in range(25):
    inbox = call(TOK, A, "a11y_windows", {}).get("inbox", [])
    notices += [m for m in inbox if m.get("kind") == "task_done"]
    if notices: break
    time.sleep(0.2)
check("background=true returns a task id, task_status reaches done, and a task_done notice rides on the session's next tool result",
      bg.get("status") == "running" and status.get("status") == "done" and bool(notices) and "a11y_wait" in notices[0].get("text", ""))

# 4. task_cancel stops a running task
long = js(call(TOK, A, "a11y_wait", {"timeoutMs": 15000, "background": True}))
cancelled = js(call(TOK, A, "task_cancel", {"task_id": long["task_id"]}))
after = js(call(TOK, A, "task_status", {"task_id": long["task_id"]}))
check("task_cancel stops a running task (status cancelled)", cancelled.get("status") == "cancelled" and after.get("status") == "cancelled")

# 5. another credential cannot read A's task
other = js(call(SECOND, B, "task_status", {"task_id": tid}))
check("another credential cannot read this task (not_found)", other.get("error") == "not_found")

# 6/7. agent dispatch: the brief guard refuses a brief without three skill reads; a good brief is delivered as a sector_task
bad = js(call(TOK, A, "wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "proof-second", "--brief", "just do the thing"]}))
check("agent dispatch refuses a brief without three skill reads (brief_guard)", bad.get("error") == "brief_guard")
brief = "skill read one\nskill read two\nskill read three\nplease check the host"
good = js(call(TOK, A, "wkappbot_cli", {"args": ["exec", "Agent.cmd", "--model", "proof-second", "--brief", brief]}))
got = js(call(SECOND, B, "ai_recv", {"timeoutMs": 0})).get("messages", [])
check("a good brief is delivered to the paired AI as kind sector_task (sector %s)" % good.get("sectorId"),
      good.get("ok") and any(m.get("kind") == "sector_task" and m.get("text", "").startswith("[sector_task") for m in got))

# 8. code_wait routes to the host's code service: here Notification access is not available, said plainly
cw = js(call(TOK, A, "code_wait", {"service": "github", "timeoutMs": 100}))
check("code_wait for a paired, session-bound caller reaches the code service (notification_access_required here)", cw.get("error") == "notification_access_required")

# 9. the same task_done notice is also readable through ai_recv for that session (a client that only polls ai_recv after its own calls must not miss it)
seen = js(call(TOK, A, "ai_recv", {"timeoutMs": 200})).get("messages", [])
check("the task_done notice is also readable through ai_recv for the same session", any(m.get("kind") == "task_done" and "a11y_wait" in m.get("text", "") for m in seen))

# 10. an AGENT-CLI needs-login line becomes a needs_login notice for the caller's session; the one-time code and the login address never reach it
call(TOK, A, "wkappbot_cli", {"args": ["agent-cli-fixture", "login"]})
got = js(call(TOK, A, "ai_recv", {"timeoutMs": 200})).get("messages", [])
nl = [m for m in got if m.get("kind") == "needs_login"]
mine2 = next(f for f in js(call(TOK, A, "session_list", {})).get("sessions", []) if f["file"] == A + ".jsonl")
transcript = js(call(TOK, A, "session_read", {"client": mine2["client"], "file": mine2["file"], "maxBytes": 262144})).get("text", "")
check("an AGENT-CLI needs-login line becomes a needs_login notice (ai_recv); the code and address are in no notice and no transcript",
      len(nl) >= 1 and "codex" in nl[0]["text"] and "ABCD-1234" not in json.dumps(got) and "example.test" not in json.dumps(nl)
      and "needs-login" in transcript and "ABCD-1234" not in transcript)

print("HOST DISPATCH RESULT %d/%d" % (ok, done))
sys.exit(0 if ok == done else 1)
