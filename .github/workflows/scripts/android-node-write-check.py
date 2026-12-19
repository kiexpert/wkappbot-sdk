"""Exercise only synthetic editors on a GitHub-hosted emulator."""
import json
import os
import subprocess
import sys
import time
import urllib.request


if len(sys.argv) < 3 or "MCP_FIXTURE_TOKEN" not in os.environ:
    # Script Self-Test runs every changed script with no arguments: this one needs the emulator's MCP URL, the fixture activity and a token.
    print("SKIP: needs <mcp-url> <second-activity> and MCP_FIXTURE_TOKEN; the full run is in android-appbot-build (Emulator MCP check)")
    sys.exit(0)


def call(name, args):
    body = json.dumps({"jsonrpc": "2.0", "id": 31, "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode()
    req = urllib.request.Request(sys.argv[1], data=body, headers={
        "Authorization": "Bearer " + os.environ["MCP_FIXTURE_TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=12) as reply:
        return json.load(reply)["result"]


def content(result):
    return json.loads(result["content"][0]["text"])


class WindowNotReady(ValueError):
    pass


def find(desc):
    result = call("a11y_find", {"query": desc})
    try:
        nodes = content(result)
    except (KeyError, IndexError, TypeError, ValueError) as error:
        first = next(iter(result.get("content", [])), {}).get("text")
        if result.get("isError") is True and first == "No active accessibility window. Open the target app on the device and try again.":
            raise WindowNotReady("a11y_find: transient no active accessibility window") from error
        # Keep arbitrary MCP output out of release logs; report only the failure shape.
        raise AssertionError(f"a11y_find: invalid JSON reply (isError={result.get('isError')}, text={type(first).__name__})") from error
    assert isinstance(nodes, list), f"a11y_find: expected a node list, got {type(nodes).__name__}"
    return [n for n in nodes if n["desc"] == desc and n["editable"]]


def expect_readback(desc, expected):
    # The separate MCP inspection may briefly see the previous Android snapshot.
    # Give accessibility events time to invalidate it; never repeat the write.
    deadline = time.monotonic() + 3
    while True:
        try:
            actual = [n["text"] for n in find(desc)]
        except WindowNotReady as error:
            if time.monotonic() >= deadline:
                raise AssertionError(f"{desc}: no active window before readback deadline") from error
            time.sleep(0.1)
            continue  # Only the read repeats; the preceding write is never repeated.
        if actual == [expected]:
            return
        if time.monotonic() >= deadline:
            raise AssertionError(f"{desc}: expected {[expected]!r}, observed {actual!r}")
        time.sleep(0.1)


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




def expect_ask_for_ref(args, tool="a11y_type"):
    # several matches and no exact identity: the answer asks for a ref (never a silent guess, never a hard block)
    result = call(tool, args)
    payload = content(result)
    assert payload.get("error") == "ambiguous_target" and "ref" in payload["message"], payload
    assert result["isError"] is True, result
    assert sorted(r["text"] for r in find("QA duplicate editor")) == ["seed duplicate A", "seed duplicate B"], "an ambiguous call wrote something"


expect_ask_for_ref({"text": "do not write", "target": "QA duplicate editor"})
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
expect_readback("QA unique editor", "fixture verified")
expect_ask_for_ref({"args": ["a11y", "type", "legacy", "QA duplicate editor"]}, "wkappbot_cli")
# the legacy undirected CLI form types the REAL text into the unique match (it must never clear the field or type an empty string)
legacy = call("wkappbot_cli", {"args": ["a11y", "type", "legacy typed", "QA unique editor"]})
assert legacy["isError"] is False, legacy
expect_readback("QA unique editor", "legacy typed")
expect("VERIFIED", {"args": ["a11y", "type", "again via CLI", "QA unique editor",
                             base["packageName"], str(base["windowId"])]}, "wkappbot_cli")
expect_readback("QA unique editor", "again via CLI")
# a bare / short / malformed CLI type is a usage error and must leave the field untouched (never an empty write)
for bad in (["a11y", "type"], ["a11y", "type", "x", "QA unique editor", base["packageName"]],
            ["a11y", "type", "x", "QA unique editor", base["packageName"], "not-a-number"]):
    bare = call("wkappbot_cli", {"args": bad})
    assert bare["isError"] is True, bare
    expect_readback("QA unique editor", "again via CLI")
bare_tool = call("a11y_type", {})
assert bare_tool["isError"] is True, bare_tool
expect_readback("QA unique editor", "again via CLI")
expect("VERIFIED", dict(base, text=""))
expect_readback("QA unique editor", "")
# Move to a different Activity in the same APK and ensure the old target cannot write.
subprocess.run(["adb", "shell", "am", "start", "-W", "-n", sys.argv[2]],
               check=True, capture_output=True, text=True, timeout=20)
for _ in range(12):
    try:
        next_matches = find("ime-fixture-field")
        if len(next_matches) == 1 and next_matches[0]["windowId"] != base["windowId"]:
            break
    except (KeyError, ValueError):
        pass
    time.sleep(1)
else:
    raise AssertionError("Second fixture window did not take over")
expect("STALE_WINDOW", base)
print("PASS: guarded MCP/CLI writes, exact readback, ambiguity rejection and real fixture window switch")
