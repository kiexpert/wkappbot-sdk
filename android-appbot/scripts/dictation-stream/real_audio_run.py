#!/usr/bin/env python3
"""Host side of the real-audio dictation proof: play fixtures into the emulator microphone and report counts.
Recognized text, screen texts and logs stay in --work on the runner; --out (uploaded) gets counts, timings and jamo tables.
No arguments: offline self-test (no device, stdlib only)."""
import argparse, array, collections, json, pathlib, queue, re, subprocess, sys, threading, time, wave

HERE = pathlib.Path(__file__).resolve().parent
INJECT = HERE.parent / "dictation-real-guide-e2e" / "inject_public_mic.py"
APP = "kr.kivilab.appbot.debug"
VOICES = {"espeak": "espeak-ng ko", "supertonic": "Supertonic 3 int8, speaker 0, OpenRAIL-M model"}
CARRIER = ("이글자는", "입니다")  # the fixed words around the syllable in the carrier form, without spaces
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


def answer(text, form):
    """What was recognized for the syllable itself: the Hangul, less the carrier words that were recognized."""
    got = hangul(text)
    return got.removeprefix(CARRIER[0]).removesuffix(CARRIER[1]) if form == "carrier" else got


def right(f, key, form):
    """Exact: the syllable and nothing else (twice: the syllable twice)."""
    return answer(f[key], form) == f["expected"] * (2 if form == "twice" else 1)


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
    """Attribute live and saved text to each fixture by device-clock time window. Live text counts only from the row's own
    voice onset, and not while words that were already on the screen at that moment are still there."""
    for n, f in enumerate(fixtures):
        lo = f["start"]
        hi = fixtures[n + 1]["start"] if n + 1 < len(fixtures) else float("inf")
        f["final"] = " ".join(e["text"].strip() for e in events if e["kind"] == "final" and lo <= e["spokenAt"] < hi)
        saved = [e["at"] for e in events if e["kind"] == "final" and lo <= e["spokenAt"] < hi]
        f["final_after_stream_end"] = (max(saved) - f["end"]) / 1000 if saved and f.get("end") else None
        since = f.get("onset") or lo
        earlier = [words_of(e) for e in events if e["kind"] == "live" and e["at"] < since]
        f["stale_at_onset"] = stale = bool(earlier and earlier[-1])
        states = []
        for e in events:
            if e["kind"] != "live" or not since <= e["at"] < hi:
                continue
            text = words_of(e)
            stale = stale and bool(text)
            if not stale:
                states.append((e["at"], text))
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


INITIALS = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
VOWELS = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"


