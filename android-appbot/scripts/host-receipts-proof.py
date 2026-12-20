#!/usr/bin/env python3
"""R1 proof against the JVM host (env URL = its /mcp endpoint, TOKEN = its main token): the phone's required-skill lock with gateway receipts.
The host's /admin/required and /admin/receipt routes stand in for the phone's DeviceBridge (cache the Worker's list, apply a gate_receipt frame);
the Worker half (GET /skills/required, receipts for gateway-answered skill calls) is proven by the gateway suite 'GATEWAY REQUIRED RESULT'.
Prints one PASS/FAIL line per check and 'HOST RECEIPTS RESULT n/n'. Run LAST: it leaves a required list set on the host."""
import json, os, sys, urllib.error, urllib.request

if "URL" not in os.environ or "TOKEN" not in os.environ:
    print("SKIP: needs URL (the /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host gate proof)")
    sys.exit(0)
URL, TOK = os.environ["URL"], os.environ["TOKEN"]
BASE = URL.rsplit("/mcp", 1)[0]
HASH = "c" * 64
done = ok = 0


def req(path, body=None, sid=None):
    h = {"Content-Type": "application/json", "Authorization": "Bearer " + TOK}
    if sid: h["Mcp-Session-Id"] = sid
    r = urllib.request.Request(BASE + path, json.dumps(body).encode(), h, method="POST")
    try:
        with urllib.request.urlopen(r) as resp:
            raw = resp.read()
            return resp.status, resp.headers.get("Mcp-Session-Id"), (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None, None


def init(name):
    s, sid, _ = req("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": name, "version": "1"}}})
    assert s == 200 and sid, (s, sid)
    return sid


def call(sid, name, args):
    return req("/mcp", {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": name, "arguments": args}}, sid)[2]["result"]


def text(r): return r["content"][0]["text"]


def check(label, good):
    global done, ok
    done += 1; ok += bool(good)
    print(("PASS: " if good else "FAIL: ") + label, flush=True)


def required(version): return req("/admin/required", {"version": version, "skills": [{"id": "on-load", "hash": HASH}]})[2]
def receipt(sid, **kw): return req("/admin/receipt", {"type": "gate_receipt", "session": sid, "list_version": "v-proof-1", **kw})[2]["applied"]
def refused_by_skills(sid):
    t = text(call(sid, "wkappbot_cli", {"args": ["ai", "recv"]}))
    return t if t.startswith("REFUSED[skills-lock]") else None


check("the host accepts a required list (the Worker's GET /skills/required body)", required("v-proof-1") == {"applied": True, "version": "v-proof-1"})
A, B = init("receipts-a"), init("receipts-b")
for s in (A, B): call(s, "wkappbot_cli", {"args": ["ai", "recv"]})  # the first action of a session is refused once while the on-load briefing is served

r = refused_by_skills(A)
check("session A subscribing is refused by the skills lock naming the missing id and the list version", r and "on-load" in r and "v-proof-1" in r)
check("a receipt for A (current list version and hash) is applied", receipt(A, kind="read", skill="on-load", hash=HASH))
check("a search receipt (3 words) for A is applied", receipt(A, kind="search", words=3))
r = text(call(A, "wkappbot_cli", {"args": ["ai", "recv"]}))
check("the same subscribe now passes in session A (no REFUSED)", not r.startswith("REFUSED["))
r = refused_by_skills(B)
check("a different session B is still blocked by the skills lock", r is not None and "on-load" in r)
check("a stale-version receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash=HASH, list_version="v-stale"))
check("a wrong-hash receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash="d" * 64))
r = refused_by_skills(B)
check("B stays blocked and its refusal names the current list version", r is not None and "v-proof-1" in r)
required("v-proof-2")
r = refused_by_skills(A)
check("a new list version makes A read again; the refusal names the new version v-proof-2", r is not None and "v-proof-2" in r)

print("HOST RECEIPTS RESULT %d/%d" % (ok, done))
sys.exit(0 if ok == done else 1)
