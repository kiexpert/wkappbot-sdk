#!/usr/bin/env python3
"""A host that opens a NEW MCP session for every call, against the JVM host (the phone's real dispatch and gate): env URL (the /mcp endpoint) and TOKEN.
The same OAuth grant and host conversation id keeps its on-load read and skill search. Named and local tokens never carry. This does NOT close
everything: another independent session holding the same OAuth grant that presents the same conversation id still passes (asserted below).
Run it on a freshly started host: it switches the required list on."""
import hashlib, json, os, sys, urllib.request
if "URL" not in os.environ or "TOKEN" not in os.environ:
    # Script Self-Test runs every changed script with no arguments: this one needs a running JVM host.
    print("SKIP: needs URL (the JVM host's /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host job)")
    sys.exit(0)
url, main_token = os.environ["URL"], os.environ["TOKEN"]
base = url.rsplit("/", 1)[0]
def send(target, body, token, sid=None):
    h = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    if sid: h["Mcp-Session-Id"] = sid
    with urllib.request.urlopen(urllib.request.Request(target, json.dumps(body).encode(), h)) as r:
        return r.headers.get("Mcp-Session-Id"), json.loads(r.read())
def admin(path, body): return send(base + path, body, main_token)[1]
def fresh(token, client="per-call-host"):
    sid, _ = send(url, {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": client, "version": "1"}}}, token)
    assert sid, "initialize issued no Mcp-Session-Id"
    return sid
def call(conversation, args, token=None, sid="new", name="wkappbot_cli"):
    token = token or oauth
    params = {"name": name, "arguments": args}
    if conversation is not None: params["_meta"] = {"openai/session": conversation}
    body = {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": params}
    return send(url, body, token, fresh(token) if sid == "new" else sid)[1]["result"]["content"][0]["text"]
def status(conversation, **kw): return call(conversation, {"args": ["apk-update", "status"], "__gate_probe": True}, **kw)
failed = []
def expect(label, text, prefix):
    good = text.startswith(prefix)
    print(("PASS" if good else "FAIL") + ": " + label + ("" if good else " -> " + text[:120]))
    if not good: failed.append(label)

admin("/admin/list-required", {"on": True})
admin("/admin/required", {"version": "v1", "skills": [{"id": "on-load", "hash": "a" * 64}]})
def issue(name, grant): return admin("/admin/token", {"name": name, "oauth": grant})["token"]
oauth = issue("hosted", True)
CONV = "conversation-fixture-A"
expect("before any read the call is refused", status(CONV), "REFUSED[skills-lock]")
call(CONV, {"args": ["skill", "search", "check", "update", "status"]})
call(CONV, {"args": ["skill", "read", "on-load"]})
expect("same pairing and conversation, new session: allowed", status(CONV), "gate_probe: allowed")
expect("another conversation: refused", status("conversation-fixture-B"), "REFUSED[skills-lock]")
expect("no conversation id: today's per-session rule", status(None), "REFUSED[skills-lock]")
expect("no session (anonymous to the gate): refused", status(CONV, sid=None), "REFUSED[no-session-lock]")
other = issue("other", True)
expect("another pairing with the same conversation id: refused", status(CONV, token=other), "REFUSED[skills-lock]")
admin("/admin/revoke", {"token": other})
again = issue("other", True)
expect("re-paired (new token), same conversation id: refused", status(CONV, token=again), "REFUSED[skills-lock]")

# The honest remaining limit: an independent session (never read) with the SAME OAuth grant that presents the id passes. The id is a hint.
expect("LIMIT: same OAuth grant plus the same id passes", status(CONV, sid=fresh(oauth, "independent-session")), "gate_probe: allowed")

# A named or local token may be shared by several AIs: an independent session presenting the id stays refused.
for label, token in [("the host's default local token", main_token), ("a named token", issue("named", False))]:
    a = fresh(token)
    call(CONV, {"args": ["skill", "search", "check", "update", "status"]}, token=token, sid=a)
    call(CONV, {"args": ["skill", "read", "on-load"]}, token=token, sid=a)
    expect(label + ": its own session is allowed", status(CONV, token=token, sid=a), "gate_probe: allowed")
    expect(label + ": independent session presenting the id is refused", status(CONV, token=token, sid=fresh(token, "independent-session")), "REFUSED[skills-lock]")
    frame = {"type": "gate_receipt", "session": a, "owner": hashlib.sha256(("appbot-owner|" + token).encode()).hexdigest()[:16],
             "conversation": hashlib.sha256(b"conversation-fixture-named").hexdigest()}
    assert admin("/admin/receipt", dict(frame, kind="read", skill="on-load", hash="a" * 64, list_version="v1"))["applied"]
    assert admin("/admin/receipt", dict(frame, kind="search", words=3))["applied"]
    expect(label + ": its gateway receipt does not carry", status("conversation-fixture-named", token=token), "REFUSED[skills-lock]")

# A read the gateway answered itself arrives as a receipt frame with the digest of the conversation id.
owner = hashlib.sha256(("appbot-owner|" + oauth).encode()).hexdigest()[:16]
conv = "conversation-fixture-C"
tag = hashlib.sha256(conv.encode()).hexdigest()
frame = {"type": "gate_receipt", "session": fresh(oauth), "owner": owner, "conversation": tag}
assert admin("/admin/receipt", dict(frame, kind="read", skill="on-load", hash="a" * 64, list_version="v1"))["applied"]
assert admin("/admin/receipt", dict(frame, kind="search", words=3))["applied"]
expect("gateway receipt carries to the next session of that conversation", status(conv), "gate_probe: allowed")
expect("and to no other pairing", status(conv, token=again), "REFUSED[skills-lock]")
print("RESULT %d failed" % len(failed))
sys.exit(1 if failed else 0)
