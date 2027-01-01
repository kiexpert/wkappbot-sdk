#!/usr/bin/env python3
"""Opt-in pairing skills-lock proof against the JVM host (env URL = its /mcp endpoint, TOKEN = its main token): a required-skill read receipt counts for
another MCP session of the SAME pairing. The host's /admin/required, /admin/receipt and /admin/pairing-ttl routes stand in for the phone's DeviceBridge
and app_settings_set "skills_lock_pairing". Prints one PASS/FAIL line per check and 'PAIRING TTL RESULT n/n'. Run LAST: it leaves a required list and the
pairing TTL set on the host. The JVM host gate proof job runs it through host-receipts-proof.py (no workflow change needed)."""
import json, os, sys, urllib.error, urllib.request

if "URL" not in os.environ or "TOKEN" not in os.environ:
    print("SKIP: needs URL (the /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host gate proof)")
    sys.exit(0)
URL, TOK = os.environ["URL"], os.environ["TOKEN"]
BASE = URL.rsplit("/mcp", 1)[0]
HASH = "c" * 64
done = ok = 0


def req(path, body=None, sid=None, token=None):
    h = {"Content-Type": "application/json", "Authorization": "Bearer " + (token or TOK)}
    if sid:
        h["Mcp-Session-Id"] = sid
    r = urllib.request.Request(BASE + path, json.dumps(body).encode(), h, method="POST")
    try:
        with urllib.request.urlopen(r) as resp:
            raw = resp.read()
            return resp.status, resp.headers.get("Mcp-Session-Id"), (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, None, None


def init(name, token=None):
    s, sid, _ = req("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
        "protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": name, "version": "1"}}}, token=token)
    assert s == 200 and sid, (s, sid)
    return sid


def call(sid, name, args, token=None):
    return req("/mcp", {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {"name": name, "arguments": args}}, sid, token)[2]["result"]


def text(r): return r["content"][0]["text"]


def check(label, good):
    global done, ok
    done += 1; ok += bool(good)
    print(("PASS: " if good else "FAIL: ") + label, flush=True)


def list_required(on, reason=''): return req("/admin/list-required", {"on": on, "reason": reason})[2]
def required(version): return req("/admin/required", {"version": version, "skills": [{"id": "on-load", "hash": HASH}]})[2]
def pairing_ttl(on): return req("/admin/pairing-ttl", {"on": on})[2]
def receipt(sid, version, **kw): return req("/admin/receipt", {"type": "gate_receipt", "session": sid, "list_version": version, **kw})[2]["applied"]
def lock(sid, token=None):
    t = text(call(sid, "a11y_tap", {}, token))
    return t.split("]", 1)[0].split("[", 1)[-1] if t.startswith("REFUSED[") else None


list_required(True, "fetch failed: HTTP 503")
required("v-pair-1")
pairing_ttl(False)

# 1. Opt-in off (the default): the same pairing's fresh session is still refused by skills-lock.
S1 = init("pair-a")
check("a gateway receipt for a session of the pairing is recorded for the list version", receipt(S1, "v-pair-1", kind="read", skill="on-load", hash=HASH))
S2 = init("pair-b")
check("opt-in off: a fresh session of the same pairing still gets REFUSED[skills-lock]", lock(S2) == "skills-lock")

# 2. Opt-in on: a read in one session of the pairing counts for the pairing's fresh sessions; intent-lock stays per session.
check("the pairing TTL switch turns on for 24 hours", pairing_ttl(True).get("pairingTtlMs") == 24 * 60 * 60 * 1000)
S3 = init("pair-c")
check("a gateway read receipt under the opt-in is recorded", receipt(S3, "v-pair-1", kind="read", skill="on-load", hash=HASH))
S4 = init("pair-d")
check("opt-in on: a fresh session of the SAME pairing passes skills-lock and is stopped only by intent-lock", lock(S4) == "intent-lock")
call(S4, "wkappbot_cli", {"args": ["skill", "search", "prove", "pairing", "ttl"]})
# A fresh session that passed the skills lock by the pairing receipt still owes the one subscribe call (#1796 follow-up).
val owedSubscribeCall = lock(S4) == "subscribe-lock"
call(S4, "ai_recv", {"timeoutMs": 0})
check("the same session opens after its own 3-word skill search and the one subscribe call (intent-lock stays per session)",
      owedSubscribeCall && lock(S4) is None)

# 3. Another pairing never shares the receipt.
_, _, second = req("/admin/token", {"name": "pair-other"})
OTHER = second["token"]
B1 = init("pair-other", OTHER)
check("another pairing (different token) is still refused by skills-lock", lock(B1, OTHER) == "skills-lock")

# 4. A list version change invalidates the pairing receipt at once.
required("v-pair-2")
S5 = init("pair-e")
r5 = text(call(S5, "a11y_tap", {}))
check("a new list version makes the pairing read again and names v-pair-2", r5.startswith("REFUSED[skills-lock]") and "v-pair-2" in r5)
check("a receipt for the new version is recorded", receipt(S5, "v-pair-2", kind="read", skill="on-load", hash=HASH))
S6 = init("pair-f")
check("after the new-version receipt the same pairing's fresh session passes skills-lock again", lock(S6) == "intent-lock")

# 5. Turning the opt-in off forgets every pairing receipt.
pairing_ttl(False)
S7 = init("pair-g")
check("turning the opt-in off forgets the pairing receipt at once", lock(S7) == "skills-lock")

print("PAIRING TTL RESULT %d/%d" % (ok, done), flush=True)
sys.exit(0 if ok == done else 1)
