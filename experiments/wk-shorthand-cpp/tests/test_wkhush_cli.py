#!/usr/bin/env python3
"""Contract tests for the wkhush CLI (--shorthand --jsonl --fingerprints --phase0 --hint-calib --speak).

Run from anywhere:  python3 tests/test_wkhush_cli.py
The binary is built by build.sh next to this file's parent directory.  When it
is not built (for example a CI runner without a C++ compiler) the script prints
a skip line and exits 0, so a no-argument run is always safe.

Checks:
  - --shorthand --jsonl base rows: exact 8-key schema, <= 158 B, ASCII, seq/ts order
  - --fingerprints: 8 base keys unchanged + 12 appended scalar fingerprint keys
  - --hint-calib: opt-in speaker_hint bc2 grid recalibration (default OFF, changes speaker_hint only)
  - default text mode: plain one-line-per-event shorthand record (no JSON, no ANSI)
  - --speak: default OFF; only when given it writes WKHUSH_SPEAK lines to stderr
    while stdout (text or JSONL) stays byte-identical
  - SIGINT ends a loop stream cleanly with the terminal "ended" row
  - parse errors are fail-closed (exit 2, nothing on stdout)
  - --token-spec: offline wk_token_spec.hpp utility (summary self-check, Rank15
    word decode, ortho 5-bit pack, tier weight / hit helpers) with fail-closed errors
  - WAV (mono/stereo 16 kHz PCM16) and stdin raw PCM input

On Windows the CLI switches stdin/stdout to binary mode (_O_BINARY); the stdin
raw-PCM check below is what catches CRT text-mode translation (CRLF / Ctrl-Z).
The SIGINT check is posix-only and skipped on Windows.
"""
import json
import math
import os
import random
import re
import signal
import struct
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
BIN = os.path.join(ROOT, "wkhush.exe" if os.name == "nt" else "wkhush")

BASE_KEYS = ["seq", "ts_ms", "source", "kind", "track_id", "echo_suppressed", "tempo_delta", "status"]
FP_KEYS = ["speaker_hint", "rhythm_hz", "noise_mask", "echo_parent",
           "bc1", "bc2", "bc3", "bc4", "bc5", "bc6", "vtl_est", "rps_delta"]
SELF_KEYS = ["self_suppressed", "self_lag_ms", "self_sim", "self_ref"]
PHASE0_KEYS = ["t0_ms", "ipc", "mixed_guard", "aligned_residual"]

checks = 0
failed = 0


def check(ok, what):
    global checks, failed
    checks += 1
    if not ok:
        failed += 1
        print("  FAIL: %s" % what)


def run(args, **kw):
    kw.setdefault("capture_output", True)
    kw.setdefault("text", True)
    kw.setdefault("encoding", "utf-8")  # the program writes UTF-8; Windows would otherwise decode as cp1252
    return subprocess.run([BIN] + args, **kw)


def run_bytes(args, **kw):
    kw.setdefault("capture_output", True)
    return subprocess.run([BIN] + args, **kw)


def lines_of(text):
    return text.splitlines()


def check_base_rows(rows, expect_ended=1):
    check(len(rows) > 0, "base run emits rows")
    violations = 0
    for i, line in enumerate(rows):
        try:
            row = json.loads(line)
        except Exception:
            violations += 1
            continue
        if list(row.keys()) != BASE_KEYS:
            violations += 1
        if len(line) + 1 > 158:  # + trailing newline
            violations += 1
        if any(ord(c) >= 0x7F or c == "\x1b" for c in line):
            violations += 1
        if any(t in line for t in ("/", "\\", "@", ".raw", ".wav")):
            violations += 1
        if row.get("seq") != i:
            violations += 1
        if row.get("source") != "wk-shorthand":
            violations += 1
    check(violations == 0, "every base row is the exact 8-key schema (<= 158 B, ASCII, seq 0..n-1)")
    parsed = [json.loads(l) for l in rows]
    for a, b in zip(parsed, parsed[1:]):
        check(b["ts_ms"] >= a["ts_ms"], "ts_ms is monotonic")
    check(parsed[-1]["status"] == "ended", "last row is the terminal ended row")
    check(sum(1 for r in parsed if r["status"] == "ended") == expect_ended, "one ended row")
    return parsed


def test_version_help():
    print("== version/help")
    r = run(["--version"])
    check(r.returncode == 0 and r.stdout.startswith("wkhush ") and "ABI 4" in r.stdout, "--version prints the CLI/ABI")
    r = run(["--help"])
    check(r.returncode == 0 and "--shorthand" in r.stdout and "--fingerprints" in r.stdout
          and "--phase0" in r.stdout and "--tempo-adapt" in r.stdout
          and "--hint-calib" in r.stdout and "--token-spec" in r.stdout, "--help prints the usage")


def _drop7_ref(word):
    """Independent B2_drop7_rank reference: left-pack the non-zero 3-bit slots."""
    slots = [(word >> (12 - 3 * k)) & 7 for k in range(5)]
    bands = [b for b in slots if b != 0] + [0] * (5 - sum(1 for b in slots if b != 0))
    out = 0
    for b in bands:
        out = (out << 3) | b
    return out


