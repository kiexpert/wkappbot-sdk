#!/usr/bin/env python3
"""Validate the committed WK Shorthand NDJSON pipe fixtures (schema v1).

Stdlib only. Run with no arguments from anywhere:

    python3 experiments/wk-shorthand-cpp/tools/check_pipe_fixtures.py

It re-checks every tests/fixtures/pipe_*.ndjson row against the eight-key
live-row contract (the same contract ShorthandPipeAdapter.kt and
tests/test_pipe_contract.cpp enforce) and prints a one-line summary.
Exit 0 = all fixtures valid.
"""
import json
import math
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
FIXTURES = HERE.parent / "tests" / "fixtures"

KEYS = ["seq", "ts_ms", "source", "kind", "track_id", "echo_suppressed", "tempo_delta", "status"]
KINDS = {"syllable", "rejected", "echo_suppressed", "tempo_hint"}
STATUS = {"active", "ignored", "ended"}
SOURCE_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
TRACK_RE = re.compile(r"^[A-Za-z0-9:._-]{1,64}$")

# Expected kind/status counts recorded when the fixtures were generated from the
# synthetic PCM samples (lattice5_echo_on).
EXPECTED = {
    "pipe_train_clean.ndjson": {("syllable", "active"): 24, ("syllable", "ended"): 1},
    "pipe_vowel_a170.ndjson": {("syllable", "active"): 1, ("rejected", "ignored"): 11, ("syllable", "ended"): 1},
    "pipe_train_tau140.ndjson": {("syllable", "active"): 24, ("echo_suppressed", "ignored"): 17,
                                 ("tempo_hint", "active"): 2, ("syllable", "ended"): 1},
}


def check_row(row, prev_seq, prev_ts):
    errs = []
    if list(row.keys()) != KEYS:
        errs.append("key set/order differs from the eight-key schema")
        return errs, prev_seq, prev_ts
    seq, ts = row["seq"], row["ts_ms"]
    if not isinstance(seq, int) or isinstance(seq, bool) or seq != prev_seq + 1:
        errs.append("seq must be %d, got %r" % (prev_seq + 1, seq))
    if not isinstance(ts, int) or isinstance(ts, bool) or ts < prev_ts:
        errs.append("ts_ms must be non-decreasing, got %r after %r" % (ts, prev_ts))
    source = row["source"]
    if not isinstance(source, str) or not SOURCE_RE.match(source):
        errs.append("bad source %r" % (source,))
    kind, status = row["kind"], row["status"]
    if kind not in KINDS:
        errs.append("bad kind %r" % (kind,))
    if status not in STATUS:
        errs.append("bad status %r" % (status,))
    track = row["track_id"]
    if track is not None and (not isinstance(track, str) or not TRACK_RE.match(track)):
        errs.append("bad track_id %r" % (track,))
    echo = row["echo_suppressed"]
    if not isinstance(echo, bool) or echo != (kind == "echo_suppressed"):
        errs.append("echo_suppressed must be true only for kind echo_suppressed")
    delta = row["tempo_delta"]
    if not isinstance(delta, (int, float)) or isinstance(delta, bool) or not math.isfinite(delta):
        errs.append("bad tempo_delta %r" % (delta,))
    elif kind == "tempo_hint":
        if delta == 0:
            errs.append("tempo_hint needs a non-zero tempo_delta")
        if track is not None or status != "active":
            errs.append("tempo_hint is trackless and active")
    else:
        if delta != 0:
            errs.append("tempo_delta must be 0 for %s" % kind)
    if kind == "syllable":
        if status not in ("active", "ended") or track is None:
            errs.append("syllable is active/ended and carries a track_id")
    if kind == "rejected" and (status != "ignored" or track is None):
        errs.append("rejected is ignored and carries a track_id")
    if kind == "echo_suppressed" and status != "ignored":
        errs.append("echo_suppressed is ignored")
    raw = json.dumps(row, ensure_ascii=False)
    for forbidden in ("/", "\\", "@", ".raw", ".wav"):
        if forbidden in raw:
            errs.append("forbidden text %r in row" % forbidden)
    if not all(ord(c) < 127 for c in raw):
        errs.append("non-ASCII character in row")
    return errs, seq, ts


def check_file(path):
    errors = []
    counts = {}
    seq, ts = -1, 0
    lines = [l for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]
    for n, line in enumerate(lines):
        try:
            row = json.loads(line, object_pairs_hook=dict)
        except Exception as exc:  # noqa: BLE001 - report any parse failure
            errors.append("line %d: invalid JSON (%s)" % (n + 1, exc))
            continue
        row_errors, seq, ts = check_row(row, seq, ts)
        for e in row_errors:
            errors.append("line %d: %s" % (n + 1, e))
        key = (row.get("kind"), row.get("status"))
        counts[key] = counts.get(key, 0) + 1
    expected = EXPECTED.get(path.name)
    if expected is not None and counts != expected:
        errors.append("kind/status counts %r differ from expected %r" % (counts, expected))
    return len(lines), counts, errors


def main():
    if not FIXTURES.is_dir():
        print("check_pipe_fixtures: fixtures folder missing: %s" % FIXTURES)
        return 1
    files = sorted(FIXTURES.glob("pipe_*.ndjson"))
    if not files:
        print("check_pipe_fixtures: no pipe_*.ndjson fixtures in %s" % FIXTURES)
        return 1
    total_rows = 0
    total_errors = 0
    for f in files:
        rows, counts, errors = check_file(f)
        total_rows += rows
        total_errors += len(errors)
        status = "PASS" if not errors else "FAIL"
        print("%s %-26s rows=%3d %s" % (status, f.name, rows, dict(sorted(counts.items()))))
        for e in errors:
            print("  " + e)
    print("check_pipe_fixtures: files=%d rows=%d errors=%d -> %s" % (
        len(files), total_rows, total_errors, "PASS" if total_errors == 0 else "FAIL"))
    return 0 if total_errors == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