def jamo(syllable):
    n = ord(syllable) - 0xAC00
    return INITIALS[n // 588], VOWELS[n % 588 // 28], n % 28


def confusion(rows, key, form):
    """Per-consonant and per-vowel outcome of the first syllable shown for each one-syllable row."""
    pairs = [(jamo(f["expected"][0]), jamo(answer(f[key], form)[0]) if answer(f[key], form) else None) for f in rows]
    lines = [f"  [{key}] rows {len(rows)}: no Hangul {sum(g is None for _, g in pairs)}, consonant right "
             f"{sum(g is not None and g[0] == e[0] for e, g in pairs)}, vowel right "
             f"{sum(g is not None and g[1] == e[1] for e, g in pairs)}"]
    for part, name in ((0, "consonant"), (1, "vowel")):
        for wanted in dict.fromkeys(e[part] for e, _ in pairs):
            got = collections.Counter("-" if g is None else g[part] for e, g in pairs if e[part] == wanted)
            lines.append(f"    {name} {wanted}: {got[wanted]}/{sum(got.values())} right; "
                         + " ".join(f"{k}x{v}" for k, v in got.most_common() if k != wanted))
    return lines


def report(fixtures, head, voice="espeak", form="bare"):
    lines = list(head)
    for group, title in (("table", f"PRONUNCIATION TABLE (SYNTHETIC VOICE, {VOICES[voice]}; form: {form}; rows built by rule)"),
                         ("wav", "HUMAN SPEECH (the streaming model repository's test_wavs)")):
        rows = [f for f in fixtures if f["group"] == group]
        if not rows:
            continue
        total = sum(len(hangul(f["expected"])) for f in rows)
        lines += ["", f"== {title}", f"fixtures played: {len(rows)}, not delivered: {sum('problem' in f for f in rows)}"]
        if group == "wav":
            for f in rows:
                size = len(hangul(f["expected"]))
                lines.append(f"  {f['id']}: syllable hits live {hits(f['expected'], f['live'])}/{size}, "
                             f"final {hits(f['expected'], f['final'])}/{size}; live text changes {len(f['live_updates'])}")
        delays = sorted(f["first_word_delay"] for f in rows if f["first_word_delay"] is not None)
        saved = sorted(f["final_after_stream_end"] for f in rows if f.get("final_after_stream_end") is not None)
        lines += [f"rows that began with earlier words still on screen (those words not counted): "
                  f"{sum(f.get('stale_at_onset', False) for f in rows)}/{len(rows)}",
                  f"TOTAL {group}: syllable hits live {sum(hits(f['expected'], f['live']) for f in rows)}/{total}, "
                  f"final {sum(hits(f['expected'], f['final']) for f in rows)}/{total}; "
                  f"fixtures with live text {sum(bool(f['live']) for f in rows)}/{len(rows)}, "
                  f"with final text {sum(bool(f['final']) for f in rows)}/{len(rows)}; "
                  + (f"first-word delay median {delays[len(delays) // 2]:.2f} s, min {delays[0]:.2f}, max {delays[-1]:.2f}"
                     if delays else "no first-word delay measured")
                  + (f"; saved after audio end median {saved[len(saved) // 2]:.1f} s, max {saved[-1]:.1f}" if saved else "")]
        if group == "table":
            for key in ("live", "final"):
                answers = [answer(f[key], form) for f in rows]
                lines.append(f"TOTAL table rows whose {key} text is exactly the {form} form: "
                             f"{sum(right(f, key, form) for f in rows)}/{len(rows)}; first syllable right: "
                             f"{sum(a[:1] == f['expected'] for a, f in zip(answers, rows))}/{len(rows)}; syllable anywhere: "
                             f"{sum(f['expected'] in a for a, f in zip(answers, rows))}/{len(rows)}")
                lines += confusion(rows, key, form)
            lines.append("final exact, one digit per row in table order (for comparing runs): "
                         + "".join("1" if right(f, "final", form) else "0" for f in rows))
    lines += ["", "Synthetic voices cannot show graduation of the table: no human read it.",
              "NOT PROVEN: arm64 code, a phone microphone or room acoustics, human reading of the table, "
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
    out = a.work
    out.mkdir(parents=True, exist_ok=True)
    a.out.mkdir(parents=True, exist_ok=True)
    rows = table_rows()[:a.limit]
    (out / "table-rows.json").write_text(json.dumps(rows, ensure_ascii=False), encoding="utf-8")
    trans = dict(line.split(" ", 1) for line in a.trans.read_text(encoding="utf-8").splitlines() if line.strip())
    fixtures, problem = [], None
    observer = None
    offset = 0
    try:
        observer = subprocess.Popen(["adb", "-s", SERIAL, "shell", "am", "instrument", "-w", "-r",
                                     f"{APP}.test/kr.kivilab.appbot.DictationRealAudioObserver"],
                                    stdout=(out / "observer.log").open("w"), stderr=subprocess.STDOUT)
        deadline = time.time() + 420
        while not any(e["kind"] == "ready" for e in device_events()):
            if observer.poll() is not None or time.time() > deadline:
                raise RuntimeError("the dictation screen never became ready: " + json.dumps(device_events()[-3:], ensure_ascii=False))
            time.sleep(3)
        offset = clock_offset()

        def wait_for_app(start):
            """Next fixture only after this one is saved and the row is idle (or gave up), so decoding cannot pile up."""
            begun = time.time()
            while time.time() - begun < 45:
                time.sleep(1)
                events = device_events()
                done = any(e["kind"] == "final" and e["spokenAt"] >= start for e in events)
                if not busy(events) and time.time() - begun > (2 if done else 8):
                    return
        # (a) the table in order, one stream per row. The bare espeak row is synthesized by the injector itself; every
        # other condition is a wav made beforehand.
        failures = 0
        for r in rows:
            single = out / "row.json"
            single.write_text(json.dumps([r], ensure_ascii=False), encoding="utf-8")
            if a.rowwavs:
                path = a.rowwavs / f"{r['id']}.wav"
                with wave.open(str(path), "rb") as f:
                    lead = onset_seconds(f.readframes(f.getnframes()))
                extra = ["--case", "wav", "--wav", str(path)]
            else:
                lead, extra = 0, ["--case", "table", "--rows", str(single), "--gap", "0"]
            fixture = {"group": "table", "id": r["id"], "expected": r["text"], "start": time.time() * 1000 + offset}
            fixtures.append(fixture)
            try:
                for at, e in play(a.discovery, extra, out):
                    if e["event"] in ("table_row_start", "stream_start"):
                        # 1 s of silence leads each row; a single syllable is short, so onset is taken as the end of that lead.
                        fixture.update(start=at + offset, onset=at + offset + (1 + lead) * 1000)
                    elif e["event"] in ("table_row", "stream_end"):
                        fixture["end"] = at + offset
                failures = 0
            except (RuntimeError, queue.Empty) as failure:
                fixture["problem"] = str(failure)[-200:]
                failures += 1
                if failures == 3:
                    raise
            wait_for_app(fixture["start"])
        (out / "row.json").unlink(missing_ok=True)
        # (b) the four human recordings.
        for i in range(4 if a.human else 0):
            path = a.wavs / f"{i}.wav"
            with wave.open(str(path), "rb") as f:
                pcm = f.readframes(f.getnframes())
            lead = onset_seconds(pcm)
            for at, e in play(a.discovery, ["--case", "wav", "--wav", str(path)], out):
                if e["event"] == "stream_start":
                    fixtures.append({"group": "wav", "id": f"{i}.wav", "expected": trans[f"{i}.wav"],
                                     "start": at + offset, "onset": at + offset + (1 + lead) * 1000})
                elif e["event"] == "stream_end":
                    fixtures[-1]["end"] = at + offset
            wait_for_app(fixtures[-1]["start"])
    except Exception as failure:  # upload what did run, with the exact error
        problem = f"{type(failure).__name__}: {failure}"
    finally:
        adb("shell", "run-as", APP, "touch", "files/real-audio/stop", check=False)
        if observer:
            try:
                observer.wait(timeout=60)
            except subprocess.TimeoutExpired:
                observer.kill()
    events = device_events()
    score(fixtures, events)
    head = ["Real dictation screen (MainActivity > 받아쓰기 records) on an x86_64 emulator, debug APK.",
            "Audio goes into the emulator microphone over authenticated gRPC injectAudio. No text is supplied to the app.",
            "Live = text of the live row read from the accessibility tree; final = sentences the app saved in its archive.",
            f"capture queue counters at the end: {next((e['counts'] for e in reversed(events) if e['kind'] == 'queue'), 'not read')}",
            "first capture loss seen: " + next((f"{e['counts']} at table row {sum(f['start'] <= e['at'] for f in fixtures)}"
                                                 for e in events if e['kind'] == 'queue' and e['lost']), "none"),
            (out / "device.txt").read_text() if (out / "device.txt").exists() else "",
            f"table rows planned: {len(rows)}; dictation phases seen: {[e['phase'] for e in events if e['kind'] == 'phase']}"]
    if problem:
        head.append("RUN DID NOT COMPLETE: " + re.sub(r"[가-힣]+", "#", problem)[:600])
    text = report(fixtures, head, a.voice, a.form)
    (a.out / "report.txt").write_text(text, encoding="utf-8")
    print(text)
    live = sum(bool(f["live"]) for f in fixtures if f["group"] == "wav") if a.human else 1
    # Accuracy is reported, not gated. The job fails only if the run broke or no human recording produced any live text.
    return 1 if problem or live == 0 else 0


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
    held = [{"group": "table", "id": "c01v02", "expected": "갸", "start": 20000, "onset": 21000}]
    old = [{"kind": "live", "at": t, "lanes": [{"tag": lane, "text": w}] if w else []}
           for t, w in ((19000, "가"), (21200, "가"), (21500, ""), (22000, "갸"))]
    checks.append(("words from before the onset are not this row's", score(held, old)[0]["live"] == "갸"
                   and held[0]["stale_at_onset"] and held[0]["first_word_delay"] == 1.0))
    checks.append(("an elided lane is spliced onto earlier words", merge(["a", "b", "c"], "… b c d") == ["a", "b", "c", "d"]))
    checks.append(("report states the numbers", "final 2/2" in report(fixtures, []) and "exactly the bare form: 0/1" in report(fixtures, [])))
    checks.append(("report carries no recognized text", "가나" not in report(fixtures, []) and "consonant ㄱ: 0/1 right; ㄷx1" in report(fixtures, [])))
    checks.append(("carrier words are taken off before scoring", right({"final": "이 글자는 가 입니다.", "expected": "가"}, "final", "carrier")
                   and right({"final": "가 가", "expected": "가"}, "final", "twice")
                   and not right({"final": "가 가", "expected": "가"}, "final", "bare")))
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
    p.add_argument("--work", type=pathlib.Path, required=True)
    p.add_argument("--limit", type=int, default=140)
    p.add_argument("--voice", choices=tuple(VOICES), default="espeak")
    p.add_argument("--form", choices=("bare", "twice", "carrier"), default="bare")
    p.add_argument("--rowwavs", type=pathlib.Path)
    p.add_argument("--human", type=int, default=1)
    sys.exit(run(p.parse_args()))
