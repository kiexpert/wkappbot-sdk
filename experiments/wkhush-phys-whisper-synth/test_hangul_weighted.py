#!/usr/bin/env python3
"""Contract tests for hangul_weighted.py (11,172 Hangul v2 extension).

Pure Python standard library only, no arguments.  Run:
    python test_hangul_weighted.py

Contracts:
  1. full 11,172 modern Hangul coverage: 19x21x28 decomposition, compose round
     trip, allocation sums to total with min_samples >= 1 floor, 0 missing.
  2. popularity-weighted sampling: gentle monotone weights (zipf/log/sqrt)
     allocate more samples to high-popularity ranks than low ones; uniform is
     flat; concentration stays bounded (no extreme collapse).
  3. external --freq-table JSON injection replaces the built-in prior.
  4. speaker-print diversity: same syllable repeated across seeds spreads over
     speaker_profile_id and VTLN/F0 ranges; perturbation labels match audio.
  5. targeted fixed perturbation (CLI): --vtln/--f0-hz/--breathy-ratio
     --tempo/--spectral-tilt/--snr-db (and JSON profile ranges) land exactly
     in JSONL metadata and observable acoustic properties.
  6. pure whisper no-F0 targeting: f0_hz = 0 -> null F0, breathy_ratio 1.0,
     voicing score low; conflicting breathy_ratio is rejected.
  7. confusion-pair hard-negative labels: onset/vowel/final groups, matched
     error_pair_of / error_pair_syllable referencing real partner samples.
  8. all 19 initials, 21 medials, 28 finals synthesise; jamo -> label ->
     compose round trip; diphthong glide mapping.
  9. same-seed byte determinism (PCM, labels, JSONL, WAV) + plan determinism.
 10. local public-safety marker scan (emails, home paths) on this folder.
"""

import json
import math
import re
import struct
import sys
import tempfile
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import hangul_weighted as hw  # noqa: E402
import phys_whisper_synth as pws  # noqa: E402
import test_phys_whisper_synth as T  # noqa: E402

METRICS = []


def metric(name, value):
    METRICS.append((name, value))


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


def wav_pcm_from_file(path):
    with wave.open(str(path), "rb") as w:
        n = w.getnframes()
        raw = w.readframes(n)
    return list(struct.unpack("<%dh" % n, raw)), n


def centroid_hz(seg, lo=150.0, hi=3500.0):
    pows, df = T.power_spectrum(seg)
    num = 0.0
    den = 0.0
    for k, v in enumerate(pows):
        f = k * df
        if lo <= f <= hi:
            num += f * v
            den += v
    return num / max(den, 1e-30)


def band_high_low_ratio(seg):
    hi = T.band_fraction(seg, 2000.0, 7000.0)
    lo = T.band_fraction(seg, 60.0, 300.0)
    return hi / max(lo, 1e-12)


def measured_snr_db(pcm, label):
    closure = T.region(pcm, label["lead_ms"], label["t0_ms"])
    vow = T.vowel_seg(pcm, label, trim_ms=10.0)
    c_pow = T.rms(closure) ** 2
    v_pow = T.rms(vow) ** 2
    check(c_pow > 0.0, "closure noise must exist for SNR measurement")
    return 10.0 * math.log10(max(v_pow - c_pow, 1e-12) / c_pow)


# --------------------------------------------------------------------------
# 1. 11,172 full coverage
# --------------------------------------------------------------------------

def test_hangul_11172_coverage():
    syls = hw.all_syllables()
    check(len(syls) == 11172, "expected 11172 syllables, got %d" % len(syls))
    check(len(set(syls)) == 11172, "all syllables must be unique")
    check(syls[0] == "\uac00" and syls[-1] == "\ud7a3", "U+AC00..U+D7A3 bounds")
    initials_seen = set()
    medials_seen = set()
    finals_seen = set()
    for s in syls:
        L, V, Tj = hw.decompose(s)
        idx = ord(s) - 0xAC00
        li, mi, fi = idx // 588, (idx % 588) // 28, idx % 28
        check(hw.compose_idx(li, mi, fi) == s, "compose round trip failed for %r" % s)
        initials_seen.add(L)
        medials_seen.add(V)
        finals_seen.add(Tj)
    check(len(initials_seen) == 19, "19 initials expected, got %d" % len(initials_seen))
    check(len(medials_seen) == 21, "21 medials expected, got %d" % len(medials_seen))
    check(len(finals_seen) == 28, "28 finals expected, got %d" % len(finals_seen))
    check(hw.decompose("\uac00") == ("ㄱ", "ㅏ", ""), "가 decomposition")
    check(hw.decompose("\ud7a3") == ("ㅎ", "ㅣ", "ㅎ"), "힣 decomposition")

    total = 11172 * 3
    counts = hw.allocate_counts(total, "sqrt", 1)
    check(len(counts) == 11172, "allocation length")
    check(sum(counts) == total, "allocation sum %d != %d" % (sum(counts), total))
    check(min(counts) >= 1, "min_samples floor violated")
    check(sum(1 for c in counts if c == 0) == 0, "missing syllables must be 0")
    unique = sum(1 for c in counts if c > 0)
    check(unique == 11172, "unique covered %d != 11172" % unique)
    metric("coverage_unique", unique)
    metric("coverage_missing", 0)
    metric("coverage_min_samples", min(counts))


