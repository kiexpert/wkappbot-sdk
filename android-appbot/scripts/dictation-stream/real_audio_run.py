#!/usr/bin/env python3
"""Host side of the real-audio dictation proof: play fixtures into the emulator microphone, screencap, record, report.
No arguments: offline self-test (no device, stdlib only)."""
import argparse, array, json, pathlib, queue, re, subprocess, sys, threading, time, wave

HERE = pathlib.Path(__file__).resolve().parent
INJECT = HERE.parent / "dictation-real-guide-e2e" / "inject_public_mic.py"
APP = "kr.kivilab.appbot.debug"
SERIAL = "emulator-5554"


def table_rows():
    """14 initials x 10 vowels, no final consonant, built by rule (no first-grade table exists in this repository)."""
    initials = [0, 2, 3, 5, 6, 7, 9, 11, 12, 14, 15, 16, 17, 18]
    vowels = [0, 2, 4, 6, 8, 12, 13, 17, 18, 20]
    return [{"id": f"c{i + 1:02d}v{j + 1:02d}", "text": chr(0xAC00 + c * 588 + v * 28)}
            for i, c in enumerate(initials) for j, v in enumerate(vowels)]


def hangul(text):
    return re.sub(r"[^가-힣]", "", text)


def hits(expected, got):
    """Syllables of expected found in got, in order (longest common subsequence)."""
    a, b = hangul(expected), hangul(got)
    row = [0] * (len(b) + 1)
    for ch in a:
        previous = 0
        for j, other in enumerate(b, 1):
            previous, row[j] = row[j], previous + 1 if ch == other else max(row[j], row[j - 1])
    return row[-1]


def onset_seconds(pcm):
    """First 20 ms frame with RMS over 400, as seconds into the 16 kHz PCM16 bytes."""
    samples = array.array("h", pcm)
    for i in range(0, len(samples) - 319, 320):
        if sum(v * v for v in samples[i:i + 320]) / 320 > 400 * 400:
            return i / 16000
    return 0.0


def words_of(event):
    """Recognized words in one live state. The row's other text (waiting, acoustic shorthand) is not recognition."""
    return " ".join(lane["text"] for lane in event["lanes"] if lane["tag"].startswith("dictation_live_lane_"))


def merge(words, shown):
    """A lane shows only its last words after an ellipsis; splice them onto what was shown before."""
    new = shown.split()
    if not new or new[0] != "…":
        return new
    new = new[1:]
    for i in range(len(words) - 1, -1, -1):
        if new and words[i] == new[0]:
            return words[:i] + new
    return words + new


def busy(events):
    """Whether the live row still says it is collecting or decoding."""
    for e in reversed(events):
        if e["kind"] == "live":
            text = " ".join(lane["text"] for lane in e["lanes"])
            return "인식 중" in text or "음향 수집 중" in text
    return False


def score(fixtures, events):
    """Attribute live and saved text to each fixture by device-clock time window."""
    for n, f in enumerate(fixtures):
        lo = f["start"]
        hi = fixtures[n + 1]["start"] if n + 1 < len(fixtures) else float("inf")
        f["final"] = " ".join(e["text"].strip() for e in events if e["kind"] == "final" and lo <= e["spokenAt"] < hi)
        saved = [e["at"] for e in events if e["kind"] == "final" and lo <= e["spokenAt"] < hi]
        f["final_after_stream_end"] = (max(saved) - f["end"]) / 1000 if saved and f.get("end") else None
        states = [(e["at"], words_of(e)) for e in events if e["kind"] == "live" and lo <= e["at"] < hi]
        # One utterance's live text grows until it is cleared; keep the last text of each.
        finished, words = [], []
        for _, text in states:
            if text:
                words = merge(words, text)
            elif words:
                finished.append(" ".join(words))
                words = []
        f["live"] = " / ".join(finished + ([" ".join(words)] if words else []))
        texts = []
        for _, text in states:
            if text and (not texts or texts[-1] != text):
                texts.append(text)
        f["live_updates"] = texts
        first = next((at for at, text in states if text), None)
        f["first_word_delay"] = None if first is None or f.get("onset") is None else (first - f["onset"]) / 1000
    return fixtures


