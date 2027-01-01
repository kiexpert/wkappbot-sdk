#!/usr/bin/env python3
"""Poll the dictation_status MCP tool while test speech plays into the emulator microphone. No arguments: offline self-test.

Shipped dictation is wkhush acoustic only: no external ASR (whisper.cpp/SenseVoice/Zipformer/fusion) engine, model or
live text may appear, no sentence may be archived, and the native wkhush acoustic tracker still receives every frame.
Recognized words stay in this process's memory: every file and line printed holds hashes, lengths and counts only."""
import argparse, hashlib, json, os, pathlib, subprocess, sys, threading, time, urllib.request

HERE = pathlib.Path(__file__).resolve().parent
INJECT = HERE.parent / "dictation-real-guide-e2e" / "inject_public_mic.py"
APP = "kr.kivilab.appbot.debug"
SERIAL = "emulator-5554"
URL = "http://127.0.0.1:8765/mcp"
ZERO_COUNTERS = ("live_updates", "finals", "finals_from_live_words", "dropped_clips",
                 "whisper_won", "sensevoice_won", "alt_preserved")


def digest(text):
    return None if text is None else hashlib.sha256(text.encode("utf-8")).hexdigest()[:12]


def reduce(status):
    """One answer as it may be written down: no recognized words."""
    counters = status.get("counters") or {}
    return {"active": status["dictation_active"], "access": status["text_access"], "input": status.get("input_mode"),
            "asr_mode": status.get("asr_mode"), "live_engine_loaded": status.get("live_engine_loaded"),
            "stream": status["live_stream"], "counters": {k: counters.get(k) for k in ZERO_COUNTERS},
            "lines": [[line["lane"], line["revision"], line["chars"], digest(line["text"]), line["state"]] for line in status["live_lines"]],
            "saved": [[s["chars"], digest(s["text"])] for s in status.get("saved_sentences") or []],
            "acoustic_tracker": (status.get("capture_queue") or {}).get("acoustic_tracker")}


def texts_of(status):
    return [x["text"] for x in status["live_lines"] + (status.get("saved_sentences") or []) if x["text"]]


def judge(phase, samples):
    """Failed requirements of one playback, as fixed sentences."""
    bad = []
    lines = [line for s in samples for line in s["lines"]]
    saved = [x for s in samples for x in s["saved"]]
    if not all(s["active"] for s in samples):
        bad.append("dictation was not active in every answer")
    if any(s.get("asr_mode") != "wkhush_only" for s in samples):
        bad.append("every answer must be the shipped wkhush_only mode")
    if any(s.get("live_engine_loaded") for s in samples):
        bad.append("a live external ASR engine was loaded")
    if lines:
        bad.append("live sentence rows appeared in wkhush-only mode")
    if saved:
        bad.append("saved sentences appeared in wkhush-only mode")
    if any(s["stream"].get("idle_reason") != "external_asr_off" for s in samples):
        bad.append("the live word stream is not off by policy")
    if any((s["stream"].get("streams_begun") or 0) or (s["stream"].get("word_updates") or 0) or s["stream"].get("failures")
           for s in samples):
        bad.append("streaming recognizer counters are not zero")
    for key in ZERO_COUNTERS:
        if any((s["counters"].get(key) or 0) != 0 for s in samples):
            bad.append("counter %s is not zero in wkhush-only mode" % key)
            break
    acoustic = [s["acoustic_tracker"] for s in samples if s.get("acoustic_tracker") is not None]
    if not acoustic or not any(a.get("available") is True and (a.get("spawned") or 0) > 0 and
            (a.get("capture_peak") or 0) > 0 and (a.get("fed_frames") or 0) > 0 for a in acoustic):
        bad.append("no native acoustic candidates on real microphone playback")
    if any(a.get("available") is not True or a.get("dropped_frames") != 0 or
            not (0 <= a["active"] <= a["peak"] <= a["capture_peak"] <= 1024) or
            a["active"] + a["expired"] + a["cap_evictions"] != a["spawned"] for a in acoustic):
        bad.append("native tracker unavailable, missed authorized frames or returned inconsistent counts")
    expected_access = "owner_switch_off" if phase == "off" else "granted"
    if any(s["access"] != expected_access for s in samples):
        bad.append("text access switch state did not match")
    return bad


