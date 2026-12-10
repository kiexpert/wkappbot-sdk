"""Exercise only synthetic editors on a GitHub-hosted emulator."""
import json
import os
import sys
import time
import urllib.request


def call(name, args):
    body = json.dumps({"jsonrpc": "2.0", "id": 31, "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode()
    req = urllib.request.Request(sys.argv[1], data=body, headers={
        "Authorization": "Bearer " + os.environ["MCP_FIXTURE_TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=12) as reply:
        return json.load(reply)["result"]


def content(result):
    return json.loads(result["content"][0]["text"])


def find(desc):
    return [n for n in content(call("a11y_find", {"query": desc}))
            if n["desc"] == desc and n["editable"]]


for _ in range(15):
    try:
        matches = find("QA unique editor")
        if len(matches) == 1:
            break
    except (KeyError, ValueError):
        pass
    time.sleep(1)
else:
    raise AssertionError("Synthetic guarded editor did not appear")

node = matches[0]
base = {key: node[key] for key in ("packageName", "windowId")}
base.update(text="fixture verified", target="QA unique editor")


def expect(code, args, tool="a11y_type"):
    result = call(tool, args)
    payload = content(result)
    assert payload["code"] == code, payload
    assert result["isError"] == (code != "VERIFIED"), result


expect("INVALID_TARGET", {"text": "do not write"})
expect("INVALID_TARGET", dict(base, target=""))
expect("INVALID_TARGET", {k: v for k, v in base.items() if k != "text"})
expect("STALE_WINDOW", dict(base, packageName="fixture.invalid"))
expect("STALE_WINDOW", dict(base, windowId=node["windowId"] + 1))
expect("AMBIGUOUS_TARGET", dict(base, target="QA duplicate editor"))
expect("TARGET_NOT_FOUND", dict(base, target="unique editor"))
expect("WRITE_REJECTED", dict(base, target="QA rejecting editor"))
expect("WRITE_UNVERIFIED", dict(base, target="QA ignoring editor"))
assert sorted(r["text"] for r in find("QA duplicate editor")) == ["seed duplicate A", "seed duplicate B"]
assert find("QA rejecting editor")[0]["text"] == "seed rejecting"
assert find("QA ignoring editor")[0]["text"] == "seed ignoring"
assert find("QA unique editor")[0]["text"] == "seed unique"
expect("VERIFIED", base)
assert find("QA unique editor")[0]["text"] == "fixture verified"
expect("INVALID_TARGET", {"args": ["a11y", "type", "legacy"]}, "wkappbot_cli")
expect("VERIFIED", {"args": ["a11y", "type", "again via CLI", "QA unique editor",
                             base["packageName"], str(base["windowId"])]}, "wkappbot_cli")
assert find("QA unique editor")[0]["text"] == "again via CLI"
print("PASS: guarded MCP and CLI writes verify readback, reject ambiguity, and never choose another destination")
