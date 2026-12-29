"""Offline tests for the unchanged two-voice proof helpers."""
import array, json, struct


def run(v):
    pcm16, conversation, centre_of, two_speaking = v.pcm16, v.conversation, v.centre_of, v.two_speaking
    saved_labels, sound_codes, reduce, redacted = v.saved_labels, v.sound_codes, v.reduce, v.redacted
    CLIPS, TAR_SHA, both_rows, RowWatch, picture_passes = v.CLIPS, v.TAR_SHA, v.both_rows, v.RowWatch, v.picture_passes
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

