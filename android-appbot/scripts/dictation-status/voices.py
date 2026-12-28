#!/usr/bin/env python3
"""Two different voices into the emulator microphone, with light and dark pictures of the live rows. No arguments: offline self-test.

Speech: two clips of google/fleurs (ko_kr, dev split), licence CC BY 4.0 (Google, "FLEURS: Few-shot Learning Evaluation of
Universal Representations of Speech"), one the data set labels MALE and one FEMALE. Fetched at a pinned revision, digest checked,
never committed or uploaded. The pictures show the words the app recognized from these public clips."""
import array, hashlib, json, os, pathlib, re, struct, subprocess, sys, tarfile, tempfile, threading, time, urllib.request, wave
import xml.etree.ElementTree as ET

import poll

TAR_URL = "https://huggingface.co/datasets/google/fleurs/resolve/70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/ko_kr/audio/dev.tar.gz"
TAR_SHA = "496edcb5323e75b4a2830f5b5623684a0baf86d3728101853fd4fe503372157c"
CLIPS = {"male": ("dev/14210782776581992695.wav", "71962f6595f0e9f4fdffe13cf32915b9a4ae436b162beb38f3fc11aafe3750be"),
         "female": ("dev/11675359828477317375.wav", "fbcb8eb4659447878fe6c0838aa9c46c8c15afa0399592a63780bfe328f0b217")}


# CAM++ voice model (3D-Speaker), the app's own pin (DictationCanaryModels.speaker).
MODEL_SHA = "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b"