def test_token_spec():
    print("== --token-spec (wk_token_spec.hpp offline utility)")
    r = run(["--token-spec"])
    check(r.returncode == 0, "--token-spec summary exits 0")
    lines = dict(l.split(": ", 1) for l in lines_of(r.stdout) if ": " in l)
    check(lines.get("selfcheck") == "ok", "summary self-check passes")
    check(lines.get("token-spec") == "base_bits=15 base_mask=0x7fff resonance_bit=0x8000",
          "summary reports the Rank15 word layout")
    check(lines.get("drop7") == "entries=32768 sample_029c=0x14e0 sample_8000=0x8000",
          "summary reports the B2_drop7_rank LUT and bit-15 preservation")
    check(lines.get("ortho") == 'layout="cc h vv" pack_3_1_2=0x1e', "summary reports the ortho 5-bit token")
    check(lines.get("tier") == "official_verified=3 local_corrected=2 local_asr=1 exp_sandbox=0",
          "summary reports the three-tier weights")
    check(lines.get("hits") == "total_max=0x1fffffffe promoted_exp_sandbox_42=0",
          "summary reports the hit helpers")
    check(r.stderr == "", "summary writes nothing on stderr")

    # Decode a word: fixed goldens first, then an independent check over boundaries
    # and a deterministic spread of 32,768-range words.
    def decode(arg):
        rr = run(["--token-spec", arg])
        check(rr.returncode == 0, "decode %s exits 0" % arg)
        return rr.stdout.strip()

    check(decode("0x8001") == "token: word=0x8001 base15=0x0001 resonance=1 drop7=0x9000 drop7_base=0x1000",
          "decode 0x8001 (resonance word keeps bit 15)")
    check(decode("0x029c") == "token: word=0x029c base15=0x029c resonance=0 drop7=0x14e0 drop7_base=0x14e0",
          "decode 0x029c (B2_drop7_rank golden)")
    check(decode("0x8000") == "token: word=0x8000 base15=0x0000 resonance=1 drop7=0x8000 drop7_base=0x0000",
          "decode 0x8000 (zero base, resonance flag)")
    check(decode("32769") == decode("0x8001"), "decimal word equals hex word")
    check(decode("-32767") == decode("0x8001"), "int16 negative word equals its unsigned bits")
    check(decode("-1") == decode("0xffff"), "int16 -1 is 0xFFFF")

    x = 0x1234567
    words = [0, 1, 7, 8, 0x00FF, 0x0FFF, 0x7FFF, 0x8000, 0x8001, 0xFFFF]
    for _ in range(22):
        x = (x * 1103515245 + 12345) & 0x7FFFFFFF
        words.append(x & 0xFFFF)
    ref_ok = True
    for w in words:
        base = w & 0x7FFF
        res = (w >> 15) & 1
        dropped = _drop7_ref(base)
        want = "token: word=0x%04x base15=0x%04x resonance=%d drop7=0x%04x drop7_base=0x%04x" % (
            w, base, res, dropped | (res << 15), dropped)
        if decode("0x%04x" % w) != want:
            ref_ok = False
            print("    want %s" % want)
    check(ref_ok, "decode matches the independent drop7 reference (32 words)")

    # ortho 5-bit token "cc h vv".
    r = run(["--token-spec", "ortho", "3", "1", "2"])
    check(r.returncode == 0 and r.stdout.strip() ==
          "ortho: coda=3 hell=1 voice=2 token=0x1e bits=11110 coda_out=3 hell_out=1 voice_out=2",
          "ortho (3,1,2) packs to 0x1e = 11110")
    r = run(["--token-spec", "ortho", "0", "0", "2"])
    check(r.returncode == 0 and r.stdout.strip() ==
          "ortho: coda=0 hell=0 voice=2 token=0x02 bits=00010 coda_out=0 hell_out=0 voice_out=2",
          "ortho (0,0,2) packs to 0x02 = 00010")
    opp_ok = True
    for c in range(4):
        for h in range(2):
            for v in range(4):
                r = run(["--token-spec", "ortho", str(c), str(h), str(v)])
                bits = format(c, "02b") + str(h) + format(v, "02b")
                want = "ortho: coda=%d hell=%d voice=%d token=0x%02x bits=%s coda_out=%d hell_out=%d voice_out=%d" % (
                    c, h, v, (c << 3) | (h << 2) | v, bits, c, h, v)
                if r.returncode != 0 or r.stdout.strip() != want:
                    opp_ok = False
    check(opp_ok, "ortho all 32 combinations round-trip with bits constants")

    # Tier weights and hit helpers.
    for name, w in (("official_verified", 3), ("local_corrected", 2), ("local_asr", 1), ("exp_sandbox", 0)):
        r = run(["--token-spec", "tier", name])
        check(r.returncode == 0 and r.stdout.strip() == "tier: name=%s weight=%d" % (name, w),
              "tier %s has weight %d" % (name, w))
    r = run(["--token-spec", "tier", "exp_sandbox", "42"])
    check(r.returncode == 0 and r.stdout.strip() == "tier: name=exp_sandbox weight=0 promoted_hits=0",
          "exp_sandbox promotes with verified_hits = 0")
    r = run(["--token-spec", "tier", "local_asr", "42"])
    check(r.returncode == 0 and r.stdout.strip() == "tier: name=local_asr weight=1 promoted_hits=0",
          "local_asr promotes with verified_hits = 0")
    r = run(["--token-spec", "tier", "local_corrected", "42"])
    check(r.returncode == 0 and r.stdout.strip() == "tier: name=local_corrected weight=2 promoted_hits=42",
          "local_corrected keeps existing hits")
    r = run(["--token-spec", "hits", "4294967295", "4294967295"])
    check(r.returncode == 0 and r.stdout.strip() ==
          "hits: official=4294967295 local=4294967295 total=8589934590 total_hex=0x1fffffffe",
          "hits sums two uint32 maxima without overflow")
    r = run(["--token-spec", "hits", "0x10", "3"])
    check(r.returncode == 0 and r.stdout.strip() == "hits: official=16 local=3 total=19 total_hex=0x13",
          "hits accepts hex")

    # Fail-closed usage errors: exit 2, nothing on stdout.
    for args in (["--token-spec", "bogus"], ["--token-spec", "0x10000"], ["--token-spec", "-32769"],
                 ["--token-spec", "ortho", "4", "0", "0"], ["--token-spec", "ortho", "0", "2", "0"],
                 ["--token-spec", "tier", "nope"], ["--token-spec", "hits", "1"],
                 ["--token-spec", "--shorthand"]):
        r = run(args)
        check(r.returncode == 2 and r.stdout == "" and r.stderr.startswith("wkhush: "),
              "fail-closed: %s" % " ".join(args))


def test_base_jsonl():
    print("== --shorthand --jsonl (base schema v1)")
    r = run(["--shorthand", "--jsonl", "--synth", "train_clean", "--fast"])
    check(r.returncode == 0, "train_clean exits 0")
    check(r.stderr.count("rows=25") == 1, "stderr summary reports 25 rows")
    rows = lines_of(r.stdout)
    parsed = check_base_rows(rows)
    check(len(parsed) == 25, "train_clean has 25 rows (24 syllable + ended)")
    check(sum(1 for x in parsed if x["kind"] == "syllable" and x["status"] == "active") == 24, "24 active syllables")
    check(r.stdout.count("\x1b") == 0, "no ANSI escapes on stdout")
    check("\r" not in r.stdout, "NDJSON stdout keeps bare \\n line endings")
    # determinism
    r2 = run(["--shorthand", "--jsonl", "--synth", "train_clean", "--fast"])
    check(r.stdout == r2.stdout, "same input gives byte-identical NDJSON")
    return rows


