#!/usr/bin/env python3
"""H2 proof against the JVM host (env URL = its /mcp endpoint, TOKEN = its main token): the phone's real ClientRegistry (named tokens, live sessions, refusal
counts), McpSessionRecorder + SessionLog (redacted per-session transcripts, owner sidecars) and SessionTools (session_list/read/export) over HTTP.
Prints one PASS/FAIL line per check and 'HOST SESSIONS RESULT n/n'."""
import json, os, sys, urllib.error, urllib.request

if "URL" not in os.environ or "TOKEN" not in os.environ:
    # Script Self-Test runs every changed script with no arguments: this one needs the /mcp endpoint and a bearer token.
    print("SKIP: needs URL (the /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host gate proof / Emulator MCP check)")
    sys.exit(0)
URL, TOK = os.environ["URL"], os.environ["TOKEN"]
BASE = URL.rsplit("/mcp", 1)[0]
done = ok = 0


def req(path, body=None, token=None, sid=None, method="POST"):
    h = {"Content-Type": "application/json"}
    if token: h["Authorization"] = "Bearer " + token
    if sid: h["Mcp-Session-Id"] = sid
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(BASE + path, data, h, method=method)
    try:
        with urllib.request.urlopen(r) as resp:
            raw = resp.read()
            return resp.status, resp.headers.get("Mcp-Session-Id"), (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None, None


def init(token, name):
    s, sid, _ = req("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": name, "version": "1"}}}, token)
    assert s == 200 and sid, (s, sid)
    return sid


def call(token, sid, name, args):
    s, _, j = req("/mcp", {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": name, "arguments": args}}, token, sid)
    return j["result"]


def text(r): return r["content"][0]["text"]


def check(label, good):
    global done, ok
    done += 1; ok += bool(good)
    print(("PASS: " if good else "FAIL: ") + label, flush=True)


def search(token, sid): call(token, sid, "wkappbot_cli", {"args": ["skill", "search", "prove", "host", "sessions"]})


# 1. a second named token through the registry; both tokens show as two named live sessions
s, _, j = req("/admin/token", {"name": "proof-second"}, TOK)
second = j["token"]
sid1 = init(TOK, "host-proof-one"); sid2 = init(second, "host-proof-two")
call(TOK, sid1, "a11y_windows", {}); call(second, sid2, "a11y_windows", {})
h = req("/health", method="GET")[2]
names = sorted(x["name"] for x in h["sessions"])
check("two named tokens show as two named live sessions (tokenCount %s, %s)" % (h["tokenCount"], names), h["tokenCount"] == 2 and names == ["proof-second", "기본"])

# 2. a refused action is counted against its token's live session
r = call(TOK, sid1, "a11y_click", {})
check("a refused action is counted in the live session (lockRefusals)", text(r).startswith("REFUSED[") and
      next(x for x in req("/health", method="GET")[2]["sessions"] if x["name"] == "기본")["lockRefusals"] >= 1)

# 3. transcripts: tool_use rows are written, secrets are redacted
search(TOK, sid1)
call(TOK, sid1, "a11y_click", {"token": "plain-secret-value-123", "note": "Bearer abcdefghijklmnop12345"})
listing = json.loads(text(call(TOK, sid1, "session_list", {})))
files = listing.get("sessions", [])
check("session_list shows this caller's transcript file", listing.get("ok") and any(f["file"] == sid1 + ".jsonl" for f in files))
mine = next(f for f in files if f["file"] == sid1 + ".jsonl")
page = json.loads(text(call(TOK, sid1, "session_read", {"client": mine["client"], "file": mine["file"]})))
body = page.get("text", "")
check("the transcript has the tool_use rows and never the secret values", '"tool_use"' in body and "plain-secret-value-123" not in body and "abcdefghijklmnop12345" not in body and "sha256:" in body)

# 4. owner isolation: another token neither lists nor reads the first token's files
other = json.loads(text(call(second, sid2, "session_list", {})))
check("another token's session_list does not show this caller's transcript", not any(f["file"] == sid1 + ".jsonl" for f in other.get("sessions", [])))
stolen = json.loads(text(call(second, sid2, "session_read", {"client": mine["client"], "file": mine["file"]})))
check("another token reading it gets not_found, as for a missing file", stolen.get("error") == "not_found")

# 5. session_export counts the owned rows
man = json.loads(text(call(TOK, sid1, "session_export", {})))
check("session_export reports the owned files", man.get("ok") and json.dumps(man).count(sid1) >= 1)

# 6. revoke: the second token is dead
req("/admin/revoke", {"token": second}, TOK)
s, _, _ = req("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "ping"}, second)
peers = json.loads(text(call(TOK, sid1, "ai_list", {}))).get("recipients", [])
check("a revoked token gets 401 and its pairing/session recipients are removed", s == 401 and
      not any("proof-second" in p.get("name", "") or "host-proof-two" in p.get("name", "") for p in peers))

print("HOST SESSIONS RESULT %d/%d" % (ok, done))
sys.exit(0 if ok == done else 1)