# --------------------------------------------------------------------------
# 2. popularity weighted monotonicity (default repo priority.csv prior)
# --------------------------------------------------------------------------

def test_priority_csv_default_prior():
    p = hw.REPO_PRIORITY_CSV
    check(p.is_file(), "in-repo experiments/pronunciation-tts/priority.csv must exist")
    check(hw.default_prior_name() == "priority_csv", "default prior must be priority.csv")
    scores = hw.default_popularity_scores()
    check(len(scores) == 11172, "default prior length")
    ranked = [i for i, v in enumerate(scores) if v > 0.0]
    check(len(ranked) == 1022, "priority.csv ranks 1022 syllables, got %d" % len(ranked))
    check(abs(sum(scores) - 59411.0) < 1e-9,
          "priority.csv token_count sum must be 59411, got %s" % sum(scores))
    ranks = hw.popularity_ranks(scores)
    top = [chr(0xAC00 + i) for i in range(11172) if ranks[i] == 1]
    check(top == [chr(45796)], "rank 1 syllable must be priority.csv rank 1 (cp 45796)")
    unranked = [i for i in range(11172) if scores[i] == 0.0]
    check(len(unranked) == 11172 - 1022, "10150 unranked syllables")
    check(all(ranks[i] == 1023 for i in unranked),
          "unranked 10150 syllables must share one equal lowest tier (rank 1023)")
    # builtin analytic prior still exists as a documented fallback
    b = hw.builtin_popularity_scores()
    check(len(b) == 11172 and all(v > 0 for v in b), "builtin fallback prior")
    metric("default_prior_ranked", len(ranked))
    metric("default_prior_token_sum", sum(scores))
    metric("default_prior_unranked_rank", 1023)


def test_popularity_weighted_allocation():
    scores = hw.default_popularity_scores()
    check(len(scores) == 11172, "default scores length")
    ranks = hw.popularity_ranks(scores)
    by_rank = sorted(range(11172), key=lambda i: ranks[i])
    top = by_rank[:300]
    bottom = by_rank[-3000:]
    total = 11172 * 4

    reports = {}
    counts_by_mode = {}
    for mode in ("zipf", "log", "sqrt", "uniform"):
        counts = hw.allocate_counts(total, mode, 1, scores)
        counts_by_mode[mode] = counts
        check(sum(counts) == total, "%s sum mismatch" % mode)
        check(min(counts) >= 1, "%s floor" % mode)
        check(sum(1 for c in counts if c == 0) == 0, "%s missing" % mode)
        rep = hw.allocation_report(counts, scores)
        reports[mode] = rep
        metric("alloc_%s_top1_share" % mode, rep["top1_share"])
        metric("alloc_%s_mean_top300" % mode, rep["mean_top300"])
        metric("alloc_%s_mean_bottom3000" % mode, rep["mean_bottom3000"])

    for mode in ("zipf", "log", "sqrt"):
        c = counts_by_mode[mode]
        check(ranks[by_rank[0]] == 1, "rank ordering")
        check(c[by_rank[0]] > c[by_rank[-1]],
              "%s high-frequency count must exceed low-frequency count" % mode)
        mean_top = sum(c[i] for i in top) / len(top)
        mean_bottom = sum(c[i] for i in bottom) / len(bottom)
        check(mean_top > mean_bottom * 1.5,
              "%s monotonicity: top %.3f must exceed bottom %.3f" % (mode, mean_top, mean_bottom))
        # sanity monotonic pairs: syllable at better rank gets >= worse rank
        check(c[by_rank[10]] >= c[by_rank[-100]], "%s rank monotonicity" % mode)
        # rank-later unranked syllables all get the same floor-tier weight class
        unranked_counts = [c[i] for i in range(11172) if ranks[i] == 1023]
        check(max(unranked_counts) - min(unranked_counts) <= 1,
              "%s unranked tier must be near-flat" % mode)

    cu = counts_by_mode["uniform"]
    check(max(cu) - min(cu) <= 0, "uniform allocation must be flat")
    check(reports["uniform"]["top1_share"] < 0.001, "uniform top share")

    # Gentle concentration: default sqrt must not collapse onto a few syllables.
    check(reports["sqrt"]["top1_share"] < 0.01,
          "sqrt top1 share %.4f must stay gentle (<1%%)" % reports["sqrt"]["top1_share"])
    check(reports["log"]["top1_share"] < 0.005, "log top1 share too high")
    check(reports["zipf"]["top1_share"] < 0.12,
          "zipf top1 share %.4f unexpectedly extreme" % reports["zipf"]["top1_share"])
    check(reports["sqrt"]["max_count"] < total * 0.01, "sqrt max count bounded")

    # explicit builtin fallback prior also allocates monotonically
    builtin = hw.builtin_popularity_scores()
    cb = hw.allocate_counts(total, "sqrt", 1, builtin)
    rb = hw.popularity_ranks(builtin)
    bb = sorted(range(11172), key=lambda i: rb[i])
    check(sum(cb) == total and min(cb) >= 1, "builtin allocation")
    check(sum(cb[i] for i in bb[:300]) / 300.0 >
          sum(cb[i] for i in bb[-3000:]) / 3000.0 * 1.5,
          "builtin fallback monotonicity")

    # min_samples > 1 floor
    c2 = hw.allocate_counts(11172 * 2, "uniform", 2, scores)
    check(min(c2) == 2 and max(c2) == 2, "uniform min_samples=2 floor")
    try:
        hw.allocate_counts(11171, "sqrt", 1, scores)
        raise AssertionError("count below coverage floor must raise")
    except ValueError:
        pass