def report(fixtures, head):
    lines = list(head)
    for group, title in (("table", "PRONUNCIATION TABLE (SYNTHETIC VOICE, espeak-ng ko; rows built by rule)"),
                         ("wav", "HUMAN SPEECH (the streaming model repository's test_wavs)")):
        rows = [f for f in fixtures if f["group"] == group]
        total = sum(len(hangul(f["expected"])) for f in rows)
        lines += ["", f"== {title}", f"fixtures played: {len(rows)}"]
        for f in rows:
            size = len(hangul(f["expected"]))
            delay = "none seen" if f["first_word_delay"] is None else f"{f['first_word_delay']:.2f} s"
            lines += ["", f"[{f['id']}] expected: {f['expected']}",
                      f"  live : {f['live'] or '(nothing)'}",
                      f"  final: {f['final'] or '(nothing)'}",
                      f"  syllable hits: live {hits(f['expected'], f['live'])}/{size}, final {hits(f['expected'], f['final'])}/{size}",
                      f"  first word on screen after voice onset was sent: {delay}; live text changes: {len(f['live_updates'])}",
                      "  saved sentence after the audio ended: " + ("none" if f.get("final_after_stream_end") is None
                                                               else f"{f['final_after_stream_end']:.1f} s")]
            if f.get("problem"):
                lines.append(f"  NOT DELIVERED: {f['problem']}")
            if group == "wav":
                lines += [f"    live step: {t}" for t in f["live_updates"]]
        delays = sorted(f["first_word_delay"] for f in rows if f["first_word_delay"] is not None)
        lines += ["", f"TOTAL {group}: syllable hits live {sum(hits(f['expected'], f['live']) for f in rows)}/{total}, "
                      f"final {sum(hits(f['expected'], f['final']) for f in rows)}/{total}; "
                      f"fixtures with live text {sum(bool(f['live']) for f in rows)}/{len(rows)}, "
                      f"with final text {sum(bool(f['final']) for f in rows)}/{len(rows)}; "
                      + (f"first-word delay median {delays[len(delays) // 2]:.2f} s, min {delays[0]:.2f}, max {delays[-1]:.2f}"
                         if delays else "no first-word delay measured")]
        if group == "table":
            exact = sum(hangul(f["final"]) == f["expected"] for f in rows)
            lines.append(f"TOTAL table rows whose final text is exactly the one syllable: {exact}/{len(rows)}")
    lines += ["", "NOT PROVEN: arm64 code, a phone microphone or room acoustics, human reading of the table, "
                  "the release APK or the release signing. x86_64 debug build on an emulator only."]
    return "\n".join(lines) + "\n"


def adb(*args, **kw):
    return subprocess.run(["adb", "-s", SERIAL, *args], check=kw.pop("check", True), stdout=subprocess.PIPE, timeout=60, **kw).stdout


def device_events():
    raw = adb("exec-out", "run-as", APP, "cat", "files/real-audio/events.jsonl", check=False).decode("utf-8", "replace")
    out = []
    for line in raw.splitlines():
        try:
            out.append(json.loads(line))
        except ValueError:
            pass
    return out


def clock_offset():
    """Device wall clock minus host wall clock, ms."""
    samples = []
    for _ in range(5):
        a = time.time()
        device = int(adb("shell", "date", "+%s%3N").decode().strip())
        b = time.time()
        samples.append((b - a, device - (a + b) * 500))
    return min(samples)[1]


def shot(out, name):
    (out / "screens").mkdir(exist_ok=True)
    (out / "screens" / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))


def play(discovery, extra, out):
    """Run the injector and yield its JSON events with the host time they arrived."""
    command = [sys.executable, str(INJECT), "--serial", SERIAL, "--discovery", str(discovery), *extra]
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines = queue.Queue()

    def pump():
        for line in process.stdout:
            lines.put((time.time() * 1000, line))
        lines.put(None)
    threading.Thread(target=pump, daemon=True).start()
    with (out / "inject.log").open("a") as log:
        while True:
            item = lines.get(timeout=120)
            if item is None:
                break
            at, line = item
            log.write(line)
            log.flush()
            try:
                yield at, json.loads(line)
            except ValueError:
                pass
    if process.wait() != 0:
        raise RuntimeError("microphone injection failed: " + (out / "inject.log").read_text()[-1500:])


def pause_until(ms):
    time.sleep(max(0, ms / 1000 - time.time()))


