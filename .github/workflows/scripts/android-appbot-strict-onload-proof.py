#!/usr/bin/env python3
"""To be run only after the opt-in strict-on-load Android fixture is installed."""
import itertools
import json
import os
import re
import subprocess
import urllib.request


URL = os.environ["WK_STRICT_ONLOAD_URL"]
TOKEN = os.environ["WK_STRICT_ONLOAD_TOKEN"]
SERIAL = os.environ["ANDROID_SERIAL"]
assert re.fullmatch(r"http://127\.0\.0\.1:\d{1,5}/mcp", URL), "loopback MCP required"
assert re.fullmatch(r"emulator-\d+", SERIAL), "disposable Android emulator required"
assert TOKEN, "missing fixture bearer"
assert subprocess.check_output(
    ["adb", "-s", SERIAL, "shell", "getprop", "ro.kernel.qemu"], timeout=10
).strip() == b"1", "not an Android emulator"

PATH = "appbot/strict-onload-proof.txt"
ORIGINAL = "onload-original"
REPLACEMENT = "onload-updated"
ONE = ("fixture-one", "Fixture skill one: full.")
TWO = ("fixture-two", "Fixture skill two: full.")
FILE_ARGS = {"label": "documents", "path": PATH}
IDS = itertools.count(71000)
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(method, params, session=None):
    request_id = next(IDS)
    hdr = {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json",
           "Accept": "application/json"}
    if session is not None:
        hdr["Mcp-Session-Id"] = session
    req = urllib.request.Request(
        URL, data=json.dumps({"jsonrpc": "2.0", "id": request_id, "method": method,
                              "params": params}).encode("utf-8"), headers=hdr)
    with OPENER.open(req, timeout=12) as resp:
        wire = json.load(resp)
        assert wire.get("id") == request_id and "result" in wire, "MCP request failed"
        return wire["result"], resp.headers.get("Mcp-Session-Id")


def init(client):
    _, sid = call("initialize", {"protocolVersion": "2025-11-25", "capabilities": {},
                                 "clientInfo": {"name": client, "version": "1"}})
    assert sid and re.fullmatch(r"[0-9a-f]{32}", sid), "missing server-minted session"
    return sid


def tool(name, args, sid):
    return call("tools/call", {"name": name, "arguments": args}, sid)[0]


def blocked(result, missing):
    assert result["isError"] is True, "ordinary tool unexpectedly executed"
    assert result.get("structuredContent") == {
        "ok": False, "error": "on_load_blocked", "phase": "pre_execution",
        "reason": "required_skills_not_read", "missing": missing,
    }, "missing or incorrect strict on-load reason"


def disk(expected):
    actual = subprocess.check_output(
        ["adb", "-s", SERIAL, "exec-out", "cat", "/sdcard/Documents/" + PATH], timeout=10)
    assert actual == expected.encode("utf-8"), "unexpected fixture bytes"


def must_not_dispatch(sid, missing, expected):
    blocked(tool("saf_read", FILE_ARGS, sid), missing)
    blocked(tool("saf_write", dict(FILE_ARGS, text="must not be written"), sid), missing)
    disk(expected)


def serve(sid, fixture):
    result = tool("wkappbot_cli", {"args": ["skill", "read", fixture[0]]}, sid)
    assert result["isError"] is False, "full bootstrap read did not succeed"
    assert result["content"][0]["text"] == fixture[1], "full fixture body differs"


def run_proof():
    a, b = init("strict-onload-a"), init("strict-onload-b")
    assert a != b, "sessions not distinct"
    assert isinstance(call("tools/list", {}, a)[0]["tools"], list), "protocol preflight should work"
    missing_all = [ONE[0], TWO[0]]
    disk(ORIGINAL)
    must_not_dispatch(a, missing_all, ORIGINAL)
    if os.getenv("WK_STRICT_ONLOAD_HOSTED_FIXTURE") == "1":
        # The public read uses neither the handset bearer nor a phone session.
        body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
            "name": "wkappbot_cli", "arguments": {"args": ["skill", "read", ONE[0]]}
        }}
        public = urllib.request.Request(URL.removesuffix("/mcp") + "/skills/mcp",
            data=json.dumps(body).encode("utf-8"), headers={"Content-Type": "application/json"})
        with OPENER.open(public, timeout=12) as response:
            catalog = json.load(response)["result"]
        assert catalog["isError"] is False
        assert "Public fixture only" in catalog["content"][0]["text"]
        must_not_dispatch(a, missing_all, ORIGINAL)
        print("PASS: public Worker catalog read did not satisfy real phone on-load")
    search = tool("wkappbot_cli", {"args": ["skill", "search", "fixture", "replace", "file"]}, a)
    assert search["isError"] is False, "bootstrap search should work"
    filtered = tool("wkappbot_cli", {"args": ["skill", "read", ONE[0]], "budget": 256}, a)
    if os.getenv("WK_STRICT_ONLOAD_HOSTED_FIXTURE") == "1":
        # Filtered calls deliberately stay on the catalog route; only subsequent
        # real Android denial and unchanged bytes classify it as no receipt.
        assert filtered["isError"] is False
        assert "Public fixture only" in filtered["content"][0]["text"]
    else:
        blocked(filtered, missing_all)
    must_not_dispatch(a, missing_all, ORIGINAL)
    serve(a, ONE)
    must_not_dispatch(a, [TWO[0]], ORIGINAL)
    serve(a, TWO)
    write = tool("saf_write", dict(FILE_ARGS, text=REPLACEMENT), a)
    assert write["isError"] is False and json.loads(write["content"][0]["text"])["ok"], "write failed"
    read = tool("saf_read", FILE_ARGS, a)
    assert read["isError"] is False, "read failed"
    file = json.loads(read["content"][0]["text"])
    assert file["ok"] is True and file["truncated"] is False and file["text"] == REPLACEMENT, "readback differs"
    disk(REPLACEMENT)
    must_not_dispatch(b, missing_all, REPLACEMENT)
    print("PASS: authenticated emulator strict on-load, full responses, write/readback, and session isolation")


if __name__ == "__main__":
    run_proof()