# --------------------------------------------------------------------------
# 3. external freq table injection
# --------------------------------------------------------------------------

def test_freq_table_injection():
    with tempfile.TemporaryDirectory() as tmp:
        p = Path(tmp) / "freq.json"
        p.write_text(json.dumps({"syllables": {"가": 1000.0, "나": 1.0}}),
                     encoding="utf-8")
        scores = hw.load_freq_table(p)
        check(len(scores) == 11172, "freq table length")
        check(scores[ord("가") - 0xAC00] == 1000.0, "freq table value")
        check(sum(1 for v in scores if v > 0) == 2, "only two positive entries")
        counts = hw.allocate_counts(11172 + 100, "sqrt", 1, scores)
        ga = counts[ord("가") - 0xAC00]
        na = counts[ord("나") - 0xAC00]
        other = counts[ord("다") - 0xAC00]
        check(ga > na > other, "external freq ranking not honoured: %d %d %d" % (ga, na, other))
        check(other == 1, "zero-weight syllable keeps floor 1")
        check(sum(counts) == 11172 + 100, "freq allocation sum")
        metric("freq_table_counts", [ga, na, other])

        # generic CSV replacement (syllable,weight) is also accepted
        csvp = Path(tmp) / "mine.csv"
        csvp.write_text("syllable,weight\n가,50\n나,10\n", encoding="utf-8")
        cs = hw.load_freq_table(csvp)
        check(len(cs) == 11172 and cs[ord("가") - 0xAC00] == 50.0,
              "generic csv freq table must load")
        check(cs[ord("나") - 0xAC00] == 10.0, "generic csv second row")
        cc = hw.allocate_counts(11172 + 60, "sqrt", 1, cs)
        check(cc[ord("가") - 0xAC00] > cc[ord("나") - 0xAC00] > cc[ord("다") - 0xAC00],
              "csv freq ranking")

        # priority-style CSV is accepted as an explicit --freq-table too
        ps = hw.load_freq_table(hw.REPO_PRIORITY_CSV)
        check(sum(ps) == 59411.0 and sum(1 for v in ps if v > 0) == 1022,
              "priority.csv via generic loader")

        bad = Path(tmp) / "bad.json"
        bad.write_text(json.dumps({"A": 1.0}), encoding="utf-8")
        try:
            hw.load_freq_table(bad)
            raise AssertionError("non-Hangul key must raise")
        except ValueError:
            pass
        bad.write_text(json.dumps({"가": 0.0}), encoding="utf-8")
        try:
            hw.load_freq_table(bad)
            raise AssertionError("all-zero table must raise")
        except ValueError:
            pass


# --------------------------------------------------------------------------
# 4. speaker-print diversity for the same syllable
# --------------------------------------------------------------------------