def test_fingerprints(base_rows):
    print("== --fingerprints (opt-in extension)")
    r = run(["--shorthand", "--jsonl", "--fingerprints", "--synth", "train_clean", "--fast"])
    check(r.returncode == 0, "fingerprint run exits 0")
    rows = lines_of(r.stdout)
    parsed = [json.loads(l) for l in rows]
    check(len(parsed) == len(base_rows), "same row count as base run")
    violations = 0
    for i, (line, row) in enumerate(zip(rows, parsed)):
        if list(row.keys()) != BASE_KEYS + FP_KEYS:
            violations += 1
            continue
        # the 8 base values must be identical to the non-fingerprint run
        base = json.loads(base_rows[i])
        if any(row[k] != base[k] for k in BASE_KEYS):
            violations += 1
        if not (isinstance(row["speaker_hint"], int) and 0 <= row["speaker_hint"] <= 255):
            violations += 1
        if not (isinstance(row["rhythm_hz"], (int, float)) and row["rhythm_hz"] >= 0):
            violations += 1
        if not (isinstance(row["noise_mask"], int) and 0 <= row["noise_mask"] <= 7):
            violations += 1
        if not (row["echo_parent"] is None or isinstance(row["echo_parent"], int)):
            violations += 1
        for k in ("bc1", "bc2", "bc3", "bc4", "bc5", "bc6"):
            if not isinstance(row[k], (int, float)) or not math.isfinite(row[k]):
                violations += 1
        if not (isinstance(row["vtl_est"], (int, float)) and (row["vtl_est"] == 0 or 8 <= row["vtl_est"] <= 32)):
            violations += 1
        if not isinstance(row["rps_delta"], (int, float)):
            violations += 1
        if any(ord(c) >= 0x7F for c in line):
            violations += 1
        if any(t in line for t in ("/", "\\", "@")):
            violations += 1
    check(violations == 0, "every fingerprint row has 8 base + 12 appended scalar keys in range")
    check(len(set(x["speaker_hint"] for x in parsed)) >= 1, "speaker_hint is populated")

    r2 = run(["--shorthand", "--jsonl", "--fingerprints", "--synth", "train_tau140", "--fast"])
    check(r2.returncode == 0, "train_tau140 fingerprint run exits 0")
    p2 = [json.loads(l) for l in lines_of(r2.stdout)]
    echo = [x for x in p2 if x["kind"] == "echo_suppressed"]
    tempo = [x for x in p2 if x["kind"] == "tempo_hint"]
    check(len(echo) > 0 and all(isinstance(x["echo_parent"], int) for x in echo), "echo rows resolve an integer echo_parent")
    check(len(tempo) > 0 and all(x["tempo_delta"] != 0 for x in tempo), "tempo_hint rows carry tempo_delta")
    check(all(x["noise_mask"] == 4 for x in echo), "echo rows set the masked noise_mask bit")
    check(p2[-1]["status"] == "ended", "fingerprint ended row is last")
    max_len = max(len(l) for l in lines_of(r.stdout) + lines_of(r2.stdout))
    print("  fingerprint rows: train_clean=%d train_tau140=%d max_line=%d B" % (len(parsed), len(p2), max_len))


def test_phase0(base_rows):
    print("== --phase0 (Syllable T-zero onset analysis, opt-in)")
    # fail-closed: --phase0 needs --jsonl
    r = run(["--shorthand", "--phase0", "--synth", "train_clean", "--fast"])
    check(r.returncode == 2 and r.stdout == "", "--phase0 without --jsonl is rejected fail-closed")

    r = run(["--shorthand", "--jsonl", "--phase0", "--synth", "train_clean", "--fast"])
    check(r.returncode == 0, "--phase0 train_clean exits 0")
    rows = lines_of(r.stdout)
    parsed = [json.loads(l) for l in rows]
    check(len(parsed) == len(base_rows), "--phase0 keeps the same row count")
    viol = 0
    active = 0
    for i, (line, row) in enumerate(zip(rows, parsed)):
        if list(row.keys()) != BASE_KEYS + PHASE0_KEYS:
            viol += 1
            continue
        base = json.loads(base_rows[i])
        if any(row[k] != base[k] for k in BASE_KEYS):
            viol += 1
        if any(ord(c) >= 0x7F for c in line):
            viol += 1
        if row["kind"] == "syllable" and row["status"] == "active":
            active += 1
            if not (isinstance(row["t0_ms"], (int, float)) and math.isfinite(row["t0_ms"]) and row["t0_ms"] >= 0):
                viol += 1
            if not (isinstance(row["ipc"], (int, float)) and 0.0 <= row["ipc"] <= 1.0):
                viol += 1
            if not (isinstance(row["mixed_guard"], (int, float)) and 0.0 <= row["mixed_guard"] <= 1.0):
                viol += 1
            if not (isinstance(row["aligned_residual"], (int, float)) and 0.0 <= row["aligned_residual"] <= 3.142):
                viol += 1
        else:
            for k in PHASE0_KEYS:
                if row[k] != 0:
                    viol += 1
    check(viol == 0, "--phase0 rows keep the 8 base values and append 4 scalar keys in range")
    check(active == 24, "--phase0 analyses all 24 active syllables")
    check(r.stderr.count("wkhush-phase0: onset_fft=24 syllables=24 ratio=1.000") == 1,
          "stderr proves onset_fft_count == syllable_count (24/24)")
    r2 = run(["--shorthand", "--jsonl", "--phase0", "--synth", "train_clean", "--fast"])
    check(r.stdout == r2.stdout, "--phase0 output is deterministic")

    # echoes: onset_fft_count == accepted syllables (not raw candidates, not echoes)
    re_ = run(["--shorthand", "--jsonl", "--phase0", "--synth", "train_tau140", "--fast"])
    check(re_.returncode == 0, "--phase0 train_tau140 exits 0")
    pe = [json.loads(l) for l in lines_of(re_.stdout)]
    syl = [x for x in pe if x["kind"] == "syllable" and x["status"] == "active"]
    echo = [x for x in pe if x["kind"] == "echo_suppressed"]
    check(len(syl) > 0 and len(echo) > 0, "train_tau140 carries syllables and echo rows")
    check(re_.stderr.count("wkhush-phase0: onset_fft=%d syllables=%d ratio=1.000" % (len(syl), len(syl))) == 1,
          "echo stimulus: onset_fft_count equals accepted syllables only")
    check(all(x["t0_ms"] == 0 and x["ipc"] == 0 and x["mixed_guard"] == 0 and x["aligned_residual"] == 0
              for x in echo), "echo rows carry zero phase0 scalars (no onset FFT for them)")

    # combination with --fingerprints: phase0 keys are appended after the 12 fp keys
    rf = run(["--shorthand", "--jsonl", "--phase0", "--fingerprints", "--synth", "train_clean", "--fast"])
    check(rf.returncode == 0, "--phase0 --fingerprints exits 0")
    pf = [json.loads(l) for l in lines_of(rf.stdout)]
    check(all(list(x.keys()) == BASE_KEYS + FP_KEYS + PHASE0_KEYS for x in pf),
          "--phase0 --fingerprints = 8 base + 12 fp + 4 phase0 keys")

    # combination with --self-echo: 8 base + 4 self + 4 phase0; self rows carry zero phase0
    rs = run(["--shorthand", "--jsonl", "--phase0", "--speak", "--self-echo", "--synth", "self_loop_140", "--fast"])
    check(rs.returncode == 0, "--phase0 --speak --self-echo exits 0")
    ps = [json.loads(l) for l in lines_of(rs.stdout)]
    check(all(list(x.keys()) == BASE_KEYS + SELF_KEYS + PHASE0_KEYS for x in ps),
          "--phase0 --self-echo = 8 base + 4 self + 4 phase0 keys")
    tags = [x for x in ps if x["kind"] == "self_voice"]
    check(len(tags) == 12 and all(x["t0_ms"] == 0 and x["aligned_residual"] == 0 for x in tags),
          "self_voice tag rows carry zero phase0 scalars")


