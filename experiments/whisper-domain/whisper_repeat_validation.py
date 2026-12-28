"""Fixed independent-corpus repetition penalty validation, read-only public fixtures."""
import argparse
import csv
import json
import time
import wave
from collections import Counter
from pathlib import Path

import numpy as np

from independent_whisper_eval import MODEL_FILES, MODEL_REV, sha, words
from whisper_error_decomposition import error_counts, repeated_ngrams

SOURCE_REV = "1aa347ee84acd5f8c83e8d0e23532c2e170062b6"
META_SHA = "0412d8c57f46e834c3ab83895a9c26c101e1fb2ec51cb9ce426b7cc1d2672488"
FIXTURE_SHA = "055afc16794cca2bcb1bec38a102eafbe3ba3740fc9fad4f456d2e4c3f8138f2"


def repeated_reference_matches(ref, hyp, n=5):
    """Count reference repeat occurrences present in hypothesis, irrespective of position."""
    def count(x):
        return Counter(tuple(x[i:i+n]) for i in range(len(x)-n+1))
    r, h = count(ref), count(hyp)
    return sum(min(max(v-1, 0), max(h[k]-1, 0)) for k, v in r.items())


def run(root, model_dir, fixture_file):
    from faster_whisper import WhisperModel, __version__
    import ctranslate2
    if sha(fixture_file) != FIXTURE_SHA:
        raise ValueError("fixture inventory mismatch")
    meta = root / "metadata.csv"
    if sha(meta) != META_SHA:
        raise ValueError("metadata mismatch")
    with meta.open() as f:
        metadata = {row["file_name"]: row for row in csv.DictReader(f)}
    fixtures = json.loads(fixture_file.read_text())
    for name, digest in MODEL_FILES.items():
        if sha(model_dir/name) != digest:
            raise ValueError("model asset mismatch")
    for x in fixtures:
        m = metadata[x["path"]]
        if m["set"] != x["set"] or m["condition"] not in ("quiet", "whispered", "no speech"):
            raise ValueError("fixture scope mismatch")
        if sha(root/x["path"]) != x["sha256"]:
            raise ValueError("audio hash mismatch")
    model = WhisperModel(str(model_dir), device="cpu", compute_type="int8",
                         cpu_threads=2, num_workers=1, local_files_only=True)
    rows = []
    for item in fixtures:
        with wave.open(str(root/item["path"]), "rb") as w:
            if (w.getframerate(), w.getnchannels(), w.getsampwidth()) != (16000, 1, 2):
                raise ValueError("audio format")
            x = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype("float32")/32768
        m = metadata[item["path"]]
        ref = words(m["script"]) if m["set"] != "nonspeech" else []
        for penalty in (1.0, 1.1):
            start = time.monotonic()
            seg, _ = model.transcribe(x, language="en", beam_size=5, temperature=0,
                                      vad_filter=False, condition_on_previous_text=False,
                                      repetition_penalty=penalty, no_repeat_ngram_size=0)
            hyp = words(" ".join(s.text for s in seg))
            v = dict(ordinal=item["ordinal"], set=item["set"],
                     reference_words=len(ref), repetition_penalty=penalty,
                     reference_repeat_5grams=repeated_ngrams(ref),
                     hypothesis_repeat_5grams=repeated_ngrams(hyp),
                     reference_repeat_5grams_matched=repeated_reference_matches(ref,hyp),
                     elapsed_s=round(time.monotonic()-start,3), **error_counts(ref,hyp))
            rows.append(v)
            print(json.dumps(v),flush=True)
    return dict(source_revision=SOURCE_REV, metadata_sha256=META_SHA,
                fixture_sha256=FIXTURE_SHA, model_revision=MODEL_REV,
                model_sha256=MODEL_FILES, engine=__version__,
                ctranslate2=ctranslate2.__version__,
                scope="secondary independent reporter corpus relative to level study; 8 other whisper fixtures, one normal scripted repeat, 10 dataset nonspeech controls; no independent verbatim adjudication or Korean/Fold5 claim; no transcript/audio included",
                rows=rows)


if __name__ == "__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--model", type=Path, required=True)
    p.add_argument("--fixtures", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    a=p.parse_args()
    a.output.write_text(json.dumps(run(a.root,a.model,a.fixtures),indent=2)+"\n")