def test_speaker_print_diversity():
    items = hw.generate_items(40, base_seed=4242, target_syllables=["각"])
    labels = [it["label"] for it in items]
    check(all(l["target_syllable"] == "각" for l in labels), "all same syllable")
    pids = set(l["speaker_profile_id"] for l in labels)
    check(len(pids) >= 5,
          "same syllable must spread across speaker profiles, got %s" % sorted(pids))
    vtl = [l["perturbation"]["vtln"] for l in labels]
    check(len(set(vtl)) >= 20, "vtln must vary per sample (%d distinct)" % len(set(vtl)))
    check(max(vtl) - min(vtl) >= 0.20,
          "vtln spread %.3f too narrow (0.85..1.15 expected)" % (max(vtl) - min(vtl)))
    check(min(vtl) >= 0.85 and max(vtl) <= 1.15, "vtln must stay in profile range")
    mean_v = sum(vtl) / len(vtl)
    sd_v = math.sqrt(sum((v - mean_v) ** 2 for v in vtl) / len(vtl))
    check(sd_v > 0.05, "vtln standard deviation %.3f too small" % sd_v)
    f0s = [l["perturbation"]["f0_hz"] for l in labels if l["perturbation"]["f0_hz"] is not None]
    check(len(set(f0s)) >= 15, "voiced F0 must vary (%d distinct)" % len(set(f0s)))
    check(any(l["perturbation"]["f0_hz"] is None for l in labels),
          "whisper profile sample (F0=null) must appear in auto mix")
    check(any(l["perturbation"]["snr_db"] is not None for l in labels),
          "cabin noise profile samples must appear in auto mix")
    shas = set(l["wav_sha256"] for l in labels)
    check(len(shas) == 40, "same syllable must yield different audio per speaker print")
    # root fields mirror perturbation dict
    for l in labels:
        pt = l["perturbation"]
        check(l["vtln"] == pt["vtln"] and l["breath_ratio"] == pt["breathy_ratio"]
              and l["tempo"] == pt["tempo"] and l["spectral_tilt"] == pt["spectral_tilt"]
              and l["snr_db"] == pt["snr_db"] and l["f0_hz"] == pt["f0_hz"],
              "root perturbation fields must match perturbation dict")
        check(l["speaker_profile_id"] in hw.AUTO_PROFILE_IDS, "profile id must be built-in")
    metric("speaker_diversity_profiles", len(pids))
    metric("speaker_diversity_vtln_distinct", len(set(vtl)))
    metric("speaker_diversity_vtln_spread", round(max(vtl) - min(vtl), 3))
    metric("speaker_diversity_vtln_sd", round(sd_v, 3))
    metric("speaker_diversity_f0_distinct", len(set(f0s)))


# --------------------------------------------------------------------------
# 5. targeted fixed perturbation via CLI + acoustic verification
# --------------------------------------------------------------------------

