#!/usr/bin/env python3
"""R1 proof against the JVM host (env URL = its /mcp endpoint, TOKEN = its main token): the phone's required-skill lock with gateway receipts.
The host's /admin/required and /admin/receipt routes stand in for the phone's DeviceBridge (cache the Worker's list, apply a gate_receipt frame);
the Worker half (GET /skills/required, receipts for gateway-answered skill calls) is proven by the gateway suite 'GATEWAY REQUIRED RESULT'.
Prints one PASS/FAIL line per check and 'HOST RECEIPTS RESULT n/n'. Run LAST: it leaves a required list set on the host, then runs the opt-in pairing
skills-lock proof (skills-lock-pairing-proof.py) in the same log."""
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
    t = text(call(sid, "wkappbot_cli", {"args": ["ai", "recv", "0"]}))
    return t if t.startswith("REFUSED[skills-lock]") else None


CLI_RECV = {"args": ["ai", "recv", "0"]}
def notice(sid):
    t = text(call(sid, "wkappbot_cli", CLI_RECV))
    return t if t.startswith("REFUSED[skills-lock]") else None

# 1. the phone's release behaviour: a list is mandatory, and the last fetch failed
list_required(True, "fetch failed: HTTP 503")
A, B = init("receipts-a"), init("receipts-b")

r = notice(A)
check("(a) no list received: a non-read-only call is refused PLAINLY: required skill list not received (reason), retrying on next call", r and "required skill list not received" in r and "HTTP 503" in r and "retrying on next call" in r)
check("(c) ordinary reads and receive are blocked; only skill bootstrap stays open",
      text(call(A, "a11y_windows", {})).startswith("REFUSED[skills-lock]") and
      text(call(A, "ai_recv", {"timeoutMs": 0})).startswith("REFUSED[skills-lock]") and
      text(call(A, "ai_notification_receive", {})).startswith("REFUSED[skills-lock]") and
      text(call(A, "ai_recipients", {})).startswith("REFUSED[skills-lock]") and
      not text(call(A, "wkappbot_cli", {"args": ["skill", "list"]})).startswith("REFUSED"))
check("a read receipt that arrives while no list is held is kept (applied)", receipt(A, kind="read", skill="on-load", hash=HASH))
check("a full four-chain intent can be searched on the normal CLI",
      not text(call(A, "wkappbot_cli", {"args": ["skill", "search",
          "상태를-확인해줘.=상태를-확인해-줘.=앱봇-상태를-확인해-줘.=appbot-android-update-status"]})).startswith("REFUSED"))
r = notice(A)
check("still closed (no list), and the refusal names the read it already holds: on-load kept", r and "not received" in r and "on-load" in r)

# 2. the list arrives: what was received counts at once
check("the host accepts the required list (the Worker's GET /skills/required body)", required("v-proof-1") == {"applied": True, "version": "v-proof-1"})
# With the read counted the session owes its one subscribe call: other phone tools name it until it is made.
owed = text(call(A, "a11y_tap", {}))
call(A, "ai_recv", {"timeoutMs": 0})
check("(b) fetch recovered: the read received earlier counts and ordinary lookup and action reach the fixture in session A",
      owed.startswith("REFUSED[subscribe-lock]") and 'ai_recv {"timeoutMs":0}' in owed and
      "Wi-Fi" in text(call(A, "a11y_windows", {})) and "a11y_tap ran" in text(call(A, "a11y_tap", {})))
# A client whose session id changed between calls: the subscribe call under the new id settles the old one.
E = init("receipts-rotating")
receipt(E, kind="read", skill="on-load", hash=HASH, list_version="v-proof-1")
receipt(E, kind="search", words=3)
first = text(call(E, "a11y_tap", {}))
call(init("receipts-rotating"), "ai_recv", {"timeoutMs": 0})
check("a subscribe call under another session id is not asked for twice",
      first.startswith("REFUSED[subscribe-lock]") and not text(call(E, "a11y_tap", {})).startswith("REFUSED[subscribe-lock]"))
canonical = json.loads(text(call(A, "ai_recv", {"timeoutMs": 0})))
connector = json.loads(text(call(A, "ai_notification_receive", {})))
invalid = call(A, "ai_notification_receive", {"timeoutMs": -1})
peers = json.loads(text(call(A, "ai_recipients", {})))
check("(d) canonical, connector and CLI subscriptions use the same verified session and validate arguments",
      canonical.get("ok") is True and connector.get("ok") is True and
      canonical.get("leaseSeconds") == connector.get("leaseSeconds") == 45 and
      peers.get("ok") is True and invalid.get("isError") is True and
      json.loads(text(invalid)).get("error") == "invalid_arguments" and notice(A) is None)

# 3. other sessions and stale receipts
r = notice(B)
check("a different session B is still blocked and the refusal names only the missing id and the list version",
      r is not None and "on-load" in r and "v-proof-1" in r and
      text(call(B, "ai_notification_receive", {"timeoutMs": 0})).startswith("REFUSED[skills-lock]") and
      text(call(B, "a11y_windows", {})).startswith("REFUSED[skills-lock]") and
      text(call(B, "a11y_tap", {})).startswith("REFUSED[skills-lock]"))
check("a stale-version receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash=HASH, list_version="v-stale"))
check("a wrong-hash receipt for B is refused", not receipt(B, kind="read", skill="on-load", hash="d" * 64))
required("v-proof-2")
r = notice(A)
check("a new list version makes A read again; the refusal names the new version v-proof-2", r is not None and "v-proof-2" in r)

# 4. opt-in pairing skills-lock proof (its own script, same host): its PASS/FAIL lines appear in this log and are checked like the rest.
import runpy
try:
    runpy.run_path(os.path.join(os.path.dirname(os.path.abspath(__file__)), "skills-lock-pairing-proof.py"), run_name="__main__")
except SystemExit as e:
    if e.code not in (0, None): sys.exit(e.code)

print("HOST RECEIPTS RESULT %d/%d" % (ok, done))
sys.exit(0 if ok == done else 1)