class Mcp:
    def __init__(self, token):
        self.token, self.session = token, None
        _, headers = self.post({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "status-proof", "version": "1"}}})
        self.session = headers.get("Mcp-Session-Id")

    def post(self, body):
        head = {"Authorization": "Bearer " + self.token, "Content-Type": "application/json"}
        if self.session:
            head["Mcp-Session-Id"] = self.session
        with urllib.request.urlopen(urllib.request.Request(URL, json.dumps(body).encode(), head), timeout=30) as r:
            return json.loads(r.read().decode("utf-8")), r.headers

    def call(self, name, arguments):
        result = self.post({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": name, "arguments": arguments}})[0]["result"]
        return result["content"][0]["text"], bool(result.get("isError"))

    def status(self):
        text, error = self.call("dictation_status", {"limit": 5})
        if error:
            raise RuntimeError("dictation_status answered an error of %d characters" % len(text))
        return json.JSONDecoder().raw_decode(text)[0]


def adb(*args):
    return subprocess.run(["adb", "-s", SERIAL, *args], check=True, stdout=subprocess.PIPE, timeout=60).stdout.decode("utf-8", "replace")


def in_front():
    return APP in "".join(line for line in adb("shell", "dumpsys", "window").splitlines() if "mCurrentFocus" in line)


def wait(what, seconds, ready):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            value = ready()
            if value:
                return value
        except OSError:
            pass  # the service is still starting
        time.sleep(1)
    raise RuntimeError("timed out waiting: " + what)


def run(a):
    mcp = wait("MCP server", 120, lambda: Mcp(os.environ["TOKEN"]))
    head = []
    first, _ = mcp.call("dictation_status", {})
    if not first.startswith("REFUSED["):
        raise RuntimeError("the on-load lock did not apply to dictation_status")
    head.append("locked before skill search: yes")
    mcp.call("wkappbot_cli", {"args": "skill search check phone dictation status"})

    def ready():
        s = mcp.status()
        return s["dictation_active"] and s.get("counters") is not None and s
    idle = wait("active wkhush-only dictation", 600, ready)
    head.append("idle reason before speech: %s; mode %s; engine %s" % (idle["live_stream"]["idle_reason"],
                idle.get("asr_mode"), idle.get("live_engine_loaded")))
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    wait("AppBot to leave the front", 30, lambda: not in_front())
    failed = []

    def play():
        for n in range(4):
            done = subprocess.run([sys.executable, str(INJECT), "--serial", SERIAL, "--discovery", str(a.discovery),
                                   "--case", "wav", "--wav", str(a.wavs / f"{n}.wav")], stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, timeout=300).returncode
            if done:
                failed.append(n)
            time.sleep(2)
    player = threading.Thread(target=play, daemon=True)
    player.start()
    samples, seen, front, finished = [], set(), 0, None
    deadline = time.time() + 600
    while time.time() < deadline:
        status = mcp.status()
        samples.append(reduce(status))
        seen.update(t for t in texts_of(status) if len(t) >= 4)
        if len(samples) % 10 == 1:
            front += in_front()
        if not player.is_alive():
            finished = finished or time.time()
            if time.time() - finished > 8:
                break
        time.sleep(0.25)
    cli, error = mcp.call("wkappbot_cli", {"args": ["dictation", "status"], "budget": 100000})
    same = not error and set(json.JSONDecoder().raw_decode(cli)[0]) == set(mcp.status())
    bad = judge(a.phase, samples)
    if failed:
        bad.append("microphone injection failed for %d files" % len(failed))
    if front:
        bad.append("AppBot came to the front while polling")
    if not same:
        bad.append("the CLI verb and the tool answered different fields")
    logs = adb("exec-out", "run-as", APP, "sh", "-c", "find files -name '*.jsonl' -exec cat {} +") + adb("logcat", "-d")
    leaked = sum(t in logs for t in seen)
    if leaked:
        bad.append("recognized text found in a transcript or logcat")
    if "[dictation status: not recorded]" not in logs:
        bad.append("no redacted transcript entry was found")
    (a.out / f"samples-{a.phase}.jsonl").write_text("".join(json.dumps(s) + "\n" for s in samples), encoding="utf-8")
    last = samples[-1]
    head += [f"answers: {len(samples)}", f"input mode: {last['input']}", f"asr mode: {last['asr_mode']}",
             f"live engine loaded: {last['live_engine_loaded']}", f"live rows: {len(last['lines'])}",
             f"counters: {last['counters']}", "streaming: %s" % {k: last["stream"].get(k) for k in ("streams_begun", "word_updates", "failures")},
             f"saved sentences returned: {len(last['saved'])}", f"checked transcript+logcat against {len(seen)} strings, found {leaked}"]
    head += ["FAIL: " + b for b in bad] or ["PASS"]
    report = "\n".join([f"== owner text switch {a.phase}"] + head) + "\n"
    (a.out / f"report-{a.phase}.txt").write_text(report, encoding="utf-8")
    print(report)
    return 1 if bad else 0


def self_test():
    def answer(n, access):
        return {"dictation_active": True, "text_access": access, "input_mode": "mono",
                "asr_mode": "wkhush_only", "live_engine_loaded": False,
                "live_stream": {"state": "idle", "idle_reason": "external_asr_off", "streams_begun": 0, "word_updates": 0, "failures": 0},
                "counters": {k: 0 for k in ZERO_COUNTERS},
                "capture_queue": {"acoustic_tracker": {"available": True, "active": n, "peak": n,
                    "capture_peak": n, "spawned": n, "expired": 0, "cap_evictions": 0, "accepted": 0,
                    "fed_frames": n * 20, "dropped_frames": 0, "route_resets": 0}},
                "live_lines": [], "saved_sentences": []}
    off = [reduce(answer(n, "owner_switch_off")) for n in (1, 2, 3)]
    on = [reduce(answer(n, "granted")) for n in (1, 2, 3)]
    bad_optin = [reduce({**answer(1, "granted"), "asr_mode": "external_asr_opt_in"})]
    bad_text = [reduce({**answer(1, "granted"), "live_lines": [{"state": "live", "lane": "center", "revision": 1, "chars": 3, "text": "word1"}]})]
    bad_engine = [reduce({**answer(1, "granted"), "live_engine_loaded": True})]
    bad_counter = [reduce({**answer(1, "granted"), "counters": {**{k: 0 for k in ZERO_COUNTERS}, "finals": 1}})]
    bad_tracker = [reduce({**answer(1, "granted"), "capture_queue": {"acoustic_tracker": {**answer(1, "granted")["capture_queue"]["acoustic_tracker"], "available": False}}})]
    checks = [("wkhush-only counts pass with the switch off", judge("off", off) == []),
              ("wkhush-only counts pass with the switch on", judge("on", on) == []),
              ("an opt-in answer fails", any("wkhush_only" in b for b in judge("on", bad_optin))),
              ("live sentence text fails", any("live sentence" in b for b in judge("on", bad_text))),
              ("a loaded external ASR engine fails", any("engine" in b for b in judge("on", bad_engine))),
              ("a non-zero final counter fails", any("finals" in b for b in judge("on", bad_counter))),
              ("native unavailable fails", any("unavailable" in b for b in judge("on", bad_tracker))),
              ("a written answer holds no words", "word1" not in json.dumps(on))]
    for name, ok in checks:
        print(("ok   " if ok else "FAIL ") + name)
    return 0 if all(ok for _, ok in checks) else 1


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    p = argparse.ArgumentParser()
    p.add_argument("--phase", choices=("off", "on"), required=True)
    p.add_argument("--discovery", type=pathlib.Path, required=True)
    p.add_argument("--wavs", type=pathlib.Path, required=True)
    p.add_argument("--out", type=pathlib.Path, required=True)
    sys.exit(run(p.parse_args()))