def test_targeted_fixed_perturbation_cli():
    fixed = {"vtln": 1.12, "f0_hz": 108.0, "breathy_ratio": 0.42, "tempo": 0.88,
             "spectral_tilt": -0.35, "snr_db": 12.0}
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "out"
        rc = hw.main([
            "--count", "6", "--seed", "777",
            "--target-syllables", "가,각", "--confusion-group", "onset_velar",
            "--speaker-profile", "adult_male_low",
            "--vtln", "1.12", "--f0-hz", "108", "--breathy-ratio", "0.42",
            "--tempo", "0.88", "--spectral-tilt", "-0.35", "--snr-db", "12",
            "--out-dir", str(out), "--wav"])
        check(rc == 0, "targeted CLI must exit 0")
        lines = (out / "labels.jsonl").read_text(encoding="utf-8").splitlines()
        check(len(lines) == 6, "expected 6 JSONL lines, got %d" % len(lines))
        labels = [json.loads(ln) for ln in lines]
        by_id = {l["sample_id"]: l for l in labels}
        for l in labels:
            pt = l["perturbation"]
            for k, v in fixed.items():
                check(abs(pt[k] - v) < 1e-9,
                      "fixed %s mismatch: %r != %r" % (k, pt[k], v))
            check(l["speaker_profile_id"] == "adult_male_low", "profile id echo")
            check(hw.decompose(l["target_syllable"])[0] in hw.ONSET_FAMILIES["onset_velar"],
                  "target syllable must belong to onset_velar")
            check(l["confusion_group"] == "onset_velar", "confusion group label")
            check(l["error_pair_of"] in by_id, "error_pair_of must reference a sample")
            partner = by_id[l["error_pair_of"]]
            check(partner["target_syllable"] == l["error_pair_syllable"],
                  "error_pair_syllable must match partner target_syllable")
            check(partner["error_pair_of"] == l["sample_id"], "pair must be reciprocal")
            check(partner["confusion_group"] == "onset_velar", "pair same group")
            check(partner["perturbation"] == pt, "pair must share perturbation")
            check(partner["seed"] == l["seed"], "pair must share seed")
            check(l["f0_hz"] == 108.0 and l["breath_ratio"] == 0.42, "root echo")

        # ---- acoustic checks on CLI-written WAV ----
        wavs = [wav_pcm_from_file(out / (l["sample_id"] + ".wav"))[0] for l in labels]
        f0_ests = []
        snrs = []
        for l, pcm in zip(labels, wavs):
            seg = T.vowel_seg(pcm, l, trim_ms=12.0)
            r1, r2, score, f0_est = T.voicing_score(seg)
            f0_ests.append(f0_est)
            check(abs(f0_est - 108.0) / 108.0 < 0.05,
                  "F0 estimate %.1f must be within 5%% of 108 Hz" % f0_est)
            snr_est = measured_snr_db(pcm, l)
            snrs.append(snr_est)
            check(abs(snr_est - 12.0) <= 2.5,
                  "measured SNR %.2f dB must be within 2.5 dB of 12 dB" % snr_est)
        metric("targeted_fixed_f0_estimates", [round(x, 1) for x in f0_ests])
        metric("targeted_fixed_snr_estimates", [round(x, 2) for x in snrs])

        # ---- range profile via JSON file ----
        prof_path = Path(tmp) / "my_profile.json"
        prof_path.write_text(json.dumps({
            "id": "target_profile", "vtln": [0.9, 1.0], "f0_hz": [100.0, 140.0],
            "breathy_ratio": [0.2, 0.5], "tempo": [0.9, 1.0],
            "spectral_tilt": [-0.3, 0.3], "snr_db": [10.0, 16.0]}), encoding="utf-8")
        out2 = Path(tmp) / "out2"
        rc = hw.main(["--count", "6", "--seed", "909",
                      "--target-syllables", "가", "--speaker-profile", str(prof_path),
                      "--out-dir", str(out2)])
        check(rc == 0, "profile-file CLI must exit 0")
        labels2 = [json.loads(ln) for ln in
                   (out2 / "labels.jsonl").read_text(encoding="utf-8").splitlines()]
        check(len(labels2) == 6, "profile-file sample count")
        for l in labels2:
            pt = l["perturbation"]
            check(l["speaker_profile_id"] == "target_profile", "json profile id")
            check(0.9 <= pt["vtln"] <= 1.0, "vtln range %r" % pt["vtln"])
            check(100.0 <= pt["f0_hz"] <= 140.0, "f0 range %r" % pt["f0_hz"])
            check(0.2 <= pt["breathy_ratio"] <= 0.5, "br range %r" % pt["breathy_ratio"])
            check(0.9 <= pt["tempo"] <= 1.0, "tempo range %r" % pt["tempo"])
            check(-0.3 <= pt["spectral_tilt"] <= 0.3, "tilt range %r" % pt["spectral_tilt"])
            check(10.0 <= pt["snr_db"] <= 16.0, "snr range %r" % pt["snr_db"])
            check(l["target_syllable"] == "가", "target syllable echo")
            check(l["confusion_group"] is None and l["error_pair_of"] is None,
                  "unpaired targeted labels must be null")

        # ---- comparative acoustic perturbation proofs (same seed, same syllable) ----
        prof = hw.load_speaker_profile("adult_male_low")
        base_ov = {"vtln": 1.0, "f0_hz": 108.0, "breathy_ratio": 0.42, "tempo": 1.0,
                   "spectral_tilt": 0.0, "snr_db": None}

        def one(ov):
            it = hw.generate_items(1, base_seed=777, target_syllables=["각"],
                                   speaker_profile=prof, overrides=ov)[0]
            return it["label"], it["pcm"]

        l0, p0 = one(base_ov)
        c0 = centroid_hz(T.vowel_seg(p0, l0, trim_ms=12.0))
        l_long, p_long = one(dict(base_ov, vtln=1.12))
        c_long = centroid_hz(T.vowel_seg(p_long, l_long, trim_ms=12.0))
        check(c_long < c0 * 0.97,
              "vtln 1.12 must lower formant centroid: %.1f vs %.1f" % (c_long, c0))
        l_short, p_short = one(dict(base_ov, vtln=0.85))
        c_short = centroid_hz(T.vowel_seg(p_short, l_short, trim_ms=12.0))
        check(c_short > c0 * 1.05,
              "vtln 0.85 must raise formant centroid: %.1f vs %.1f" % (c_short, c0))
        metric("vtln_centroid_hz", [round(c_short, 1), round(c0, 1), round(c_long, 1)])

        l_fast, _ = one(dict(base_ov, tempo=0.88))
        ratio = l_fast["vowel_ms"] / l0["vowel_ms"]
        check(abs(ratio - 0.88) < 0.01,
              "tempo 0.88 must scale vowel_ms by 0.88 (ratio %.3f)" % ratio)
        metric("tempo_vowel_ms_ratio", round(ratio, 3))

        l_dark, p_dark = one(dict(base_ov, spectral_tilt=-1.0))
        l_bright, p_bright = one(dict(base_ov, spectral_tilt=1.0))
        dark_ratio = band_high_low_ratio(T.vowel_seg(p_dark, l_dark, trim_ms=12.0))
        neutral_ratio = band_high_low_ratio(T.vowel_seg(p0, l0, trim_ms=12.0))
        bright_ratio = band_high_low_ratio(T.vowel_seg(p_bright, l_bright, trim_ms=12.0))
        check(dark_ratio < neutral_ratio < bright_ratio,
              "spectral tilt must raise high/low band ratio: %.2f %.2f %.2f"
              % (dark_ratio, neutral_ratio, bright_ratio))
        metric("tilt_high_low_ratio", [round(dark_ratio, 2), round(neutral_ratio, 2),
                                       round(bright_ratio, 2)])


# --------------------------------------------------------------------------
# 6. pure whisper (F0=0) targeting
# --------------------------------------------------------------------------

