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


def list_required(on, reason=''): return req("/admin/list-required", {"on": on, "reason": reason})[2]
def required(version): return req("/admin/required", {"version": version, "skills": [{"id": "on-load", "hash": HASH}]})[2]
def receipt(sid, **kw): return req("/admin/receipt", {"type": "gate_receipt", "session": sid, "list_version": "v-proof-1", **kw})[2]["applied"]
def refused_by_skills(sid):
    t = text(call(sid, "wkappbot_cli", {"args": ["ai", "recv"]}))
    return t if t.startswith("REFUSED[skills-lock]") else None


CLI_RECV = {"args": ["ai", "recv"]}
def notice(sid):
    t = text(call(sid, "wkappbot_cli", CLI_RECV))
    return t if t.startswith("REFUSED[skills-lock]") else None

# 1. the phone's release behaviour: a list is mandatory, and the last fetch failed
list_required(True, "fetch failed: HTTP 503")
A, B = init("receipts-a"), init("receipts-b")
for s in (A, B): call(s, "wkappbot_cli", CLI_RECV)  # the first action of a session is refused once while the on-load briefing is served

r = notice(A)
check("(a) no list received: a non-read-only call is refused PLAINLY: required skill list not received (reason), retrying on next call", r and "required skill list not received" in r and "HTTP 503" in r and "retrying on next call" in r)
check("(c) read-only tools stay open while the lock is closed (a11y_windows, the ai_recv tool)",
      not text(call(A, "a11y_windows", {})).startswith("REFUSED") and not text(call(A, "ai_recv", {"timeoutMs": 0})).startswith("REFUSED"))
check("a read receipt that arrives while no list is held is kept (applied)", receipt(A, kind="read", skill="on-load", hash=HASH))
check("a search receipt (3 words) for A is applied", receipt(A, kind="search", words=3))
r = notice(A)
check("still closed (no list), and the refusal names the read it already holds: on-load kept", r and "not received" in r and "on-load" in r)

# 2. the list arrives: what was received counts at once
check("the host accepts the required list (the Worker's GET /skills/required body)", required("v-proof-1") == {"applied": True, "version": "v-proof-1"})
check("(b) fetch recovered: the read received earlier counts and the same call now passes in session A", notice(A) is None and not text(call(A, "wkappbot_cli", CLI_RECV)).startswith("REFUSED"))
check("(d) subscribing succeeds in session A: the ai_recv tool and wkappbot_cli ai recv both answer", not text(call(A, "ai_recv", {"timeoutMs": 0})).startswith("REFUSED") and notice(A) is None)

# 3. other sessions and stale receipts
r = notice(B)
check("a different session B is still blocked and the refusal names only the missing id and the list version", r is not None and "on-load" in r and "v-proof-1" in r)
check("a stale-version receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash=HASH, list_version="v-stale"))
check("a wrong-hash receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash="d" * 64))
required("v-proof-2")
r = notice(A)
check("a new list version makes A read again; the refusal names the new version v-proof-2", r is not None and "v-proof-2" in r)

print("HOST RECEIPTS RESULT %d/%d" % (ok, done))
sys.exit(0 if ok == done else 1)