def run(a):
    out = a.out
    out.mkdir(parents=True, exist_ok=True)
    rows = table_rows()[:a.limit]
    (out / "table-rows.json").write_text(json.dumps(rows, ensure_ascii=False), encoding="utf-8")
    trans = dict(line.split(" ", 1) for line in a.trans.read_text(encoding="utf-8").splitlines() if line.strip())
    fixtures, problem = [], None
    observer = recorder = None
    offset = 0
    try:
        observer = subprocess.Popen(["adb", "-s", SERIAL, "shell", "am", "instrument", "-w", "-r",
                                     f"{APP}.test/kr.kivilab.appbot.DictationRealAudioObserver"],
                                    stdout=(out / "observer.log").open("w"), stderr=subprocess.STDOUT)
        adb("shell", "rm -f /sdcard/wk-stop /sdcard/wk-part-*.mp4")
        recorder = subprocess.Popen(["adb", "-s", SERIAL, "shell",
                                     "i=10; while [ $i -lt 60 ] && [ ! -e /sdcard/wk-stop ]; do "
                                     "screenrecord --time-limit 180 --size 360x800 --bit-rate 700000 /sdcard/wk-part-$i.mp4; i=$((i+1)); done"])
        deadline = time.time() + 420
        while not any(e["kind"] == "ready" for e in device_events()):
            if observer.poll() is not None or time.time() > deadline:
                raise RuntimeError("the dictation screen never became ready: " + json.dumps(device_events()[-3:], ensure_ascii=False))
            time.sleep(3)
        offset = clock_offset()
        shot(out, "00-ready")

        def wait_for_app(start):
            """Next fixture only after this one is saved and the row is idle (or gave up), so decoding cannot pile up."""
            begun = time.time()
            while time.time() - begun < 45:
                time.sleep(1)
                events = device_events()
                done = any(e["kind"] == "final" and e["spokenAt"] >= start for e in events)
                if not busy(events) and time.time() - begun > (2 if done else 8):
                    return
        # (a) the table in order, one stream per row.
        failures = 0
        for r in rows:
            name = f"table-{r['id']}-{r['text']}"
            single = out / "row.json"
            single.write_text(json.dumps([r], ensure_ascii=False), encoding="utf-8")
            fixture = {"group": "table", "id": r["id"], "expected": r["text"], "start": time.time() * 1000 + offset}
            fixtures.append(fixture)
            try:
                for at, e in play(a.discovery, ["--case", "table", "--rows", str(single), "--gap", "0"], out):
                    if e["event"] == "table_row_start":
                        # 1 s of silence leads each row; a single syllable is short, so onset is taken as the end of that lead.
                        fixture.update(start=at + offset, onset=at + offset + 1000)
                        pause_until(at + 1200)
                        shot(out, f"{name}-1early")
                        pause_until(at + 2400)
                        shot(out, f"{name}-2middle")
                    elif e["event"] == "table_row":
                        fixture["end"] = at + offset
                failures = 0
            except (RuntimeError, queue.Empty) as failure:
                fixture["problem"] = str(failure)[-200:]
                failures += 1
                if failures == 3:
                    raise
            wait_for_app(fixture["start"])
            shot(out, f"{name}-3end")
        (out / "row.json").unlink(missing_ok=True)
        # (b) the four human recordings.
        for i in range(4):
            path = a.wavs / f"{i}.wav"
            with wave.open(str(path), "rb") as f:
                pcm = f.readframes(f.getnframes())
            seconds, lead = len(pcm) / 32000, onset_seconds(pcm)
            for at, e in play(a.discovery, ["--case", "wav", "--wav", str(path)], out):
                if e["event"] == "stream_start":
                    fixtures.append({"group": "wav", "id": f"{i}.wav", "expected": trans[f"{i}.wav"],
                                     "start": at + offset, "onset": at + offset + (1 + lead) * 1000})
                    pause_until(at + (1 + lead + 1.0) * 1000)
                    shot(out, f"human-{i}-1early")
                    pause_until(at + (1 + seconds / 2 + 0.5) * 1000)
                    shot(out, f"human-{i}-2middle")
                elif e["event"] == "stream_end":
                    fixtures[-1]["end"] = at + offset
            wait_for_app(fixtures[-1]["start"])
            shot(out, f"human-{i}-3end")
    except Exception as failure:  # upload what did run, with the exact error
        problem = f"{type(failure).__name__}: {failure}"
        try:
            shot(out, "failure")
        except Exception:
            pass
    finally:
        adb("shell", "run-as", APP, "touch", "files/real-audio/stop", check=False)
        adb("shell", "touch /sdcard/wk-stop; pkill -INT screenrecord", check=False)
        for process in (recorder, observer):
            if process:
                try:
                    process.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    process.kill()
    events = device_events()
    (out / "observer-events.jsonl").write_text("".join(json.dumps(e, ensure_ascii=False) + "\n" for e in events), encoding="utf-8")
    (out / "logcat-tail.txt").write_bytes(adb("logcat", "-d", "-t", "1500", check=False))
    video(out)
    score(fixtures, events)
    (out / "fixtures.json").write_text(json.dumps(fixtures, ensure_ascii=False, indent=1), encoding="utf-8")
    head = ["Real dictation screen (MainActivity > 받아쓰기 records) on an x86_64 emulator, debug APK.",
            "Audio goes into the emulator microphone over authenticated gRPC injectAudio. No text is supplied to the app.",
            "Live = text of the live row read from the accessibility tree; final = sentences the app saved in its archive.",
            (out / "device.txt").read_text() if (out / "device.txt").exists() else "",
            f"table rows planned: {len(rows)}; dictation phases seen: {[e['phase'] for e in events if e['kind'] == 'phase']}"]
    if problem:
        head.append("RUN DID NOT COMPLETE: " + problem)
    text = report(fixtures, head)
    (out / "report.txt").write_text(text, encoding="utf-8")
    print(text)
    live = sum(bool(f["live"]) for f in fixtures if f["group"] == "wav")
    # Accuracy is reported, not gated. The job fails only if the run broke or no human recording produced any live text.
    return 1 if problem or live == 0 else 0