def test_whisper_voiceless_targeting():
    prof = hw.load_speaker_profile("whisper_voiceless")
    items = hw.generate_items(4, base_seed=556, target_syllables=["각", "간"],
                              speaker_profile=prof, overrides={"f0_hz": 0.0})
    check(len(items) == 4, "whisper sample count")
    for it in items:
        l = it["label"]
        check(l["f0_hz"] is None, "whisper f0_hz must be null")
        check(l["perturbation"]["f0_hz"] is None, "perturbation f0_hz must be null")
        check(l["breath_ratio"] == 1.0 and l["perturbation"]["breathy_ratio"] == 1.0,
              "whisper breathy_ratio must be 1.0")
        seg = T.vowel_seg(it["pcm"], l, trim_ms=10.0)
        _, _, score, _ = T.voicing_score(seg)
        check(score < 0.20, "whisper voicing score %.3f must be < 0.20" % score)
        metric("whisper_target_voicing", round(score, 4)) if it is items[0] else None

    # f0_hz=0 override on a voiced profile auto-forces whisper breathy_ratio.
    prof2 = hw.load_speaker_profile("adult_male_low")
    pt = hw.resolve_perturbation("adult_male_low", prof2, 12345,
                                 overrides={"f0_hz": 0.0})
    check(pt["f0_hz"] is None and pt["breathy_ratio"] == 1.0,
          "f0=0 override must yield pure whisper")
    try:
        hw.resolve_perturbation("adult_male_low", prof2, 12345,
                                overrides={"f0_hz": 0.0, "breathy_ratio": 0.4})
        raise AssertionError("f0=0 with breathy_ratio!=1.0 must raise")
    except ValueError:
        pass
    try:
        hw.resolve_perturbation("adult_male_low", prof2, 12345,
                                overrides={"breathy_ratio": 1.0})
        raise AssertionError("voiced f0 with breathy_ratio=1.0 must raise")
    except ValueError:
        pass


# --------------------------------------------------------------------------
# 7. confusion-pair label consistency
# --------------------------------------------------------------------------

def test_confusion_pairs_labels():
    # table integrity
    onset_union = set()
    for fam in hw.ONSET_FAMILIES.values():
        onset_union.update(fam)
    check(len(onset_union) == 14, "onset families cover 14 jamo, got %d" % len(onset_union))
    vowel_union = set()
    for pair in hw.VOWEL_CONFUSION.values():
        vowel_union.update(pair)
    check(len(vowel_union) == 7, "vowel confusion covers 7 medials")
    check(len(hw.FINAL_REP) == 27, "27 non-empty finals mapped")
    check(set(hw.FINAL_REP.values()) == {"ㄱ", "ㄷ", "ㅂ", "ㄴ", "ㄹ", "ㅁ", "ㅇ"},
          "7-way final representatives")
    check(len(hw.CONFUSION_GROUP_NAMES) == 5 + 4 + 7, "16 named confusion groups")

    # neighbour reciprocity and membership on a deterministic sample
    for s in ("가", "각", "갇", "갔", "같", "공", "꿀", "타", "차", "뽀"):
        L, V, Tj = hw.decompose(s)
        nbs = hw.confusion_neighbors(s)
        check(len(nbs) > 0, "syllable %r must have neighbours" % s)
        for nb in nbs:
            partner = nb["partner"]
            check(partner != s, "neighbour must differ")
            check(s in [x["partner"] for x in hw.confusion_neighbors(partner)
                        if x["group"] == nb["group"]],
                  "neighbour relation must be reciprocal (%s -> %s)" % (s, partner))
            if nb["kind"] == "onset":
                pL, pV, pT = hw.decompose(partner)
                check(pV == V and pT == Tj and pL != L, "onset neighbour shares vowel/final")
            elif nb["kind"] == "vowel":
                pL, pV, pT = hw.decompose(partner)
                check(pL == L and pT == Tj and pV != V, "vowel neighbour shares onset/final")
            else:
                pL, pV, pT = hw.decompose(partner)
                check(pL == L and pV == V and pT != Tj, "final neighbour shares onset/vowel")
                check(hw.FINAL_REP[pT] == hw.FINAL_REP[Tj], "final neighbour same rep")
    g_neighbors = [n["group"] for n in hw.confusion_neighbors("가")]
    check("onset_velar" in g_neighbors and "vowel_a_eo" in g_neighbors,
          "가 must have onset_velar and vowel_a_eo neighbours")
    check("final_rep_D" in [n["group"] for n in hw.confusion_neighbors("갇")],
          "갇 must have final_rep_D neighbours")

    # group pool sizes
    check(len(hw.syllables_in_confusion_group("onset_velar")) == 3 * 21 * 28,
          "onset_velar pool size")
    check(len(hw.syllables_in_confusion_group("final_rep_D")) == 7 * 19 * 21,
          "final_rep_D pool size")
    check(len(hw.syllables_in_confusion_group("vowel_a_eo")) == 2 * 19 * 28,
          "vowel_a_eo pool size")

    # matched-pair generation for a final-neutralisation group
    items = hw.generate_items(8, base_seed=20261230, target_syllables=["갇"],
                              confusion_group="final_rep_D",
                              speaker_profile=hw.load_speaker_profile("adult_male_low"))
    labels = [it["label"] for it in items]
    by_id = {l["sample_id"]: l for l in labels}
    check(len(labels) == 8, "pair dataset size")
    for l in labels:
        check(l["target_syllable"] == "갇" or
              hw.FINAL_REP[hw.decompose(l["target_syllable"])[2]] == "ㄷ",
              "target must belong to final_rep_D")
        check(hw.decompose(l["target_syllable"])[0] == "ㄱ"
              and hw.decompose(l["target_syllable"])[1] == "ㅏ",
              "targets restricted to the requested syllable's onset/vowel")
        check(l["final_rep"] == "ㄷ", "final_rep label")
        check(l["confusion_group"] == "final_rep_D", "confusion_group label")
        partner = by_id[l["error_pair_of"]]
        check(partner["target_syllable"] == l["error_pair_syllable"],
              "final pair partner match")
        check(l["target_syllable"] != partner["target_syllable"], "pair differs in final")
        check(partner["perturbation"] == l["perturbation"], "pair shares perturbation")
        check(partner["seed"] == l["seed"], "pair shares seed")

    # weighted-mode labels carry the same key set (null when unpinned)
    it = hw.generate_items(1, base_seed=99, target_syllables=["각"])[0]["label"]
    for key in ("target_syllable", "confusion_group", "error_pair_of",
                "error_pair_syllable", "speaker_profile_id", "perturbation",
                "jamo_initial", "jamo_medial", "jamo_final", "final_rep"):
        check(key in it, "hangul label missing %s" % key)
    check(it["confusion_group"] is None and it["error_pair_of"] is None,
          "unpaired sample labels must be null")
    metric("confusion_groups", len(hw.CONFUSION_GROUP_NAMES))


