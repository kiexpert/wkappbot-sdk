#!/usr/bin/env python3
"""Poll dictation_status once while the app runs in its SHIPPED mode: pure wkhush acoustic path.
The external-ASR opt-in was removed; proof.sh even stages the legacy external_asr_opt_in=true setting and old model
files, which must be ignored fail-closed: no whisper.cpp, no SenseVoice/Zipformer live words, no fusion, no live
text, while the native wkhush acoustic tracker is fed every frame.
No arguments: offline self-test. Reports hold counts and state names only, never recognized text."""
import argparse, json, os, pathlib, subprocess, sys, time, urllib.request

APP = "kr.kivilab.appbot.debug"
SERIAL = "emulator-5554"
URL = "http://127.0.0.1:8765/mcp"
COUNTERS = ("finals", "finals_from_live_words", "dropped_clips", "whisper_won", "sensevoice_won", "alt_preserved")


def judge(s):
    """Failed requirements of the default mode answer, as fixed sentences."""
    bad = []
    if s.get("asr_mode") != "wkhush_only":
        bad.append("asr_mode is not wkhush_only")
    if s.get("live_engine_loaded"):
        bad.append("a live external sentence engine is loaded in the default mode")
    stream = s.get("live_stream") or {}
    if stream.get("state") != "idle" or stream.get("idle_reason") != "external_asr_off":
        bad.append("the live word stream is not off by policy")
    if (stream.get("streams_begun") or 0) != 0 or (stream.get("word_updates") or 0) != 0:
        bad.append("the live word stream ran in the default mode")
    model = s.get("live_model") or {}
    if model.get("state") != "absent" or (model.get("total_bytes") or 0) != 0:
        bad.append("a live sentence model is reported in the default mode")
    if s.get("live_lines") != []:
        bad.append("live lines are not empty in the default mode")
    c = s.get("counters")
    if not c:
        bad.append("no counters while dictation is active")
    else:
        for k in COUNTERS:
            if (c.get(k) or 0) != 0:
                bad.append("counter %s is not zero in the default mode" % k)
    a = (s.get("capture_queue") or {}).get("acoustic_tracker")
    if not a or a.get("available") is not True:
        bad.append("the native acoustic tracker is not available")
    elif (a.get("fed_frames") or 0) <= 0 or a.get("dropped_frames") != 0:
        bad.append("the native acoustic tracker did not receive every default-mode frame")
    return bad


def evidence(s):
    a = (s.get("capture_queue") or {}).get("acoustic_tracker") or {}
    c = s.get("counters") or {}
    return {"asr_mode": s.get("asr_mode"), "live_engine_loaded": s.get("live_engine_loaded"),
            "idle_reason": (s.get("live_stream") or {}).get("idle_reason"),
            "live_model": (s.get("live_model") or {}).get("state"),
            "acoustic_tracker": {k: a.get(k) for k in ("available", "fed_frames", "dropped_frames", "spawned")},
            "counters": {k: c.get(k) for k in COUNTERS}}


class Mcp:
    def __init__(self, token):
        self.token, self.session = token, None
        _, headers = self.post({"jsonrpc": "2.0", "id": 1, "method": "initialize",
                                "params": {"clientInfo": {"name": "wkhush-only-proof", "version": "1"}}})
        self.session = headers.get("Mcp-Session-Id")

    def post(self, body):
        head = [("Authorization", "Bearer " + self.token), ("Content-Type", "application/json")]
        if self.session:
            head.append(("Mcp-Session-Id", self.session))
        req = urllib.request.Request(URL, json.dumps(body).encode(), dict(head))
        with urllib.request.urlopen(req, timeout=30) as r:
            return json.loads(r.read().decode("utf-8")), r.headers

    def call(self, name, arguments):
        result = self.post({"jsonrpc": "2.0", "id": 2, "method": "tools/call",
                            "params": {"name": name, "arguments": arguments}})[0]["result"]
        return result["content"][0]["text"], bool(result.get("isError"))

    def status(self):
        text, error = self.call("dictation_status", {"limit": 0})
        if error:
            raise RuntimeError("dictation_status answered an error of %d characters" % len(text))
        return json.JSONDecoder().raw_decode(text)[0]


def adb(*args):
    return subprocess.run(["adb", "-s", SERIAL, *args], check=True, stdout=subprocess.PIPE,
                          timeout=60).stdout.decode("utf-8", "replace")


def wait(what, seconds, ready):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            value = ready()
            if value:
                return value
        except OSError:
            pass
        time.sleep(1)
    raise RuntimeError("timed out waiting: " + what)


def run(out):
    mcp = wait("MCP server", 120, lambda: Mcp(os.environ["TOKEN"]))
    first, _ = mcp.call("dictation_status", {})
    if not first.startswith("REFUSED["):
        raise RuntimeError("the on-load lock did not apply to dictation_status")
    mcp.call("wkappbot_cli", {"args": "skill search check phone dictation status"})

    def ready():
        s = mcp.status()
        tracker = (s.get("capture_queue") or {}).get("acoustic_tracker") or {}
        return s.get("dictation_active") and s.get("counters") is not None and (tracker.get("fed_frames") or 0) > 0 and s

    s = wait("active wkhush-only dictation", 600, ready)
    cli, error = mcp.call("wkappbot_cli", {"args": ["dictation", "status"], "budget": 100000})
    same = not error and set(json.JSONDecoder().raw_decode(cli)[0]) == set(s)
    bad = judge(s)
    if not same:
        bad.append("the CLI verb and the tool answered different fields")
    report = "\n".join(["== shipped default mode (wkhush_only)", json.dumps(evidence(s), ensure_ascii=False)]
                       + (["FAIL: " + b for b in bad] or ["PASS"])) + "\n"
    (out / "report-wkhush-only.txt").write_text(report, encoding="utf-8")
    print(report)
    return 1 if bad else 0


def self_test():
    good = {"asr_mode": "wkhush_only", "live_engine_loaded": False,
            "live_stream": {"state": "idle", "idle_reason": "external_asr_off", "streams_begun": 0, "word_updates": 0},
            "live_model": {"state": "absent", "total_bytes": 0}, "live_lines": [],
            "counters": {k: 0 for k in COUNTERS},
            "capture_queue": {"acoustic_tracker": {"available": True, "fed_frames": 40, "dropped_frames": 0, "spawned": 2}}}
    bad_optin = json.loads(json.dumps(good))
    bad_optin["asr_mode"] = "external_asr_opt_in"
    bad_text = json.loads(json.dumps(good))
    bad_text["live_lines"] = [{"text": "word"}]
    bad_counter = json.loads(json.dumps(good))
    bad_counter["counters"]["finals"] = 1
    bad_tracker = json.loads(json.dumps(good))
    bad_tracker["capture_queue"]["acoustic_tracker"]["fed_frames"] = 0
    checks = [("default answer passes", judge(good) == []),
              ("an opt-in answer fails", any("asr_mode" in b for b in judge(bad_optin))),
              ("live text fails", any("live lines" in b for b in judge(bad_text))),
              ("a non-zero final fails", any("finals" in b for b in judge(bad_counter))),
              ("an unfed tracker fails", any("tracker" in b for b in judge(bad_tracker)))]
    for name, ok in checks:
        print(("ok   " if ok else "FAIL ") + name)
    return 0 if all(ok for _, ok in checks) else 1


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    p = argparse.ArgumentParser()
    p.add_argument("--out", type=pathlib.Path, required=True)
    sys.exit(run(p.parse_args().out))
