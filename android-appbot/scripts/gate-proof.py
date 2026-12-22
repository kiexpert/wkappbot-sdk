#!/usr/bin/env python3
"""On-load lock + intent lock proof and the item 13 replay, over plain HTTP: env URL (the /mcp endpoint) and TOKEN (bearer).
The same file runs against the phone's MCP server on the emulator and against the JVM host (android-appbot/jvmhost) that runs the shared gate code;
calls carry __gate_probe, so no tool runs and no device state changes."""
import json, os, sys, urllib.request
if "URL" not in os.environ or "TOKEN" not in os.environ:
    # Script Self-Test runs every changed script with no arguments: this one needs the /mcp endpoint and a bearer token.
    print("SKIP: needs URL (the /mcp endpoint) and TOKEN; the full run is in android-appbot-build (JVM host gate proof / Emulator MCP check)")
    sys.exit(0)
url, tok = os.environ["URL"], os.environ["TOKEN"]
def post(body, sid=None):
    h = {"Authorization": "Bearer " + tok, "Content-Type": "application/json"}
    if sid: h["Mcp-Session-Id"] = sid
    with urllib.request.urlopen(urllib.request.Request(url, json.dumps(body).encode(), h)) as r:
        return r.headers.get("Mcp-Session-Id"), json.loads(r.read())
def call(sid, name, args): return post({"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":name,"arguments":args}}, sid)[1]["result"]
def text(r): return r["content"][0]["text"]
PROBE = {"__gate_probe": True}  # debug builds: the gate decides, the tool is NOT run (the proof must not change device state)
sid, _ = post({"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"gate-proof","version":"1"}}})
assert sid, "initialize issued no Mcp-Session-Id"
r = call(None, "a11y_click", PROBE); assert r["isError"] and text(r).startswith("REFUSED[no-session-lock]"), r
r = call(sid, "a11y_click", PROBE); assert r["isError"] and text(r).startswith("REFUSED[on-load-lock]") and "on-load briefing" in text(r), r
r = call(sid, "a11y_click", PROBE); assert r["isError"] and text(r).startswith("REFUSED[intent-lock]"), r
r = call(sid, "wkappbot_cli", {"args": ["skill", "search", "two", "words"]}); assert not text(r).startswith("REFUSED"), r
r = call(sid, "a11y_click", PROBE); assert text(r).startswith("REFUSED[intent-lock]"), "2 words must not unlock: " + text(r)
call(sid, "wkappbot_cli", {"args": ["skill", "search", "tap", "the", "button"]})
r = call(sid, "a11y_click", PROBE); assert not text(r).startswith("REFUSED"), "3-word search must unlock: " + text(r)
print("PASS: on-load lock and intent lock refuse on the device and open after a 3-word skill search")
# Item 13 replay: six calls of the recorded device sessions, each on a fresh MCP session. Reads pass; actions are refused first and allowed after a 3-word skill search.
ok = 0
for tool, is_action in [("a11y_windows", False), ("app_launch", True), ("core_status", False), ("ai_list", False), ("speak", True), ("intent", True)]:
    s2, _ = post({"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"gate-replay","version":"1"}}})
    first = text(call(s2, tool, PROBE))
    refused = first.startswith("REFUSED[") and ("on-load" in first or "intent" in first) and "skill search" in first
    if is_action:
        call(s2, "wkappbot_cli", {"args": ["skill", "search", "any", "three", "words"]})
        after = not text(call(s2, tool, PROBE)).startswith("REFUSED")
        good = refused and after
    else:
        good = not first.startswith("REFUSED")
    print(("PASS" if good else "FAIL") + ": replay " + tool + (" refused first, allowed after skill search" if is_action else " read-only allowed"))
    ok += good
print("RESULT %d/6 replay" % ok)
assert ok == 6