def test_tempo_adapt():
    print("== --tempo-adapt (opt-in tempo-adaptive theta-PLL timing)")
    # The 0.34 s synthetic reference train is slower than the 200 ms reference period,
    # so the adaptive scale stays 1.0 and the rows must be byte-identical.
    r0 = run(["--shorthand", "--jsonl", "--synth", "train_clean", "--fast"])
    r1 = run(["--shorthand", "--jsonl", "--tempo-adapt", "--synth", "train_clean", "--fast"])
    check(r1.returncode == 0 and r1.stdout == r0.stdout,
          "--tempo-adapt leaves the 0.34 s reference train unchanged")
    t0 = run(["--shorthand", "--synth", "train_clean", "--fast"])
    t1 = run(["--shorthand", "--tempo-adapt", "--synth", "train_clean", "--fast"])
    check(t1.returncode == 0 and t1.stdout == t0.stdout,
          "--tempo-adapt keeps text mode unchanged on the reference train")
    # Fast synthetic train: 170 ms spacing is below the 200 ms reference period.
    raw = make_bursts(n=24, spacing=0.17, dur=0.20)
    with tempfile.TemporaryDirectory() as d:
        p = os.path.join(d, "fast.wav")
        with open(p, "wb") as f:
            f.write(wav_bytes(raw))
        rd = run(["--shorthand", "--jsonl", "--wav", p, "--fast"])
        ra = run(["--shorthand", "--jsonl", "--tempo-adapt", "--wav", p, "--fast"])
        check(rd.returncode == 0 and ra.returncode == 0, "fast 170 ms train runs exit 0")
        pd = check_base_rows(lines_of(rd.stdout))
        pa = check_base_rows(lines_of(ra.stdout))
        sd = sum(1 for x in pd if x["kind"] == "syllable" and x["status"] == "active")
        sa = sum(1 for x in pa if x["kind"] == "syllable" and x["status"] == "active")
        check(sd < 24 and sa == 24,
              "fast 170 ms train: tempo_adapt recovers all 24 syllables (fixed timing %d)" % sd)
        ra2 = run(["--shorthand", "--jsonl", "--tempo-adapt", "--wav", p, "--fast"])
        check(ra.stdout == ra2.stdout, "--tempo-adapt output is deterministic")
        rp = run(["--shorthand", "--jsonl", "--tempo-adapt", "--phase0", "--fingerprints", "--wav", p, "--fast"])
        pp = [json.loads(l) for l in lines_of(rp.stdout)]
        check(rp.returncode == 0 and all(list(x.keys()) == BASE_KEYS + FP_KEYS + PHASE0_KEYS for x in pp),
              "--tempo-adapt combines with --fingerprints/--phase0 (8+12+4 keys)")