# --------------------------------------------------------------------------
# 8. all jamo synthesis smoke
# --------------------------------------------------------------------------

def test_hangul_all_jamo_synthesis():
    syls = []
    for i in range(19):
        syls.append(hw.compose_idx(i, 0, 0))        # every initial with ㅏ
    for j in range(21):
        syls.append(hw.compose_idx(11, j, 0))       # every medial with ㅇ
    for k in range(1, 28):
        syls.append(hw.compose_idx(11, 0, k))       # every final with 아
    syls = sorted(set(syls), key=ord)
    check(len(syls) == 19 + 21 + 27 - 1, "representative count must be 66")
    ov = {"vtln": 1.0, "f0_hz": 120.0, "breathy_ratio": 0.35, "tempo": 1.0,
          "spectral_tilt": 0.0, "snr_db": None}
    items = hw.generate_items(len(syls), base_seed=1234, target_syllables=syls,
                              overrides=ov)
    check(len(items) == len(syls), "all 66 representatives generated")
    seen_initials = set()
    seen_medials = set()
    seen_finals = set()
    for it in items:
        l = it["label"]
        check(l["n_samples"] > 0 and l["duration_ms"] > 0, "valid duration")
        check(len(l["wav_sha256"]) == 64, "wav sha")
        check(l["jamo_initial"] in hw.INITIALS, "initial label")
        check(l["jamo_medial"] in hw.MEDIALS, "medial label")
        check(l["jamo_final"] in hw.FINALS, "final label")
        check(hw.compose_idx(hw.INITIALS.index(l["jamo_initial"]),
                             hw.MEDIALS.index(l["jamo_medial"]),
                             hw.FINALS.index(l["jamo_final"])) == l["target_syllable"],
              "jamo labels must recompose to target_syllable")
        check(abs(l["vowel_onset_ms"] - (l["t0_ms"] + l["burst_ms"] + l["aspiration_ms"])) < 0.11,
              "vowel onset arithmetic")
        check(abs(l["vowel_end_ms"] - (l["vowel_onset_ms"] + l["vowel_ms"])) < 0.11,
              "vowel end arithmetic")
        check(abs(l["duration_ms"] - l["n_samples"] * 1000.0 / pws.SR) < 0.02,
              "duration arithmetic")
        seen_initials.add(l["jamo_initial"])
        seen_medials.add(l["jamo_medial"])
        seen_finals.add(l["jamo_final"])
        if l["jamo_final"]:
            rep = hw.FINAL_REP[l["jamo_final"]]
            check(l["final_rep"] == rep, "final_rep mismatch")
            check(l["coda_class"] == pws.CODA_SPECS[rep]["class"], "coda_class by rep")
            check(l["coda_t0_ms"] is not None, "coda_t0 present")
        else:
            check(l["final_rep"] is None and l["coda_class"] is None, "open syllable")
    check(len(seen_initials) == 19, "all 19 initials synthesised")
    check(len(seen_medials) == 21, "all 21 medials synthesised")
    check(len(seen_finals) == 28, "all 28 finals (incl. open) synthesised")

    # silent ㅇ onset vs tense onset classes
    by_syl = {it["label"]["target_syllable"]: it["label"] for it in items}
    check(by_syl["아"]["consonant_class"] == "none", "ㅇ initial is silent (none)")
    check(by_syl["까"]["consonant_class"] == "plosive_tense", "ㄲ tense class")
    check(by_syl["싸"]["consonant_class"] == "fricative_tense", "ㅆ tense fricative")
    check(by_syl["짜"]["consonant_class"] == "affricate_tense", "ㅉ tense affricate")
    check(by_syl["나"]["consonant_class"] == "nasal", "ㄴ nasal onset")
    check(by_syl["라"]["consonant_class"] == "liquid", "ㄹ liquid onset")
    # diphthong glide mapping
    check(by_syl["와"]["vowel"] == "우" and by_syl["와"]["vowel2"] == "아",
          "ㅘ glide is 우->아")
    check(by_syl["아"]["vowel2"] is None, "monophthong has no glide")
    metric("jamo_smoke_syllables", len(items))


