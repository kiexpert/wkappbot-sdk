"""Exercise only synthetic editors on a GitHub-hosted emulator."""
import http.client
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request


def call(name, args, timeout=12):
    body = json.dumps({"jsonrpc": "2.0", "id": 31, "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode()
    req = urllib.request.Request(sys.argv[1], data=body, headers={
        "Authorization": "Bearer " + os.environ["MCP_FIXTURE_TOKEN"], "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as reply:
        return json.load(reply)["result"]


def content(result):
    text = result["content"][0]["text"]
    try:
        return json.loads(text)
    except ValueError:
        # say WHAT the tool answered instead of JSON (the bare JSONDecodeError hid it in the red runs 50552419900 and D2 job 156153365310)
        raise ValueError("plain text answer: " + text[:200].replace("\n", " | "))


def find(desc, timeout=12):
    return [n for n in content(call("a11y_find", {"query": desc}, timeout))
            if n["desc"] == desc and n["editable"]]


def transient_transport(error):
    # Never interpret authorization/HTTP status, an arbitrary tool error, or a
    # failed mutation as permission to retry. Only read-only snapshots use this.
    if isinstance(error, urllib.error.HTTPError):
        return False
    if isinstance(error, urllib.error.URLError):
        error = error.reason
    return isinstance(error, (TimeoutError, http.client.RemoteDisconnected, ConnectionResetError))


def wait_snapshot(desc, predicate, timeout, per_read=12, times=None):
    deadline = time.monotonic() + timeout
    last = "no matching editor"
    while (remaining := deadline - time.monotonic()) > 0:
        started = time.monotonic()
        try:
            matches = find(desc, min(per_read, remaining))
            last = f"{len(matches)} matching editors"
            if times is not None:
                times.append(round(time.monotonic() - started, 2))
            if time.monotonic() <= deadline and predicate(matches):
                return matches
        except (KeyError, ValueError) as error:
            # Accessibility may return a non-JSON snapshot during an Activity switch.
            last = type(error).__name__
            if times is not None:
                times.append(round(time.monotonic() - started, 2))
        except (OSError, http.client.HTTPException) as error:
            if not transient_transport(error):
                raise
            last = type(error).__name__
            if times is not None:
                times.append(round(time.monotonic() - started, 2))
        time.sleep(min(0.25, max(0, deadline - time.monotonic())))
    raise AssertionError(f"{desc}: guarded fixture snapshot not ready ({last})")


def wait_for_editor(desc, old_window=None, timeout=30, per_read=12):
    return wait_snapshot(desc, lambda nodes: len(nodes) == 1 and
                         (old_window is None or nodes[0]["windowId"] != old_window),
                         timeout, per_read)


def expect_readback(desc, expected, total=15, per_read=6):
    # A separate inspection may briefly see the previous snapshot. Never replay
    # the write; each read has its own limit, the readback a bounded total, and
    # the text must be exact. Only times are printed, never editor text.
    times = []
    try:
        wait_snapshot(desc, lambda nodes: [n["text"] for n in nodes] == [expected], total, per_read, times)
    finally:
        print(f"readback of {desc}: snapshot seconds {times}", flush=True)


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


def main():
    matches = wait_for_editor("QA unique editor")
    node = matches[0]
    base = {key: node[key] for key in ("packageName", "windowId")}
    base.update(text="fixture verified", target="QA unique editor")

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
    next_matches = wait_for_editor("ime-fixture-field", base["windowId"])
    expect("STALE_WINDOW", base)
    print("PASS: guarded MCP/CLI writes, exact readback, ambiguity rejection and real fixture window switch")


if __name__ == "__main__":
    if len(sys.argv) < 3 or "MCP_FIXTURE_TOKEN" not in os.environ:
        # Script Self-Test runs every changed script with no arguments: this one needs the emulator's MCP URL, the fixture activity and a token.
        print("SKIP: needs <mcp-url> <second-activity> and MCP_FIXTURE_TOKEN; the full run is in android-appbot-build (Emulator MCP check)")
        sys.exit(0)
    main()