def test_hint_calib():
    print("== --hint-calib (opt-in speaker-hint bc2 grid recalibration, default OFF)")
    off = run(["--shorthand", "--jsonl", "--fingerprints", "--synth", "train_clean", "--fast"])
    on = run(["--shorthand", "--jsonl", "--fingerprints", "--hint-calib", "--synth", "train_clean", "--fast"])
    check(off.returncode == 0 and on.returncode == 0, "--hint-calib run exits 0")
    po = [json.loads(l) for l in lines_of(off.stdout)]
    pn = [json.loads(l) for l in lines_of(on.stdout)]
    check(all(list(x.keys()) == BASE_KEYS + FP_KEYS for x in pn), "--hint-calib keeps the 8+12 key schema")
    check(len(pn) == len(po), "--hint-calib keeps the row count")
    same_other = ok_range = high_same = low_zero = True
    any_diff = False
    for a, b in zip(po, pn):
        if {k: v for k, v in a.items() if k != "speaker_hint"} != {k: v for k, v in b.items() if k != "speaker_hint"}:
            same_other = False
        if not (isinstance(b["speaker_hint"], int) and 0 <= b["speaker_hint"] <= 255):
            ok_range = False
        if (a["speaker_hint"] & 0xF0) != (b["speaker_hint"] & 0xF0):
            high_same = False
        if (b["speaker_hint"] & 0x0F) != 0:  # synthetic m2 ~ -8 -> recalibrated q2 = 0
            low_zero = False
        if a["speaker_hint"] != b["speaker_hint"]:
            any_diff = True
    check(same_other, "--hint-calib changes speaker_hint only (every other key identical)")
    check(ok_range, "--hint-calib keeps speaker_hint an integer 0..255")
    check(high_same, "--hint-calib keeps the q1 (bc1) nibble unchanged")
    check(low_zero, "--hint-calib on synthetic (m2 ~ -8) puts q2 in bin 0")
    check(any_diff, "--hint-calib changes speaker_hint where the old grid sat at 8")
    on2 = run(["--shorthand", "--jsonl", "--fingerprints", "--hint-calib", "--synth", "train_clean", "--fast"])
    check(on2.stdout == on.stdout, "--hint-calib is deterministic")
    base = run(["--shorthand", "--jsonl", "--synth", "train_clean", "--fast"])
    pb = [json.loads(l) for l in lines_of(base.stdout)]
    check(len(pb) == len(pn) and all(
        list(x.keys())[:8] == BASE_KEYS and x["kind"] == y["kind"] and x["ts_ms"] == y["ts_ms"]
        for x, y in zip(pn, pb)), "--hint-calib leaves the 8 base keys in place")
    r = run(["--shorthand", "--hint-calib", "--synth", "train_clean", "--fast"])
    check(r.returncode == 2 and r.stdout == "" and "requires --fingerprints" in r.stderr,
          "--hint-calib without --fingerprints fails closed (exit 2, empty stdout)")
    r2 = run(["--shorthand", "--jsonl", "--hint-calib", "--synth", "train_clean", "--fast"])
    check(r2.returncode == 2 and r2.stdout == "", "--hint-calib --jsonl without --fingerprints fails closed")
    rc = run(["--shorthand", "--jsonl", "--fingerprints", "--hint-calib", "--tempo-adapt", "--phase0",
              "--synth", "train_clean", "--fast"])
    pc = [json.loads(l) for l in lines_of(rc.stdout)]
    check(rc.returncode == 0 and all(list(x.keys()) == BASE_KEYS + FP_KEYS + PHASE0_KEYS for x in pc),
          "--hint-calib combines with --tempo-adapt/--phase0 (8+12+4 keys)")


def test_text_mode():
    print("== text mode (default, no --jsonl)")
    r = run(["--shorthand", "--synth", "train_clean", "--fast"])
    check(r.returncode == 0, "text run exits 0")
    lines = lines_of(r.stdout)
    check(len(lines) == 25, "24 event lines + end line")
    pat = re.compile(r"^\[\d\d:\d\d\.\d\d\d\] ")
    check(all(pat.match(l) for l in lines), "every line starts with [mm:ss.mmm]")
    check(all("{" not in l for l in lines), "text mode is not JSON")
    check(lines[-1].endswith("] end"), "text stream ends with an end line")
    check("\x1b" not in r.stdout, "no ANSI escapes in text mode")
    check(r.stderr.count("rows=25") == 1, "stderr summary reports 25 rows")


def test_speak():
    print("== --speak default OFF")
    base = run(["--shorthand", "--jsonl", "--synth", "train_clean", "--fast"])
    check("WKHUSH_SPEAK" not in base.stderr and "\x07" not in base.stderr, "no speak hook without --speak")
    sp = run(["--shorthand", "--jsonl", "--speak", "--synth", "train_clean", "--fast"])
    check(sp.returncode == 0, "--speak run exits 0")
    check(sp.stderr.count("WKHUSH_SPEAK") == 24, "--speak emits one hook line per accepted syllable")
    check(sp.stdout == base.stdout, "--speak leaves JSONL stdout byte-identical")
    tbase = run(["--shorthand", "--synth", "train_clean", "--fast"])
    tsp = run(["--shorthand", "--speak", "--synth", "train_clean", "--fast"])
    check(tsp.stdout == tbase.stdout, "--speak leaves text stdout byte-identical")
    check(tsp.stderr.count("WKHUSH_SPEAK") == 24, "text mode --speak also hooks the 24 syllables")


def test_parse_errors():
    print("== parse errors fail-closed")
    cases = [
        [],
        ["--bogus"],
        ["--jsonl", "--synth", "train_clean"],
        ["--shorthand", "--fingerprints", "--synth", "train_clean"],
        ["--shorthand", "--hint-calib", "--synth", "train_clean"],
        ["--shorthand", "--jsonl", "--hint-calib", "--synth", "train_clean"],
        ["--shorthand", "--wav"],
        ["--shorthand", "--wav", "/nonexistent/wkhush-missing.wav"],
        ["--shorthand", "--config", "bogus", "--synth", "train_clean"],
        ["--shorthand", "--synth", "bogus"],
        ["--shorthand", "--synth", "train_clean", "--wav", "/nonexistent/x.wav"],
        ["--shorthand", "--chunk", "0", "--synth", "train_clean"],
        ["--shorthand", "--chunk", "nan", "--synth", "train_clean"],
    ]
    for args in cases:
        r = run(args, stdin=subprocess.DEVNULL)
        check(r.returncode == 2, "exit 2 for %r" % (args,))
        check(r.stdout == "", "stdout stays empty for %r" % (args,))
        check(len(r.stderr.strip()) > 0, "stderr explains %r" % (args,))


def make_bursts(n=16, spacing=0.34, dur=0.22, sr=16000, seed=7):
    """Harmonic syllable-like bursts (rich harmonics + formants) as s16le mono."""
    total = int((n * spacing + 0.5) * sr)
    y = [0.0] * total
    rng = random.Random(seed)
    forms = [(800, 250, 0.6), (1300, 300, 0.4), (2600, 400, 0.2)]
    for i in range(n):
        a = int((0.25 + i * spacing + rng.uniform(-0.01, 0.01)) * sr)
        length = int(dur * sr)
        f0 = rng.uniform(140, 200)
        hs = []
        for k in range(1, 30):
            f = k * f0
            if f > 7000:
                break
            w = 0.04 + sum(g * math.exp(-0.5 * ((f - fc) / bw) ** 2) for fc, bw, g in forms)
            hs.append((f, w, rng.uniform(0, 2 * math.pi)))
        ph = [0.0] * length
        mx = 1e-9
        for j in range(length):
            t = j / sr
            s = sum(w * math.sin(2 * math.pi * f * t + p) for f, w, p in hs)
            e = math.sin(math.pi * j / length) ** 2
            ph[j] = s * e
            mx = max(mx, abs(ph[j]))
        amp = rng.uniform(0.14, 0.24)
        for j in range(length):
            if a + j < total:
                y[a + j] += ph[j] / mx * amp
    return b"".join(struct.pack("<h", int(max(-1.0, min(1.0, v)) * 32768)) for v in y)