# --------------------------------------------------------------------------
# 9. determinism (audio bytes, labels, JSONL, plan)
# --------------------------------------------------------------------------

def test_hangul_byte_determinism():
    with tempfile.TemporaryDirectory() as tmp:
        ta, tb = Path(tmp) / "a", Path(tmp) / "b"
        kw = dict(base_seed=31337, target_syllables=["각", "낙"],
                  confusion_group="onset_velar")
        ia = hw.generate_items(6, **kw)
        ib = hw.generate_items(6, **kw)
        check(len(ia) == 6 and len(ib) == 6, "determinism sample count")
        for x, y in zip(ia, ib):
            check(x["pcm"] == y["pcm"], "same seed must give identical PCM")
            check(x["label"] == y["label"], "same seed must give identical labels")
        pa = pws.write_dataset(ia, ta, write_wav=True)
        pb = pws.write_dataset(ib, tb, write_wav=True)
        check(pa.read_bytes() == pb.read_bytes(), "JSONL bytes must be identical")
        for it in ia:
            sid = it["label"]["sample_id"] + ".wav"
            check((ta / sid).read_bytes() == (tb / sid).read_bytes(),
                  "WAV bytes must be identical")
        ic = hw.generate_items(6, base_seed=31338, target_syllables=["각", "낙"],
                               confusion_group="onset_velar")
        check(ic[0]["label"]["wav_sha256"] != ia[0]["label"]["wav_sha256"],
              "different seed must change audio bytes")

    # weighted plan and allocation determinism (no audio synthesis)
    p1 = hw.plan_samples(11172 * 2, base_seed=777, weight_mode="sqrt")
    p2 = hw.plan_samples(11172 * 2, base_seed=777, weight_mode="sqrt")
    check(len(p1) == 11172 * 2, "plan length")
    check(p1 == p2, "plan must be deterministic")
    sylls = set(p["syllable"] for p in p1)
    check(len(sylls) == 11172, "plan covers all 11172 syllables")
    c1 = hw.allocate_counts(11172 * 2, "sqrt", 1)
    c2 = hw.allocate_counts(11172 * 2, "sqrt", 1)
    check(c1 == c2, "allocation must be deterministic")
    metric("plan_unique_syllables", len(sylls))


# --------------------------------------------------------------------------
# 10. local public-safety marker scan
# --------------------------------------------------------------------------

def test_local_public_safety_scan():
    email = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
    home = re.compile(r"Users[/\\]+kiexp", re.IGNORECASE)
    hits = 0
    nfiles = 0
    for p in sorted(HERE.glob("*")):
        if not p.is_file() or p.suffix not in (".py", ".md"):
            continue
        nfiles += 1
        text = p.read_text(encoding="utf-8")
        for m in email.finditer(text):
            tok = m.group(0)
            if "noreply" in tok.lower() or "noreply.github.com" in tok.lower():
                continue
            hits += 1
        hits += len(home.findall(text))
    check(nfiles >= 4, "expected experiment files to scan")
    check(hits == 0, "public-safety marker hits in experiment folder: %d" % hits)
    metric("local_public_safety_hits", hits)


TESTS = [
    test_hangul_11172_coverage,
    test_priority_csv_default_prior,
    test_popularity_weighted_allocation,
    test_freq_table_injection,
    test_speaker_print_diversity,
    test_targeted_fixed_perturbation_cli,
    test_whisper_voiceless_targeting,
    test_confusion_pairs_labels,
    test_hangul_all_jamo_synthesis,
    test_hangul_byte_determinism,
    test_local_public_safety_scan,
]


def main():
    failed = 0
    for fn in TESTS:
        try:
            fn()
            print("[PASS] %s" % fn.__name__)
        except Exception as exc:  # noqa: BLE001
            failed += 1
            print("[FAIL] %s: %s" % (fn.__name__, exc))
    print("--- metrics ---")
    for name, value in METRICS:
        print("%s = %s" % (name, value))
    print("SUMMARY: %d/%d PASS" % (len(TESTS) - failed, len(TESTS)))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