def video(out):
    parts = []
    for name in adb("shell", "ls /sdcard/wk-part-*.mp4", check=False).decode().split():
        local = out / pathlib.Path(name).name
        adb("pull", name, str(local), check=False)
        if local.exists() and local.stat().st_size > 1000:
            parts.append(local)
    listing = out / "parts.txt"
    listing.write_text("".join(f"file '{p.name}'\n" for p in parts))
    joined = subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "concat", "-safe", "0", "-i", str(listing), "-c", "copy",
                             str(out / "dictation-screen.mp4")], check=False)
    if joined.returncode == 0:
        for p in parts:
            p.unlink()
    listing.unlink()


def self_test():
    rows = table_rows()
    checks = [
        ("140 distinct one-syllable rows", len(rows) == 140 and len({r["text"] for r in rows}) == 140 and rows[0] == {"id": "c01v01", "text": "가"}),
        ("in-order syllable hits", hits("가나다", "가 라 다.") == 2 and hits("가", "") == 0),
        ("onset of a tone after silence", onset_seconds(bytes(6400) + array.array("h", [3000] * 640).tobytes()) == 0.2),
    ]
    fixtures = [{"group": "wav", "id": "0.wav", "expected": "가나", "start": 1000, "onset": 2000},
                {"group": "table", "id": "c01v01", "expected": "가", "start": 9000, "onset": 10000}]
    lane = "dictation_live_lane_center"
    events = [{"kind": "live", "at": 2100, "lanes": [{"tag": "dictation_live_horizontal_body", "text": "(음향 수집 중) · =Aw"}]},
              {"kind": "live", "at": 2500, "lanes": [{"tag": lane, "text": "가"}]},
              {"kind": "live", "at": 2900, "lanes": [{"tag": lane, "text": "가나"}]},
              {"kind": "live", "at": 3000, "lanes": []},
              {"kind": "final", "at": 4000, "spokenAt": 2100, "text": "가나."},
              {"kind": "final", "at": 11000, "spokenAt": 10100, "text": "다"}]
    score(fixtures, events)
    checks.append(("text is attributed by time window", fixtures[0]["live"] == "가나" and fixtures[0]["final"] == "가나."
                   and fixtures[0]["first_word_delay"] == 0.5 and fixtures[1]["final"] == "다" and fixtures[1]["first_word_delay"] is None))
    checks.append(("an elided lane is spliced onto earlier words", merge(["a", "b", "c"], "… b c d") == ["a", "b", "c", "d"]))
    checks.append(("report states the numbers", "final 2/2" in report(fixtures, []) and "exactly the one syllable: 0/1" in report(fixtures, [])))
    for name, ok in checks:
        print(("ok   " if ok else "FAIL ") + name)
    print(f"RESULT {sum(ok for _, ok in checks)}/{len(checks)}")
    return 0 if all(ok for _, ok in checks) else 1


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    p = argparse.ArgumentParser()
    p.add_argument("--discovery", type=pathlib.Path, required=True)
    p.add_argument("--wavs", type=pathlib.Path, required=True)
    p.add_argument("--trans", type=pathlib.Path, required=True)
    p.add_argument("--out", type=pathlib.Path, required=True)
    p.add_argument("--limit", type=int, default=140)
    sys.exit(run(p.parse_args()))