def wav_bytes(pcm, channels=1, rate=16000, bits=16):
    frames = pcm if channels == 1 else pcm
    block = channels * bits // 8
    fmt = struct.pack("<HHIIHH", 1, channels, rate, rate * block, block, bits)
    return b"RIFF" + struct.pack("<I", 36 + len(frames)) + b"WAVEfmt " + struct.pack("<I", len(fmt)) + fmt \
        + b"data" + struct.pack("<I", len(frames)) + frames


def test_wav_stdin():
    print("== WAV and stdin input")
    raw = make_bursts()
    rb_in = run_bytes(["--shorthand", "--jsonl", "--stdin"], input=raw)
    r = subprocess.CompletedProcess(rb_in.args, rb_in.returncode, rb_in.stdout.decode("utf-8"), rb_in.stderr.decode("utf-8"))
    check(r.returncode == 0, "stdin raw PCM exits 0")
    rows = lines_of(r.stdout)
    check(len(rows) >= 2, "stdin stream produces events")
    if rows:
        parsed = [json.loads(l) for l in rows]
        check(all(list(x.keys()) == BASE_KEYS for x in parsed), "stdin rows use the base schema")
        check(parsed[-1]["status"] == "ended", "stdin stream ends with the ended row")
    with tempfile.TemporaryDirectory() as d:
        mono = os.path.join(d, "mono.wav")
        with open(mono, "wb") as f:
            f.write(wav_bytes(raw))
        rw = run(["--shorthand", "--jsonl", "--wav", mono, "--fast"])
        check(rw.returncode == 0, "mono 16 kHz WAV exits 0")
        check(rw.stdout == r.stdout, "WAV stream matches the same PCM on stdin")
        stereo = bytearray()
        for i in range(0, len(raw), 2):
            s = struct.unpack("<h", raw[i:i + 2])[0]
            stereo += struct.pack("<hh", s, s)
        st = os.path.join(d, "stereo.wav")
        with open(st, "wb") as f:
            f.write(wav_bytes(bytes(stereo), channels=2))
        rs = run(["--shorthand", "--jsonl", "--wav", st, "--fast"])
        check(rs.returncode == 0 and rs.stdout == r.stdout, "stereo 16 kHz WAV is down-mixed to the same rows")
        bad = os.path.join(d, "rate44k.wav")
        with open(bad, "wb") as f:
            f.write(wav_bytes(raw, rate=44100))
        rb = run(["--shorthand", "--jsonl", "--wav", bad, "--fast"])
        check(rb.returncode == 2 and rb.stdout == "", "44.1 kHz WAV is rejected fail-closed")
        bad2 = os.path.join(d, "bits24.wav")
        with open(bad2, "wb") as f:
            f.write(wav_bytes(raw, bits=24))
        rb2 = run(["--shorthand", "--jsonl", "--wav", bad2, "--fast"])
        check(rb2.returncode == 2 and rb2.stdout == "", "24-bit WAV is rejected fail-closed")
        notwav = os.path.join(d, "x.wav")
        with open(notwav, "wb") as f:
            f.write(b"not a wave file")
        rn = run(["--shorthand", "--jsonl", "--wav", notwav, "--fast"])
        check(rn.returncode == 2 and rn.stdout == "", "non-RIFF file is rejected fail-closed")


def test_wav_chunks_and_names():
    print("== WAV chunk bounds and no names in errors")
    raw = make_bursts()
    with tempfile.TemporaryDirectory() as d:
        def write(name, data):
            p = os.path.join(d, name)
            with open(p, "wb") as f:
                f.write(data)
            return p
        clean = run(["--shorthand", "--jsonl", "--wav", write("clean.wav", wav_bytes(raw)), "--fast"])
        tail = wav_bytes(raw) + b"LIST" + struct.pack("<I", len(raw)) + raw
        r = run(["--shorthand", "--jsonl", "--wav", write("tail.wav", tail), "--fast"])
        check(r.returncode == 0 and r.stdout == clean.stdout, "a chunk after data is not decoded as audio")
        head = wav_bytes(raw)[:36]
        for size in (0xFFFFFFF8, 0xFFFFFFFF):
            p = write("huge.wav", head + b"JUNK" + struct.pack("<I", size) + b"data" + struct.pack("<I", 2) + b"ab")
            h = run(["--shorthand", "--jsonl", "--wav", p, "--fast"], timeout=30)
            check(h.returncode == 2 and h.stdout == "", "a chunk size of %#x is refused" % size)
        for args in (["--shorthand", "--wav", os.path.join(d, "secret-name.wav")],
                     ["--shorthand", "--wav", write("secret-name-bad.wav", b"not a wave file")],
                     ["--shorthand", os.path.join(d, "secret-name.wav")],
                     ["--shorthand", "--synth", os.path.join(d, "secret-name")],
                     ["--shorthand", "--config", os.path.join(d, "secret-name"), "--synth", "train_clean"]):
            e = run(args, stdin=subprocess.DEVNULL)
            check(e.returncode == 2 and "secret-name" not in e.stderr + e.stdout, "no name in the error for %r" % (args[1:2],))