def pcm16(raw):
    """PCM16 bytes of a 16 kHz mono IEEE-float WAV (the data set's format)."""
    at, fmt, data = 12, None, None
    while at + 8 <= len(raw):
        tag, size = raw[at:at + 4], struct.unpack("<I", raw[at + 4:at + 8])[0]
        if tag == b"fmt ":
            fmt = struct.unpack("<HHI", raw[at + 8:at + 16])
        if tag == b"data":
            data = raw[at + 8:at + 8 + size]
        at += 8 + size + size % 2
    if fmt != (3, 1, 16000) or not data:
        raise RuntimeError("expected a 16 kHz mono float WAV")
    floats = array.array("f", data[:len(data) // 4 * 4])
    return array.array("h", (max(-32768, min(32767, int(v * 32767))) for v in floats)).tobytes()


def conversation(first, second):
    """Two voices one second apart in one clip, like people answering each other. Separate clips left more than four seconds of
    silence (injector start, lead and tail), so a phone that finished the first sentence quickly never had two rows to show.
    The injector takes at most 30 s with its own 3 s of silence."""
    return (first + bytes(32000) + second)[:27 * 32000]


def write_wav(path, pcm):
    with wave.open(str(path), "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(16000)
        out.writeframes(pcm)


def fetch(directory):
    directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as temp:
        archive = pathlib.Path(temp) / "dev.tar.gz"
        urllib.request.urlretrieve(TAR_URL, archive)
        if hashlib.sha256(archive.read_bytes()).hexdigest() != TAR_SHA:
            raise RuntimeError("speech archive digest differs")
        voices = {}
        with tarfile.open(archive) as tar:
            for name, (member, digest) in CLIPS.items():
                raw = tar.extractfile(member).read()
                if hashlib.sha256(raw).hexdigest() != digest:
                    raise RuntimeError("speech clip digest differs: " + name)
                voices[name] = pcm16(raw)
                print("%s clip: %.1f s" % (name, len(voices[name]) / 32000))
        write_wav(directory / "pair.wav", conversation(voices["male"], voices["female"]))
    print("fetched 2 clips")


def centre_of(xml, tag):
    """Centre of the first node whose test tag is `tag`, or None."""
    for node in ET.fromstring(xml).iter("node"):
        if node.get("resource-id", "").split("/")[-1] == tag:
            left, top, right, bottom = map(int, node.get("bounds").replace("][", ",").strip("[]").split(","))
            return (left + right) // 2, (top + bottom) // 2
    return None


def screen():
    poll.adb("shell", "uiautomator", "dump", "/sdcard/wk-ui.xml")
    return poll.adb("exec-out", "cat", "/sdcard/wk-ui.xml")


def open_records():
    def opened():
        xml = screen()
        if centre_of(xml, "dictation_records_back"):
            return True
        at = centre_of(xml, "home_dictation_open")
        if at:
            poll.adb("shell", "input", "tap", str(at[0]), str(at[1]))
        return False
    poll.wait("the records screen", 90, opened)


def nodes(xml):
    """(test tag, text, centre) of every node."""
    for node in ET.fromstring(xml).iter("node"):
        left, top, right, bottom = map(int, node.get("bounds").replace("][", ",").strip("[]").split(","))
        yield node.get("resource-id", "").split("/")[-1], node.get("text", ""), ((left + right) // 2, (top + bottom) // 2)


def find_text(part):
    """Centre and text of the first node containing `part`: first where Home opens (its dictation card may draw late), then
    scrolling down, then back up past the top."""
    def look():
        try:
            shown = list(nodes(screen()))
        except (ET.ParseError, subprocess.CalledProcessError, ValueError):
            return None, None, False
        for _, text, at in shown:
            if part in text:
                return at, text, True
        return None, None, any(tag == "home_dictation_card" for tag, _, _ in shown)
    deadline, seen = time.time() + 90, False
    while time.time() < deadline and not seen:
        at, text, seen = look()
        if at:
            return at, text
        time.sleep(3)
    for start, end, pages in ((1200, 500, 14), (500, 1200, 28)):
        for _ in range(pages):
            poll.adb("shell", "input", "swipe", "360", str(start), "360", str(end), "300")
            time.sleep(1)
            at, text, _ = look()
            if at:
                return at, text
    return None, None


def redacted(xml):
    """The same UI tree with every text reduced to its length."""
    tree = ET.fromstring(xml)
    for node in tree.iter("node"):
        for name in ("text", "content-desc"):
            if node.get(name):
                node.set(name, "len=%d" % len(node.get(name)))
    return ET.tostring(tree, encoding="unicode")


def evidence(out, name, words=False):
    """Screenshot, UI dump and the activity in front, for a failure. `words` keeps the dump's text (only before any speech)."""
    def keep(file, make):
        try:
            data = make()
            (out / f"{name}-{file}").write_bytes(data if isinstance(data, bytes) else data.encode("utf-8"))
        except Exception as error:  # evidence must not hide the failure it describes
            print("evidence %s not saved: %s" % (file, type(error).__name__))
    keep("screen.png", picture)
    keep("ui.xml", lambda: screen() if words else redacted(screen()))
    keep("activity.txt", lambda: "".join(line + "\n" for kind in ("activity", "window")
                                         for line in poll.adb("shell", "dumpsys", kind).splitlines()
                                         if "ResumedActivity" in line or "mCurrentFocus" in line))


def button(out):
    """With the word model present and no voice model: the download button's words, a tap, and the file's digest."""
    out.mkdir(parents=True, exist_ok=True)
    wanted = "화자 구분 모델 받기 (약 29MB)"  # only the missing speaker model is named and sized
    report, ok = [], False
    try:
        at, text = find_text("모델 받기 (약")
        if at is None:
            raise RuntimeError("no voice model button on screen")
        (out / "button.png").write_bytes(picture())
        report += ["button reads as expected: %s" % (text == wanted), "button text: " + text]
        for attempt in range(1, 4):
            poll.adb("shell", "input", "tap", str(at[0]), str(at[1]))
            deadline = time.time() + 420
            state = None
            while time.time() < deadline and state is None:
                time.sleep(5)
                shown = [t for _, t, _ in nodes(screen())]
                if any(t.endswith("화자 파일 확인됨 · 엔진 준비됨") for t in shown):
                    state = "ready"
                elif any(t.startswith(("모델을 확인하지 못했어요", "모델을 받지 못했어요")) for t in shown):
                    state = "failed"
            report.append(f"download attempt {attempt}: {state or 'timed out'}")
            if state == "ready" or attempt == 3:
                break
            time.sleep(30)
            at, _ = find_text("모델 받기 (약")
            if at is None:
                break
        digest = poll.adb("shell", "run-as", poll.APP, "sha256sum",
                          f"no_backup/offline-models/{MODEL_SHA}.model").split()[0]
        report.append("voice model sha256 on the phone matches the pin: %s (%s)" % (digest == MODEL_SHA, digest))
        ok = text == wanted and digest == MODEL_SHA
    except Exception as error:
        report.append("button step stopped: %s: %s" % (type(error).__name__, error))
    finally:
        if not ok:
            evidence(out, "button-failure", words=True)
    text_out = "\n".join(report + ["PASS" if ok else "FAIL: the app's own voice model download"]) + "\n"
    (out / "button.txt").write_text(text_out, encoding="utf-8")
    print(text_out)
    return 0 if ok else 1


def picture():
    return subprocess.run(["adb", "-s", poll.SERIAL, "exec-out", "screencap", "-p"], check=True,
                          stdout=subprocess.PIPE, timeout=60).stdout


def reduce(status):
    """The same moment without any recognized words."""
    lines = [{**{k: x.get(k) for k in ("speaker", "lane", "state", "utterance", "revision", "age_ms", "chars")},
              "words": None if x["text"] is None else len(x["text"].split())} for x in status["live_lines"]]
    return {"dictation_active": status["dictation_active"], "input_mode": status["input_mode"],
            "live_engine_loaded": status["live_engine_loaded"], "live_stream": status["live_stream"],
            "text_access": status["text_access"], "counters": status["counters"], "live_lines": lines}


def speaker_words(moment):
    total = {}
    for line in moment["live_lines"]:
        if line["speaker"] is not None:
            total[line["speaker"]] = total.get(line["speaker"], 0) + (line["words"] or 0)
    return total


def two_speaking(moment):
    """Two numbered speakers with several words each, one of them still being spoken."""
    words = speaker_words(moment)
    return len(words) >= 2 and all(n >= 3 for n in words.values()) and any(
        x["state"] == "live" and x["speaker"] is not None for x in moment["live_lines"])


def both_rows(before, rows, after):
    """True when the screen shows two different numbered speaker labels and either status, the one that chose the picture
    or the one read after it, has two speakers with one still being spoken. The dump is taken about 3 s after the status
    that chose the moment, so judging the picture by that one status alone turned a fast sentence into a false red. A failed
    dump (None) is False."""
    if rows is None:
        return False
    names = {t for t in rows["labels"] if re.fullmatch(r"화자 \d+", t)}
    return len(names) == 2 and (two_speaking(before) or two_speaking(after))


def finals_of(moment):
    """The two final-sentence counters of one status: (finals, finals_from_live_words)."""
    counters = moment.get("counters") or {}
    return counters.get("finals", 0), counters.get("finals_from_live_words", 0)


def picture_passes(failed, labelled, watch):
    """The picture part of one theme: nothing failed to inject, and either two numbered rows were seen together on screen, or
    both speakers spoke and no numbered row left the list before its sentence became final."""
    return not failed and bool(labelled or (watch.spoken >= {1, 2} and not watch.lost))


class RowWatch:
    """Fed every polled status in time order: the moment at the top of the loop, then the status after each picture.
    `spoken` holds the speaker numbers seen on a live line of three words or more. `lost` counts numbered lines that were listed
    in one status and gone from the next, minus the larger rise of finals or finals_from_live_words between them (a final
    explains one vanished row). A line without a speaker number is never counted."""

    def __init__(self):
        self.spoken, self.lost, self.previous = set(), 0, None

    def see(self, moment):
        for line in moment["live_lines"]:
            if line["speaker"] is not None and line["state"] == "live" and (line["words"] or 0) >= 3:
                self.spoken.add(line["speaker"])
        if self.previous is not None:
            listed = {line["utterance"] for line in moment["live_lines"]}
            gone = sum(line["speaker"] is not None and line["utterance"] not in listed for line in self.previous["live_lines"])
            rose = max(0, *(now - before for before, now in zip(finals_of(self.previous), finals_of(moment))))
            self.lost += max(0, gone - rose)
        self.previous = moment


def saved_labels(shown):
    """The fixed speaker words that begin the saved lines: "화자 N" or "익명". The live rows' labels carry their own tag."""
    return [m.group(1) for tag, t, _ in shown if tag != "local_dictation_live_speaker_label"
            for m in [re.match(r"(화자 \d+|익명) : ", t)] if m]


def sound_codes(shown):
    """How many rows end with a sound code, alone or after the state word: only the row being spoken may."""
    return sum(bool(re.search(r"[( ]=[A-Za-z0-9+/_-]+\)$", t)) for _, t, _ in shown)


def seen_rows():
    """Speaker labels on screen now (fixed words only) and whether a sound code is shown."""
    try:
        shown = list(nodes(screen()))
    except (ET.ParseError, subprocess.CalledProcessError, ValueError):
        return None
    return {"saved": saved_labels(shown), "labels": [t.strip(" :=") for tag, t, _ in shown if tag == "local_dictation_live_speaker_label"],
            "sound_codes": sound_codes(shown)}


def shoot(discovery, wavs, out, theme):
    out.mkdir(parents=True, exist_ok=True)
    try:
        return two_voices(discovery, wavs, out, theme)
    except Exception:
        evidence(out, f"{theme}-voices-failure")
        raise


def two_voices(discovery, wavs, out, only):
    """One theme per app start. A row leaves the live list when its final sentence is ready; while the sentence model is still
    loading, both rows stay long enough for a picture. In a second round without a restart that depended on how fast the
    machine was."""
    mcp = poll.wait("MCP server", 120, lambda: poll.Mcp(os.environ["TOKEN"]))
    mcp.call("wkappbot_cli", {"args": "skill search check phone dictation status"})

    def ready():
        s = mcp.status()
        return s["dictation_active"] and s["live_engine_loaded"]
    poll.wait("active dictation", 600, ready)
    report, bad = [], []
    for theme, night in ((only, {"light": "no", "dark": "yes"}[only]),):
        poll.adb("shell", "cmd", "uimode", "night", night)
        time.sleep(3)
        open_records()
        failed = []
        watch = RowWatch()

        def play():
            for name in ("pair", "pair"):
                done = subprocess.run([sys.executable, str(poll.INJECT), "--serial", poll.SERIAL, "--discovery", str(discovery),
                                       "--case", "wav", "--wav", str(wavs / f"{name}.wav")], stdout=subprocess.DEVNULL,
                                      stderr=subprocess.DEVNULL, timeout=300).returncode
                if done:
                    failed.append(name)
        player = threading.Thread(target=play, daemon=True)
        player.start()
        taken = {"two": 0, "other": 0}  # each kind waits on its own, so an "other" picture never hides a "two" moment
        speakers, most, finished, last, crowded, codes, labelled = set(), 0, None, {"two": 0.0, "other": 0.0}, 0, 0, 0
        while True:
            moment = reduce(mcp.status())
            watch.see(moment)
            words = speaker_words(moment)
            speakers.update(words)
            most = max(most, len(words))
            kind = "two" if two_speaking(moment) else "other" if len(moment["live_lines"]) >= 2 else None
            if kind and taken[kind] < (6 if kind == "two" else 4) and time.time() - last[kind] > 3:
                png = picture()
                rows = seen_rows()
                after = reduce(mcp.status())
                watch.see(after)
                taken[kind] += 1
                last[kind] = time.time()
                base = f"{theme}-{kind}-{taken[kind]:02d}"
                (out / f"{base}.png").write_bytes(png)
                (out / f"{base}.json").write_text(json.dumps({"status_before_picture": moment, "screen_after_picture": rows,
                                                              "status_after": after}, indent=1), encoding="utf-8")
                # One row per sentence: a speaker who talks again has a second row, so both_rows counts names, not rows.
                labelled += both_rows(moment, rows, after)
                if rows:
                    crowded += rows["sound_codes"] > 1
                    codes += rows["sound_codes"] > 0
            if not player.is_alive():
                finished = finished or time.time()
                if time.time() - finished > 60:
                    break
            time.sleep(0.4)
        (out / f"{theme}-saved.png").write_bytes(picture())
        rows = poll.wait("the saved lines", 30, seen_rows)
        saved = {n: rows["saved"].count(n) for n in sorted(set(rows["saved"]))}
        report.append(f"{theme}: saved lines on screen by speaker {saved}")
        if not {"화자 1", "화자 2"} <= set(saved):
            bad.append(theme + ": the saved lines do not name both speakers")
        report.append(f"{theme}: pictures with two speakers speaking {taken['two']} (screen showed two numbered speaker rows with two "
                      f"speaking in the status before or after the picture: {labelled}), other {taken['other']}, "
                      f"speaker numbers {sorted(speakers)}, most at once {most}, "
                      f"screens with a sound code {codes}, screens with it on two rows {crowded}")
        report.append(f"THEME: {theme}: spoken {sorted(watch.spoken)}, rows lost without a final {watch.lost}, "
                      f"rows seen together {'yes' if labelled else 'no'}")
        if not picture_passes(failed, labelled, watch):
            bad.append(theme + ": no picture of two speaker rows, and a speaker was never seen live or a row went without its final sentence")
        if crowded or len(speakers) != 2:
            bad.append(theme + ": not two speakers, or a finished row still drawn as spoken")
    poll.adb("shell", "cmd", "uimode", "night", "no")
    text = "\n".join(report + (["FAIL: " + b for b in bad] or ["PASS"])) + "\n"
    with (out / "report.txt").open("a", encoding="utf-8") as file:
        file.write(text)
    print(text)
    return 1 if bad else 0


def self_test():
    floats = array.array("f", [0.0, 0.5, -2.0]).tobytes()
    head = b"fmt " + struct.pack("<IHHIIHH", 16, 3, 1, 16000, 64000, 4, 32)
    raw = b"RIFF" + bytes(4) + b"WAVE" + head + b"data" + struct.pack("<I", len(floats)) + floats
    xml = '<hierarchy><node resource-id="a:id/home_dictation_open" bounds="[0,10][20,30]"/></hierarchy>'
    checks = [("float audio becomes clipped PCM16", array.array("h", pcm16(raw)).tolist() == [0, 16383, -32768]),
              ("the second voice starts one second after the first, within the injector's limit",
               conversation(b"\1" * 64000, b"\2" * 64000) == b"\1" * 64000 + bytes(32000) + b"\2" * 64000
               and len(conversation(bytes(20 * 32000), bytes(20 * 32000))) == 27 * 32000),
              ("a tagged node gives its centre", centre_of(xml, "home_dictation_open") == (10, 20)),
              ("a missing node gives nothing", centre_of(xml, "dictation_records_back") is None),
              ("two speakers with several words, one speaking, qualify",
               two_speaking({"live_lines": [{"speaker": 1, "words": 5, "state": "correcting"}, {"speaker": 2, "words": 3, "state": "live"}]})
               and not two_speaking({"live_lines": [{"speaker": 1, "words": 5, "state": "live"}]})),
              ("a saved line gives its speaker, a live label and a sentence do not",
               saved_labels([("", "화자 2 : ", 0), ("", "익명 : ", 0), ("local_dictation_live_speaker_label", "화자 1 : ", 0),
                             ("", "화자 확인 중 : ", 0), ("", "낱말", 0)]) == ["화자 2", "익명"]),
              ("a sound code counts alone and after the state word, a finished row does not",
               sound_codes([("", "낱말 (미확정 =AxQ)", 0), ("", "(=AQ)", 0), ("", "낱말 (미확정)", 0), ("", "a=b", 0)]) == 2),
              ("a written moment holds no words", "낱말" not in json.dumps(reduce({"dictation_active": True, "input_mode": "mono",
               "live_engine_loaded": True, "live_stream": {}, "text_access": "granted", "counters": {},
               "live_lines": [{"text": "낱말 둘", "chars": 4}]}), ensure_ascii=False)),
              ("a redacted dump holds no words", "낱말" not in redacted('<h><node text="낱말" content-desc="낱말"/></h>')),
              ("two clips, both pinned", len(CLIPS) == 2 and all(len(d) == 64 for _, d in CLIPS.values()) and len(TAR_SHA) == 64),
              ("the failed light moment, one name on screen, is not both rows",
               both_rows({"live_lines": [{"speaker": 1, "state": "correcting", "words": 9}, {"speaker": 2, "state": "live", "words": 9}]},
                         {"labels": ["화자 2"]},
                         {"live_lines": [{"speaker": 2, "state": "correcting", "words": 10}]}) is False),
              ("two names on screen, the status before the picture has two speakers with one live, is both rows",
               both_rows({"live_lines": [{"speaker": 1, "state": "correcting", "words": 9}, {"speaker": None, "state": "live", "words": 2}]},
                         {"labels": ["화자 1", "화자 2"]},
                         {"live_lines": [{"speaker": 1, "state": "correcting", "words": 9}, {"speaker": 2, "state": "live", "words": 7}]}) is True),
              ("two names on screen, no live named speaker in either status, is not both rows",
               both_rows({"live_lines": [{"speaker": 1, "state": "correcting", "words": 5}, {"speaker": 2, "state": "correcting", "words": 3}]},
                         {"labels": ["화자 1", "화자 2"]},
                         {"live_lines": [{"speaker": None, "state": "live", "words": 2}, {"speaker": 2, "state": "correcting", "words": 3}]}) is False),
              ("a missing dump is not both rows",
               both_rows({"live_lines": [{"speaker": 1, "state": "correcting", "words": 9}, {"speaker": 2, "state": "live", "words": 9}]},
                         None,
                         {"live_lines": [{"speaker": 2, "state": "correcting", "words": 10}]}) is False)]
    def moment_of(lines, finals=0):
        return {"live_lines": [{"speaker": s, "state": st, "utterance": u, "words": w} for s, st, u, w in lines],
                "counters": {"finals": finals, "finals_from_live_words": 0}}

    def watched(*moments):
        watch = RowWatch()
        for moment in moments:
            watch.see(moment)
        return watch
    two_live = [(1, "live", 101, 4), (2, "live", 102, 4)]
    vanish = watched(moment_of(two_live), moment_of([(2, "live", 102, 5)]))
    lost_for_final = watched(moment_of(two_live), moment_of([], finals=1))
    checks += [
        ("both speakers spoke, no overlap, no row lost: the picture passes",
         picture_passes(False, 0, watched(moment_of(two_live), moment_of([(1, "live", 101, 5), (2, "live", 102, 6)]))) is True),
        ("only one speaker spoke, no overlap: the picture fails",
         picture_passes(False, 0, watched(moment_of([(1, "live", 101, 5), (2, "correcting", 102, 5)]))) is False),
        ("a numbered row vanishes while the counters stand still: lost 1, fails without overlap",
         vanish.lost == 1 and picture_passes(False, 0, vanish) is False),
        ("two rows vanish while finals rises by one: lost 1", lost_for_final.lost == 1),
        ("a line without a speaker number that vanishes is not counted",
         watched(moment_of([(None, "live", 103, 4), (1, "live", 101, 4)]), moment_of([(1, "live", 101, 4)])).lost == 0)]
    for name, ok in checks:
        print(("ok   " if ok else "FAIL ") + name)
    return 0 if all(ok for _, ok in checks) else 1


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.exit(self_test())
    if sys.argv[1] == "fetch":
        sys.exit(fetch(pathlib.Path(sys.argv[2])))
    if sys.argv[1] == "button":
        sys.exit(button(pathlib.Path(sys.argv[2])))
    if sys.argv[1] == "shoot":
        sys.exit(shoot(*map(pathlib.Path, sys.argv[2:5]), sys.argv[5]))
    sys.exit("usage: voices.py [fetch DIR | button OUTDIR | shoot DISCOVERY WAVDIR OUTDIR light|dark]")
