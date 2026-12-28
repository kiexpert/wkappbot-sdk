"""Post-hoc paired decoder diagnostics; fixed public quiet speech, never product defaults."""
import argparse
import json
import math
import time
import wave
from collections import Counter
from pathlib import Path

import numpy as np
from independent_whisper_eval import FIXTURES, MODEL_FILES, REFS, SOURCE_REV, SOURCE_REFS, MODEL_REV, sha, words, edit

# Predeclared: all 5 files baseline/6 dB/5-token no-repeat; clip 3 additional 1/2/3 dB
# and separate 1.1 repetition penalty. 0 dB means identical samples.
BASE_CASES = ((0, 0, 1.0), (6, 0, 1.0), (0, 5, 1.0))
FOCUS_CASES = ((1, 0, 1.0), (2, 0, 1.0), (3, 0, 1.0), (0, 0, 1.1))


def error_counts(ref, hyp):
    """Levenshtein minimum edits; tie priority match/substitution, deletion, insertion."""
    n, m = len(ref), len(hyp)
    dp = [[0] * (m + 1) for _ in range(n + 1)]
    dp[0] = list(range(m + 1))
    for i in range(1, n + 1):
        dp[i][0] = i
        for j in range(1, m + 1):
            dp[i][j] = min(dp[i-1][j-1] + (ref[i-1] != hyp[j-1]),
                           dp[i-1][j] + 1, dp[i][j-1] + 1)
    i, j = n, m
    s = d = ins = 0
    while i or j:
        if i and j and dp[i][j] == dp[i-1][j-1] + (ref[i-1] != hyp[j-1]):
            s += ref[i-1] != hyp[j-1]
            i -= 1; j -= 1
        elif i and dp[i][j] == dp[i-1][j] + 1:
            d += 1; i -= 1
        else:
            ins += 1; j -= 1
    assert s + d + ins == dp[n][m] == edit(ref, hyp)
    assert m == n - d + ins
    return dict(substitutions=s, deletions=d, insertions=ins,
                word_edits=dp[n][m], recognized_words=m)


def repeated_ngrams(tokens, n=5):
    """Repeated word n-gram occurrences, not a count of proven hallucinations."""
    c = Counter(tuple(tokens[i:i+n]) for i in range(len(tokens)-n+1))
    return sum(max(count-1, 0) for count in c.values())


def gain_for(x, db):
    rms = float(np.sqrt(np.mean(x*x)))
    peak = float(np.max(np.abs(x)))
    if not rms or not peak:
        return 1.0
    return max(1.0, min(10**(db/20), 10**(-23/20)/rms, 10**(-1/20)/peak))


def run(root, model_dir):
    from faster_whisper import WhisperModel, __version__
    import ctranslate2
    for name, digest in MODEL_FILES.items():
        if sha(model_dir/name) != digest:
            raise ValueError("model asset hash mismatch")
    refs = {}
    for label, digest in REFS.items():
        path = root / ("sample_01_technology.txt" if label == "technology" else "sample_02_nature.txt")
        if sha(path) != digest:
            raise ValueError("reference hash mismatch")
        refs[label] = words(path.read_text())
    for name, _, _, _, digest in FIXTURES:
        if sha(root/(name+".wav")) != digest:
            raise ValueError("audio hash mismatch")
    model = WhisperModel(str(model_dir), device="cpu", compute_type="int8",
                         cpu_threads=2, num_workers=1, local_files_only=True)
    rows = []
    for ordinal, (name, label, style, _, _) in enumerate(FIXTURES, 1):
        with wave.open(str(root/(name+".wav")), "rb") as w:
            if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (16000, 1, 2):
                raise ValueError("format mismatch")
            x = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype("float32") / 32768
        ref = refs[label]
        for gain_db, ngram, penalty in BASE_CASES + (FOCUS_CASES if ordinal == 3 else ()):
            gain = gain_for(x, gain_db)
            t = time.monotonic()
            seg, _ = model.transcribe(x*gain, language="en", beam_size=5,
                                      temperature=0, vad_filter=False,
                                      condition_on_previous_text=False,
                                      no_repeat_ngram_size=ngram,
                                      repetition_penalty=penalty)
            hyp = words(" ".join(segment.text for segment in seg))
            row = dict(ordinal=ordinal, style=style, reference_words=len(ref),
                       requested_db=gain_db, applied_db=round(20*math.log10(gain), 4),
                       no_repeat_ngram_size=ngram, repetition_penalty=penalty,
                       reference_repeat_5grams=repeated_ngrams(ref),
                       hypothesis_repeat_5grams=repeated_ngrams(hyp),
                       elapsed_s=round(time.monotonic()-t, 3), **error_counts(ref, hyp))
            rows.append(row)
            print(json.dumps(row), flush=True)
    return dict(scope="same-corpus post-hoc diagnostic; no human Korean or phone proof; no audio or transcripts persisted",
                engine=__version__, ctranslate2=ctranslate2.__version__,
                source_revision=SOURCE_REV, reference_repo_revision=SOURCE_REFS,
                model_revision=MODEL_REV, reference_sha256=REFS, model_sha256=MODEL_FILES,
                tie_rule="match/substitution then deletion then insertion",
                rows=rows)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--model", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    a = p.parse_args()
    a.output.write_text(json.dumps(run(a.root, a.model), indent=2)+"\n")