def test_sigint():
    print("== SIGINT graceful stop")
    if os.name != "posix":
        print("  skip (non-posix signal delivery)")
        return
    p = subprocess.Popen([BIN, "--shorthand", "--jsonl", "--fingerprints", "--synth", "loop"],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")
    time.sleep(1.5)
    p.send_signal(signal.SIGINT)
    try:
        out, err = p.communicate(timeout=10)
    except subprocess.TimeoutExpired:
        p.kill()
        out, err = p.communicate()
        check(False, "CLI ended within 10 s of SIGINT")
        return
    check(p.returncode == 0, "SIGINT ends the loop stream with exit 0")
    check("stop=signal" in err, "stderr summary marks stop=signal")
    rows = lines_of(out)
    check(len(rows) >= 1, "rows were emitted before SIGINT")
    if rows:
        parsed = [json.loads(l) for l in rows]
        check(all(list(x.keys()) == BASE_KEYS + FP_KEYS for x in parsed), "SIGINT rows keep the fingerprint schema")
        check(parsed[-1]["status"] == "ended", "SIGINT emits the terminal ended row")
        check([x["seq"] for x in parsed] == list(range(len(parsed))), "seq stays contiguous across SIGINT")


def test_sigint_backpressure():
    print("== SIGINT while stdout is backpressured")
    if not sys.platform.startswith("linux"):
        print("  skip (Linux pipe sizing and observation)")
        return
    import fcntl
    import termios
    import array
    p = subprocess.Popen([BIN, "--shorthand", "--jsonl", "--synth", "loop", "--fast"],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8")
    cap = fcntl.fcntl(p.stdout.fileno(), fcntl.F_SETPIPE_SZ, 4096)
    deadline = time.monotonic() + 5
    n = array.array("i", [0])
    try:
        while time.monotonic() < deadline:
            fcntl.ioctl(p.stdout.fileno(), termios.FIONREAD, n, True)
            if n[0] >= cap - 512:
                break
            time.sleep(0.001)
        check(n[0] >= cap - 512, "slow consumer fills the pipe")
        # Let producer enter blocking write, then interrupt it before draining.
        time.sleep(0.05)
        p.send_signal(signal.SIGINT)
        out, err = p.communicate(timeout=10)
    except subprocess.TimeoutExpired:
        p.kill()
        p.communicate()
        check(False, "backpressured CLI ends after consumer drains")
        return
    check(p.returncode == 0, "backpressured SIGINT exits 0")
    parsed = [json.loads(line) for line in lines_of(out)]
    check(bool(parsed) and parsed[-1]["status"] == "ended", "backpressured SIGINT emits end")
    check([x["seq"] for x in parsed] == list(range(len(parsed))), "backpressured SIGINT loses no row")
    summary = re.search(r"rows=(\d+)", err)
    check(bool(summary) and int(summary.group(1)) == len(parsed), "summary equals delivered rows")
    with open("/dev/full", "wb") as full:
        failed_output = subprocess.run([BIN, "--shorthand", "--jsonl", "--synth", "train_clean", "--fast"],
                                       stdout=full, stderr=subprocess.PIPE, text=True, timeout=10)
    check(failed_output.returncode == 1, "unrecoverable stdout failure returns 1")
    check("stop=output_error" in failed_output.stderr and "delivered=0 produced=" in failed_output.stderr,
          "stdout failure reports delivered versus produced")
    closed = subprocess.Popen([BIN, "--shorthand", "--jsonl", "--synth", "loop", "--fast"],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    closed.stdout.close()
    closed.stdout = None
    _, closed_err = closed.communicate(timeout=10)
    check(closed.returncode == 1, "closed consumer returns output error instead of SIGPIPE")
    check("stop=output_error" in closed_err and "stdout delivery failed:" in closed_err,
          "closed consumer reports output failure and row counts")




def test_self_echo():
    print("== --self-echo (Self-Echo Suppressor, silent synthetic loopback)")
    # --self-echo requires --speak (fail-closed)
    r = run(["--shorthand", "--self-echo", "--synth", "train_clean", "--fast"])
    check(r.returncode == 2 and r.stdout == "", "--self-echo without --speak is rejected fail-closed")

    def self_rows(scenario, extra=()):
        rr = run(["--shorthand", "--jsonl", "--speak", "--self-echo"] + list(extra) + ["--synth", scenario, "--fast"])
        check(rr.returncode == 0, "%s exits 0" % scenario)
        parsed = [json.loads(l) for l in lines_of(rr.stdout)]
        return rr, parsed

    def check_self_schema(parsed, scenario):
        viol = 0
        for i, row in enumerate(parsed):
            if list(row.keys()) != BASE_KEYS + SELF_KEYS:
                viol += 1
                continue
            if row["seq"] != i:
                viol += 1
            if not isinstance(row["self_suppressed"], bool):
                viol += 1
            if not (isinstance(row["self_lag_ms"], (int, float)) and row["self_lag_ms"] >= 0):
                viol += 1
            if not (isinstance(row["self_sim"], (int, float)) and 0 <= row["self_sim"] <= 1):
                viol += 1
            if row["kind"] == "self_voice":
                if row["source"] != "wkhush_voice" or row["self_suppressed"] is not True:
                    viol += 1
                if row["status"] != "ignored" or not isinstance(row["self_ref"], int):
                    viol += 1
                if row["track_id"] != "wk:self:%d" % row["self_ref"]:
                    viol += 1
            else:
                if row["source"] != "wk-shorthand" or row["self_suppressed"] is not False:
                    viol += 1
                if row["self_ref"] is not None:
                    viol += 1
        check(viol == 0, "%s: self-mode rows are 8 base + 4 self keys with the self_voice contract" % scenario)
        check(len(parsed) > 0 and parsed[-1]["status"] == "ended", "%s: ended row is last" % scenario)
        ts = [row["ts_ms"] for row in parsed]
        check(all(b >= a for a, b in zip(ts, ts[1:])), "%s: ts_ms monotonic" % scenario)

    # case 1: clean self-voice loopback tau = 60 / 140 / 250 ms
    for scenario, tau in (("self_loop_060", 60.0), ("self_loop_140", 140.0), ("self_loop_250", 250.0)):
        rr, parsed = self_rows(scenario)
        check_self_schema(parsed, scenario)
        tags = [x for x in parsed if x["kind"] == "self_voice"]
        active = [x for x in parsed if x["kind"] == "syllable" and x["status"] == "active"]
        check(len(tags) == 12, "%s: 12 self_voice tags" % scenario)
        check(all(abs(t["self_lag_ms"] - tau) <= 1.0 for t in tags), "%s: detected lag == %.0fms" % (scenario, tau))
        check(len(active) == 0, "%s: self voice removed from user syllables" % scenario)
        check(rr.stderr.count("self_tags=12") == 1 and rr.stderr.count("self_drop=12") == 1,
              "%s: stderr summary reports 12 self tags / 12 drops" % scenario)
        check("\\r" not in rr.stdout, "%s: bare \\n NDJSON" % scenario)

    # text mode: Korean tag [wkhush 목소리]
    rt = run(["--shorthand", "--speak", "--self-echo", "--synth", "self_loop_140", "--fast"])
    check(rt.returncode == 0, "text self-echo run exits 0")
    check(rt.stdout.count("[wkhush 목소리]") == 12, "text mode prints [wkhush 목소리] for each self-voice tag")
    check("syl #" not in rt.stdout, "text mode drops self-voice syllables from the user transcript")
    check(rt.stdout.rstrip().endswith("] end"), "text mode ends with the end line")

    # case 2a: alternating self voice and user speech
    rr, parsed = self_rows("self_mix_alternate")
    check_self_schema(parsed, "self_mix_alternate")
    tags = [x for x in parsed if x["kind"] == "self_voice"]
    active = [x for x in parsed if x["kind"] == "syllable" and x["status"] == "active"]
    check(len(tags) == 10 and all(abs(t["self_lag_ms"] - 140.0) <= 1.0 for t in tags),
          "self_mix_alternate: 10 self voices tagged at 140 ms")
    check(len(active) == 10, "self_mix_alternate: all 10 user syllables kept (false suppress 0)")

    # case 2b: overlapping self voice and user speech
    rr, parsed = self_rows("self_mix_overlap")
    check_self_schema(parsed, "self_mix_overlap")
    tags = [x for x in parsed if x["kind"] == "self_voice"]
    active = [x for x in parsed if x["kind"] == "syllable" and x["status"] == "active"]
    check(len(tags) == 10, "self_mix_overlap: 10 self voices tagged")
    check(len(active) == 5, "self_mix_overlap: 5 user-dominated syllables kept")
    check(rr.stderr.count("self_keep=5") == 1, "self_mix_overlap: 5 events kept by the local contrast check")

    # case 3: pure user speech with reference markers present -> zero false suppress
    rr, parsed = self_rows("self_user_only")
    check_self_schema(parsed, "self_user_only")
    tags = [x for x in parsed if x["kind"] == "self_voice"]
    active = [x for x in parsed if x["kind"] == "syllable" and x["status"] == "active"]
    check(len(tags) == 0 and len(active) == 12, "self_user_only: 0 self tags, 12/12 user syllables kept")
    check(rr.stderr.count("self_tags=0") == 1 and rr.stderr.count("self_drop=0") == 1,
          "self_user_only: zero false suppress reported")

    # pure user speech (dry synth) + --speak --self-echo: no self tag, all 24 syllables kept
    r = run(["--shorthand", "--jsonl", "--speak", "--self-echo", "--synth", "train_clean", "--fast"])
    parsed = [json.loads(l) for l in lines_of(r.stdout)]
    check(len([x for x in parsed if x["kind"] == "self_voice"]) == 0, "train_clean dry: no self_voice tag")
    check(len([x for x in parsed if x["kind"] == "syllable" and x["status"] == "active"]) == 24,
          "train_clean dry: all 24 user syllables kept")

    # --self-echo + --fingerprints: self keys followed by fingerprint keys
    rr, parsed = self_rows("self_loop_060", extra=["--fingerprints"])
    check(all(list(x.keys()) == BASE_KEYS + SELF_KEYS + FP_KEYS for x in parsed),
          "--self-echo --fingerprints appends 12 fingerprint keys after the 4 self keys")


# Runs in its own console (so there is a real screen to read): old code page first, then wkhush, then the screen text.
CONSOLE_PROBE = r"""
import ctypes, subprocess, sys
from ctypes import wintypes
k = ctypes.windll.kernel32
k.GetStdHandle.restype = wintypes.HANDLE
class COORD(ctypes.Structure):
    _fields_ = [("X", ctypes.c_short), ("Y", ctypes.c_short)]
class INFO(ctypes.Structure):
    _fields_ = [("size", COORD), ("cursor", COORD), ("attr", wintypes.WORD), ("window", ctypes.c_short * 4), ("max", COORD)]
k.SetConsoleOutputCP(437)
subprocess.run([sys.argv[1], "--shorthand", "--speak", "--self-echo", "--synth", "self_loop_140", "--fast"],
               stderr=subprocess.DEVNULL)
after = k.GetConsoleOutputCP()
h = wintypes.HANDLE(k.GetStdHandle(-11))
info = INFO()
k.GetConsoleScreenBufferInfo(h, ctypes.byref(info))
n = info.size.X * (info.cursor.Y + 1)
buf = ctypes.create_unicode_buffer(n + 1)
got = wintypes.DWORD()
k.ReadConsoleOutputCharacterW(h, buf, n, COORD(0, 0), ctypes.byref(got))
open(sys.argv[2], "w", encoding="utf-8").write("%d\n%s" % (after, buf.value))
"""


def test_utf8_output():
    print("== the self-voice tag is UTF-8, also on a Windows console")
    args = ["--shorthand", "--speak", "--self-echo", "--synth", "self_loop_140", "--fast"]
    tag = "wkhush \ubaa9\uc18c\ub9ac"
    check(tag.encode("utf-8") in run_bytes(args).stdout, "stdout bytes carry the tag as UTF-8")
    if os.name != "nt":
        return
    with tempfile.TemporaryDirectory() as tmp:
        out = os.path.join(tmp, "screen.txt")
        probe = os.path.join(tmp, "probe.py")
        with open(probe, "w", encoding="utf-8") as f:
            f.write(CONSOLE_PROBE)
        subprocess.run([sys.executable, probe, BIN, out], creationflags=subprocess.CREATE_NEW_CONSOLE, timeout=60)
        after, screen = "", ""
        if os.path.isfile(out):
            with open(out, encoding="utf-8") as f:
                after, _, screen = f.read().partition("\n")
        check("\ubaa9" in screen and "\uc18c" in screen, "a console on code page 437 shows the tag")
        check(after == "437", "the console's code page is put back")


def main():
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(errors="backslashreplace")  # a failing row must print on a cp1252 console too
    if not os.path.isfile(BIN):
        print("wkhush binary not built (%s) - skip (run build.sh first)" % BIN)
        return 0
    print("wkhush CLI contract test: binary=%s platform=%s" % (BIN, sys.platform))
    test_version_help()
    test_token_spec()
    base_rows = test_base_jsonl()
    test_fingerprints(base_rows)
    test_phase0(base_rows)
    test_tempo_adapt()
    test_hint_calib()
    test_text_mode()
    test_speak()
    test_parse_errors()
    test_wav_stdin()
    test_wav_chunks_and_names()
    test_sigint()
    test_sigint_backpressure()
    test_self_echo()
    test_utf8_output()
    print("wkhush CLI contract test: checks=%d failed=%d -> %s" % (checks, failed, "PASS" if failed == 0 else "FAIL"))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
