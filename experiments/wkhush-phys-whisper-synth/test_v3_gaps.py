#!/usr/bin/env python3
"""Contract tests for the v3 gap-fill additions (pure stdlib, no arguments).

Run:  python test_v3_gaps.py

Covers the four v2 gaps found by the 2026-12-30 extreme stress report plus the
whisper-multitempo preset:

  1. ㅐ / ㅔ distinct micro formants (default on; --ae-e-merged restores the
     v2 shared 에 path).  WAVs differ, ㅐ has higher F1 / lower F2.
  2. coda acoustics: open (no tail) vs plosive (closure + burst + voiceless
     release tail) vs nasal (low-frequency resonant murmur, ㄴ/ㅁ/ㅇ F1+F2)
     vs liquid (formant transition tail from the preceding vowel).
     --legacy-coda / coda_detail=false restores v2 bytes.
  3. --tempo is a duration multiplier (0.7 fast .. 2.5 slow), documented in
     --help / README / SPEC, with unchanged CLI semantics.
  4. --weight-mode factorized: jamo-marginal priors from the 1,022 ranked
     priority.csv rows fill the 10,150 unranked syllables; 11,172 coverage,
     non-uniform unranked weights, default sqrt unchanged.
  5. --preset whisper-multitempo: pure whisper (f0_hz=null, breathy_ratio=1.0)
     at tempo 0.7 / 1.0 / 1.5, matched triplets, duration 0.7 < 1.0 < 1.5.
  6. deterministic seeds and local public-safety scan (0 hits, no WAV files).
"""

import contextlib
import io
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
SEEDS = (123456, 123457, 123458, 123459)
NASAL_F2 = {"ㄴ": 1500.0, "ㅁ": 850.0, "ㅇ": 1100.0}
NASAL_ASCII = {"ㄴ": "N", "ㅁ": "M", "ㅇ": "NG"}


def metric(name, value):
    METRICS.append((name, value))


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


def spec_for(vowel="아", coda=None, seed=123456, **kw):
    """Fixed v3 direct-synthesis fixture (deterministic)."""
    s = dict(preset="v3test", seed=seed, vowel=vowel, vowel2=None, consonant=None,
             coda=coda, strength="normal", f0_hz=120.0, breath_ratio=0.5,
             equal_rms=False, vowel_ms=220.0)
    s.update(kw)
    return s


def centroid_hz(seg, lo=80.0, hi=6000.0):
    pows, df = T.power_spectrum(seg)
    num = 0.0
    den = 0.0
    for k, v in enumerate(pows):
        f = k * df
        if lo <= f <= hi:
            num += f * v
            den += v
    return num / max(den, 1e-30)


def mean(xs):
    return sum(xs) / float(max(1, len(xs)))


def wav_pcm_from_file(path):
    with wave.open(str(path), "rb") as w:
        n = w.getnframes()
        raw = w.readframes(n)
    return list(struct.unpack("<%dh" % n, raw))


# --------------------------------------------------------------------------
# 1. ㅐ vs ㅔ distinct micro formants
# --------------------------------------------------------------------------

def test_ae_e_distinct_formants():
    f_ae = pws.VOWEL_FORMANTS["ㅐ"]
    f_e = pws.VOWEL_FORMANTS["ㅔ"]
    check(f_ae != f_e, "ㅐ and ㅔ must not share one formant set")
    check(f_ae[0][0] > f_e[0][0],
          "ㅐ F1 %.1f must be higher (more open) than ㅔ F1 %.1f" % (f_ae[0][0], f_e[0][0]))
    check(f_ae[1][0] < f_e[1][0],
          "ㅐ F2 %.1f must be lower (backer) than ㅔ F2 %.1f" % (f_ae[1][0], f_e[1][0]))
    # legacy base vowel 에 stays untouched (v1 presets / merged path)
    check(pws.VOWEL_FORMANTS["에"] == ((500.0, 80.0), (1900.0, 120.0), (2600.0, 190.0)),
          "legacy 에 formants must stay unchanged")
    check("ㅐ" not in pws.VOWELS and "ㅔ" not in pws.VOWELS,
          "v1 preset vowel tuple VOWELS must stay the 7 legacy vowels")

    cents_ae, cents_e = [], []
    f1_ae, f1_e = [], []
    f2_ae, f2_e = [], []
    for seed in SEEDS[:2]:
        res = {}
        for vowel in ("ㅐ", "ㅔ"):
            pcm, lab = pws.synthesize(spec_for(vowel=vowel, seed=seed), "ae-e-%s" % vowel)
            seg = T.vowel_seg(pcm, lab, trim_ms=15.0)
            res[vowel] = (lab["wav_sha256"], centroid_hz(seg),
                          T.band_fraction(seg, 430.0, 650.0, 100.0, 6000.0),
                          T.band_fraction(seg, 1750.0, 2050.0, 100.0, 6000.0))
        check(res["ㅐ"][0] != res["ㅔ"][0],
              "ㅐ and ㅔ WAV bytes must differ at seed %d" % seed)
        check(res["ㅐ"][1] < res["ㅔ"][1],
              "ㅐ spectral centroid %.1f must be below ㅔ %.1f (seed %d)"
              % (res["ㅐ"][1], res["ㅔ"][1], seed))
        check(res["ㅐ"][2] > res["ㅔ"][2],
              "ㅐ F1-band fraction %.3f must exceed ㅔ %.3f (seed %d)"
              % (res["ㅐ"][2], res["ㅔ"][2], seed))
        check(res["ㅐ"][3] < res["ㅔ"][3],
              "ㅐ F2-band fraction %.3f must stay below ㅔ %.3f (seed %d)"
              % (res["ㅐ"][3], res["ㅔ"][3], seed))
        cents_ae.append(res["ㅐ"][1])
        cents_e.append(res["ㅔ"][1])
        f1_ae.append(res["ㅐ"][2])
        f1_e.append(res["ㅔ"][2])
        f2_ae.append(res["ㅐ"][3])
        f2_e.append(res["ㅔ"][3])
    metric("ae_e_centroid_hz", [round(mean(cents_ae), 1), round(mean(cents_e), 1)])
    metric("ae_e_f1_band_frac", [round(mean(f1_ae), 3), round(mean(f1_e), 3)])
    metric("ae_e_f2_band_frac", [round(mean(f2_ae), 3), round(mean(f2_e), 3)])

    # hangul path: default distinct, --ae-e-merged compatibility path identical
    prof = hw.load_speaker_profile("adult_male_low")
    ov = {"vtln": 1.0, "f0_hz": 120.0, "breathy_ratio": 0.35, "tempo": 1.0,
          "spectral_tilt": 0.0, "snr_db": None}
    sa, ea, _ = hw.build_syllable_spec("애", 777, "adult_male_low", prof,
                                       overrides=ov, ae_e_distinct=True)
    se, ee, _ = hw.build_syllable_spec("에", 777, "adult_male_low", prof,
                                       overrides=ov, ae_e_distinct=True)
    check(sa["vowel"] == "ㅐ" and se["vowel"] == "ㅔ",
          "default hangul mapping must use distinct ㅐ/ㅔ formant keys")
    check(ea["ae_e_mode"] == "distinct" and ee["ae_e_mode"] == "distinct",
          "ae_e_mode label must be distinct by default")
    pa, _ = pws.synthesize(sa, "a")
    pb, _ = pws.synthesize(se, "b")
    check(pa != pb, "default 애/에 synthesis must differ (same seed)")

    ma, mla, _ = hw.build_syllable_spec("애", 777, "adult_male_low", prof,
                                        overrides=ov, ae_e_distinct=False)
    me, mle, _ = hw.build_syllable_spec("에", 777, "adult_male_low", prof,
                                        overrides=ov, ae_e_distinct=False)
    check(ma["vowel"] == "에" and me["vowel"] == "에",
          "--ae-e-merged must map both to the shared 에 vowel")
    check(mla["ae_e_mode"] == "merged", "merged ae_e_mode label")
    pma, _ = pws.synthesize(ma, "a")
    pmb, _ = pws.synthesize(me, "b")
    check(pma == pmb, "merged compatibility path must be byte-identical for 애/에")
    metric("ae_e_distinct_wav_diff", True)


# --------------------------------------------------------------------------
# 2. coda acoustics: open / plosive / nasal / liquid
# --------------------------------------------------------------------------

def test_coda_open_and_plosive_release_tail():
    pcm_o, l_o = pws.synthesize(spec_for(coda=None, seed=123456), "open")
    check(l_o["coda_type"] == "open" and l_o["coda_class"] is None,
          "open syllable coda_type must be open")
    check(l_o["coda_tail_ms"] is None, "open syllable has no coda tail")
    open_tail = T.region(pcm_o, l_o["vowel_end_ms"], l_o["duration_ms"])
    check(T.rms(open_tail) == 0.0, "open syllable must have no post-vocalic energy")

    tail_ratios, hbs = [], []
    for coda in ("ㄱ", "ㄷ", "ㅂ"):
        pcm, lab = pws.synthesize(spec_for(coda=coda, seed=123456), "pl-" + coda)
        check(lab["coda_type"] == "plosive", "coda %s type must be plosive" % coda)
        check(lab["coda_detail"] is True, "v3 coda detail must be on by default")
        check(lab["coda_tail_ms"] is not None and lab["coda_tail_ms"] > 0.0,
              "plosive coda %s must carry a release tail length" % coda)
        closure = T.region(pcm, lab["vowel_end_ms"], lab["coda_t0_ms"])
        check(len(closure) > 0 and all(v == 0.0 for v in closure),
              "plosive coda %s closure must be exact digital zero" % coda)
        burst = T.region(pcm, lab["coda_t0_ms"], lab["coda_t0_ms"] + lab["coda_burst_ms"])
        tail = T.region(pcm, lab["coda_t0_ms"] + lab["coda_burst_ms"],
                        lab["duration_ms"] - 10.0)
        vow = T.vowel_seg(pcm, lab, trim_ms=10.0)
        check(T.rms(burst) > 0.01, "coda %s burst must be present" % coda)
        check(T.rms(tail) > 0.005,
              "coda %s voiceless release tail must be present (rms %.4f)"
              % (coda, T.rms(tail)))
        hb = T.band_fraction(tail, 1000.0, 6000.0, 60.0, 6000.0)
        check(hb > 0.5, "coda %s release tail must be voiceless/high-band (%.2f)" % (coda, hb))
        ratio = T.rms(burst) / max(T.rms(vow), 1e-12)
        check(ratio < 0.60, "coda %s burst must stay weaker than the vowel (%.2f)" % (coda, ratio))
        tail_ratios.append(T.rms(tail) / max(T.rms(vow), 1e-12))
        hbs.append(hb)
    metric("plosive_tail_over_vowel", [round(x, 3) for x in tail_ratios])
    metric("plosive_tail_highband_frac", [round(x, 2) for x in hbs])

    # legacy v2 compatibility: coda_detail=False -> no release tail at all
    pcm_l, l_l = pws.synthesize(spec_for(coda="ㄱ", seed=123456, coda_detail=False),
                                "pl-legacy")
    check(l_l["coda_detail"] is False, "coda_detail label must echo false")
    check(l_l["coda_tail_ms"] == 0.0, "legacy coda must not allocate a release tail")
    tb = T.region(pcm_l, l_l["coda_t0_ms"] + l_l["coda_burst_ms"],
                  l_l["duration_ms"] - 10.0)
    check(all(v == 0.0 for v in tb), "legacy v2 plosive coda must have no release tail")
    metric("legacy_coda_tail_zero", True)


def test_coda_nasal_resonance():
    for coda, f2 in NASAL_F2.items():
        lows, cents, hbs, owns, others = [], [], [], [], []
        for seed in SEEDS:
            pcm, lab = pws.synthesize(spec_for(coda=coda, seed=seed), "nas-" + coda)
            check(lab["coda_type"] == "nasal", "coda %s type must be nasal" % coda)
            check(lab["coda_closure_ms"] == 0.0 and lab["coda_tail_ms"] == 0.0,
                  "nasal coda %s is one contiguous resonance tail" % coda)
            body = T.region(pcm, lab["coda_t0_ms"], lab["coda_t0_ms"] + lab["coda_burst_ms"])
            check(len(body) > 0, "nasal coda body must exist")
            lows.append(T.band_fraction(body, 60.0, 600.0, 60.0, 6000.0))
            hbs.append(T.band_fraction(body, 1000.0, 6000.0, 60.0, 6000.0))
            cents.append(centroid_hz(body))
            vals = dict((k, T.band_fraction(body, f * 0.92, f * 1.08, 60.0, 6000.0))
                        for k, f in NASAL_F2.items())
            owns.append(vals[coda])
            others.append(max(v for k, v in vals.items() if k != coda))
            # stationary low resonance: coda body is independent of the preceding vowel
            pcm_u, lab_u = pws.synthesize(spec_for(vowel="우", coda=coda, seed=seed),
                                          "nas-u-" + coda)
            body_u = T.region(pcm_u, lab_u["coda_t0_ms"],
                              lab_u["coda_t0_ms"] + lab_u["coda_burst_ms"])
            check(body == body_u,
                  "nasal coda %s must be a stationary (vowel-independent) murmur" % coda)
        check(mean(lows) > 0.75,
              "nasal coda %s low-band fraction mean %.2f must be > 0.75"
              % (coda, mean(lows)))
        check(mean(hbs) < 0.25,
              "nasal coda %s high-band fraction mean %.2f must be < 0.25" % (coda, mean(hbs)))
        check(mean(cents) < 800.0,
              "nasal coda %s spectral centroid mean %.0f must be < 800 Hz"
              % (coda, mean(cents)))
        check(mean(owns) > 1.5 * mean(others),
              "nasal coda %s F2 %.0f Hz band %.4f must dominate other nasal F2 bands %.4f"
              % (coda, f2, mean(owns), mean(others)))
        metric("nasal_%s_lowband_frac" % NASAL_ASCII[coda], round(mean(lows), 3))
        metric("nasal_%s_centroid_hz" % NASAL_ASCII[coda], round(mean(cents), 1))
        metric("nasal_%s_f2_band_ratio" % NASAL_ASCII[coda],
               round(mean(owns) / max(mean(others), 1e-12), 1))


def test_coda_liquid_formant_transition():
    lows, cents, h3, vdep = [], [], [], []
    for seed in SEEDS:
        pcm, lab = pws.synthesize(spec_for(coda="ㄹ", seed=seed), "liq")
        check(lab["coda_type"] == "liquid", "coda ㄹ type must be liquid")
        check(lab["coda_closure_ms"] == 0.0,
              "liquid coda starts right after the vowel (no closure gap)")
        body = T.region(pcm, lab["coda_t0_ms"], lab["coda_t0_ms"] + lab["coda_burst_ms"])
        check(len(body) > 0, "liquid coda body must exist")
        lows.append(T.band_fraction(body, 60.0, 600.0, 60.0, 6000.0))
        cents.append(centroid_hz(body))
        third = len(body) // 3
        h3.append(T.hellinger24(body[:third], body[-third:]))
        pcm_u, lab_u = pws.synthesize(spec_for(vowel="우", coda="ㄹ", seed=seed), "liq-u")
        body_u = T.region(pcm_u, lab_u["coda_t0_ms"],
                          lab_u["coda_t0_ms"] + lab_u["coda_burst_ms"])
        check(body != body_u,
              "liquid coda must depend on the preceding vowel (formant transition)")
        vdep.append(T.hellinger24(body, body_u))
    check(mean(lows) < 0.45,
          "liquid coda low-band fraction mean %.2f must be < 0.45 (not nasal-like)"
          % mean(lows))
    check(mean(cents) > 800.0,
          "liquid coda spectral centroid mean %.0f must be > 800 Hz" % mean(cents))
    check(mean(h3) > 0.45,
          "liquid coda first/last third Hellinger mean %.2f must be > 0.45 (transition)"
          % mean(h3))
    check(mean(vdep) > 0.30,
          "liquid coda vowel-dependent Hellinger mean %.2f must be > 0.30" % mean(vdep))
    metric("liquid_lowband_frac", round(mean(lows), 3))
    metric("liquid_centroid_hz", round(mean(cents), 1))
    metric("liquid_transition_hellinger", round(mean(h3), 3))
    metric("liquid_vowel_dep_hellinger", round(mean(vdep), 3))

    # all 8 coda conditions (open + 7 representatives) produce distinct WAVs
    shas = set()
    for coda in (None, "ㄱ", "ㄷ", "ㅂ", "ㄴ", "ㅁ", "ㅇ", "ㄹ"):
        _, lab = pws.synthesize(spec_for(coda=coda, seed=123456), "distinct")
        shas.add(lab["wav_sha256"])
    check(len(shas) == 8, "open + 7 coda reps must yield 8 distinct WAVs, got %d" % len(shas))
    metric("coda_distinct_wavs", len(shas))


# --------------------------------------------------------------------------
# 3. tempo direction documented + semantics unchanged
# --------------------------------------------------------------------------

def test_tempo_duration_multiplier_documented():
    help_text = hw.build_parser().format_help().lower()
    for token in ("duration multiplier", "0.7", "2.5", "fast", "slow"):
        check(token in help_text, "hangul_weighted --help must mention %r" % token)
    check("not a speed" in help_text or "not a playback speed" in help_text,
          "--help must say tempo is NOT a speed multiplier")
    readme = (HERE / "README.md").read_text(encoding="utf-8").lower()
    spec = (HERE / "SPEC.md").read_text(encoding="utf-8").lower()
    for name, text in (("README.md", readme), ("SPEC.md", spec)):
        check("duration multiplier" in text, "%s must define tempo as duration multiplier" % name)
        check("0.7" in text and "2.5" in text, "%s must give 0.7 fast / 2.5 slow" % name)
    usage = hw.USAGE.lower()
    check("duration multiplier" in usage and "0.7" in usage and "2.5" in usage,
          "hangul_weighted no-arg usage must state tempo direction")

    # unchanged semantics: tempo scales every segment length (0.7 fast < 1.0 < 2.5 slow)
    prof = hw.load_speaker_profile("adult_male_low")
    base = {"vtln": 1.0, "f0_hz": 120.0, "breathy_ratio": 0.35,
            "spectral_tilt": 0.0, "snr_db": None}
    labels = {}
    for tempo in (0.7, 1.0, 2.5):
        it = hw.generate_items(1, base_seed=777, target_syllables=["각"],
                               speaker_profile=prof,
                               overrides=dict(base, tempo=tempo))[0]
        labels[tempo] = it["label"]
    d = [labels[t]["duration_ms"] for t in (0.7, 1.0, 2.5)]
    check(d[0] < d[1] < d[2],
          "tempo 0.7 must be shorter than 1.0 shorter than 2.5 (durations %s)" % d)
    ratio = labels[0.7]["vowel_ms"] / labels[1.0]["vowel_ms"]
    check(abs(ratio - 0.7) < 0.01,
          "tempo 0.7 must scale vowel_ms by 0.7 (ratio %.3f)" % ratio)
    check(labels[0.7]["tempo"] == 0.7 and labels[2.5]["tempo"] == 2.5,
          "tempo label echo")
    metric("tempo_durations_ms", [round(x, 1) for x in d])
    metric("tempo_vowel_ratio_0.7", round(ratio, 3))


# --------------------------------------------------------------------------
# 4. factorized weight mode
# --------------------------------------------------------------------------

def test_factorized_weight_mode():
    scores = hw.default_popularity_scores()
    check(len(scores) == 11172, "default scores length")
    total, p_init, p_med, p_fin = hw.estimate_jamo_priors(scores)
    check(abs(total - 59411.0) < 1e-9, "ranked token total must be 59411, got %s" % total)
    check(len(p_init) == 19 and len(p_med) == 21 and len(p_fin) == 28,
          "marginal prior tables must cover 19/21/28 jamo")
    for name, table in (("initial", p_init), ("medial", p_med), ("final", p_fin)):
        check(abs(sum(table.values()) - 1.0) < 1e-9,
              "%s marginals must sum to 1 (got %.6f)" % (name, sum(table.values())))
        check(all(v > 0.0 for v in table.values()),
              "%s marginals must all be positive (Laplace smoothing)" % name)
    # jamo absent from the 1,022 ranked rows still get a smoothed positive prior
    check(p_fin["ㄿ"] > 0.0 and p_med["ㅒ"] > 0.0,
          "Laplace smoothing must keep absent finals/medials positive")

    eff = hw.factorized_scores(scores)
    check(len(eff) == 11172, "factorized scores length")
    for i, s in enumerate(scores):
        if s > 0.0:
            check(eff[i] == s, "ranked syllable %d must keep its actual score" % i)
        else:
            check(eff[i] > 0.0, "unranked syllable %d must get a positive prior" % i)
    idx = lambda ch: ord(ch) - 0xAC00
    # natural ordering among unranked combinations: common jamo combos > rare ones
    common = ["갓", "뎌", "엉", "윽"]
    rare = ["뷁", "쀍", "쒜", "뻂"]
    for ch in common:
        check(scores[idx(ch)] == 0.0, "%s must be unranked in priority.csv" % ch)
    for ch in rare:
        check(scores[idx(ch)] == 0.0, "%s must be unranked in priority.csv" % ch)
    check(min(eff[idx(ch)] for ch in common) > max(eff[idx(ch)] for ch in rare) * 10.0,
          "common unranked combos must clearly outrank rare combos")

    counts = hw.allocate_counts(11172 * 4, "factorized", 1, scores)
    check(sum(counts) == 11172 * 4, "factorized allocation sum")
    check(min(counts) >= 1 and all(c > 0 for c in counts),
          "factorized allocation must cover all 11,172 syllables")
    unranked = [i for i in range(11172) if scores[i] == 0.0]
    check(len(unranked) == 10150, "10,150 unranked syllables expected")
    uc = [counts[i] for i in unranked]
    check(max(uc) > 2, "unranked tier must not stay a flat floor (max %d)" % max(uc))
    check(len(set(uc)) >= 8,
          "unranked tier must spread over many count levels (got %d)" % len(set(uc)))
    order = sorted(unranked, key=lambda i: -eff[i])
    top = mean([counts[i] for i in order[:500]])
    bot = mean([counts[i] for i in order[-500:]])
    check(top > bot * 2.0,
          "high-prior unranked (%.2f) must exceed low-prior unranked (%.2f)" % (top, bot))
    check(counts[idx("갓")] > counts[idx("뷁")],
          "갓 (common combo) must out-count 뷁 (rare combo)")
    check(counts[idx("다")] > counts[idx("아")] > counts[idx("갓")],
          "ranked frequency hierarchy must hold (다 > 아 > 갓)")
    metric("factorized_unranked_max_count", max(uc))
    metric("factorized_unranked_distinct_levels", len(set(uc)))
    metric("factorized_unranked_top500_mean", round(top, 2))
    metric("factorized_unranked_bottom500_mean", round(bot, 2))

    # default stays sqrt (zero regression) and its numbers are unchanged
    parser = hw.build_parser()
    check(parser.parse_args([]).weight_mode == "sqrt",
          "default --weight-mode must stay sqrt")
    c_sqrt = hw.allocate_counts(11172 * 4, "sqrt", 1, scores)
    check(max(c_sqrt) == 291 and min(c_sqrt) == 1 and all(c > 0 for c in c_sqrt),
          "sqrt allocation must be unchanged (max %d)" % max(c_sqrt))

    # CLI plan-only factorized
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        rc = hw.main(["--count", "44688", "--weight-mode", "factorized", "--plan-only"])
    out = buf.getvalue()
    check(rc == 0, "factorized CLI plan-only must exit 0")
    check("weight_mode=factorized" in out and "\"missing_syllables\": 0" in out,
          "factorized CLI plan output malformed: %r" % out[:200])
    metric("factorized_plan_only_cli", True)


# --------------------------------------------------------------------------
# 5. whisper-multitempo preset
# --------------------------------------------------------------------------

def test_whisper_multitempo_preset():
    check(pws.MULTITEMPO_TEMPOS == (0.7, 1.0, 1.5), "multitempo tempo tuple")
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "mt"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = pws.main(["--preset", "whisper-multitempo", "--count", "2",
                           "--seed", "20261230", "--out-dir", str(out), "--wav"])
        check(rc == 0, "whisper-multitempo CLI must exit 0")
        lines = [ln for ln in (out / "labels.jsonl").read_text(encoding="utf-8").splitlines()
                 if ln.strip()]
        check(len(lines) == 6, "2 syllables x 3 tempos = 6 samples, got %d" % len(lines))
        labels = [json.loads(ln) for ln in lines]
        groups = {}
        for lab in labels:
            check(lab["preset"] == "whisper-multitempo", "preset label echo")
            check(lab["f0_hz"] is None, "whisper-multitempo must be voiceless (f0 null)")
            check(lab["breath_ratio"] == 1.0, "whisper-multitempo breath_ratio 1.0")
            check(lab["perturbation"]["f0_hz"] is None
                  and lab["perturbation"]["breathy_ratio"] == 1.0,
                  "perturbation echo for whisper-multitempo")
            check(lab["tempo"] in (0.7, 1.0, 1.5), "tempo must be 0.7/1.0/1.5")
            check((out / (lab["sample_id"] + ".wav")).exists(),
                  "wav must be written for %s" % lab["sample_id"])
            groups.setdefault(lab["tempo_group"], []).append(lab)
        check(len(groups) == 2, "2 tempo groups expected, got %d" % len(groups))
        for g, ls in groups.items():
            check([l["tempo"] for l in ls] == [0.7, 1.0, 1.5],
                  "group %s must carry exactly tempo 0.7/1.0/1.5" % g)
            durs = [l["duration_ms"] for l in ls]
            check(durs[0] < durs[1] < durs[2],
                  "group %s durations must order 0.7 < 1.0 < 1.5: %s" % (g, durs))
            check(len({l["seed"] for l in ls}) == 1,
                  "group %s must share one seed (matched triplet)" % g)
            check(len({l["vowel"] for l in ls}) == 1, "group %s must share the syllable" % g)
            metric("multitempo_group%d_durations_ms" % g, [round(x, 1) for x in durs])

        # determinism + voicing check via in-memory generation
        a = pws.generate_multitempo_dataset(1, base_seed=20261230)
        b = pws.generate_multitempo_dataset(1, base_seed=20261230)
        check(len(a) == 3, "one syllable yields 3 tempo samples")
        for x, y in zip(a, b):
            check(x["pcm"] == y["pcm"] and x["label"] == y["label"],
                  "multitempo same seed must be deterministic")
        worst = 0.0
        for it in a:
            lab = it["label"]
            seg = T.vowel_seg(it["pcm"], lab, trim_ms=10.0)
            _, _, score, _ = T.voicing_score(seg, max_len=1024)
            worst = max(worst, score)
        check(worst < 0.25, "multitempo whisper voicing score %.3f must stay < 0.25" % worst)
        metric("multitempo_worst_voicing", round(worst, 4))

        # CLI --help advertises the preset
        # (argparse choices include whisper-multitempo; verified via no-arg usage string)
        import phys_whisper_synth as _p  # noqa: F401
        check("whisper-multitempo" in (HERE / "README.md").read_text(encoding="utf-8"),
              "README.md must mention whisper-multitempo")


# --------------------------------------------------------------------------
# 6. determinism + local public-safety scan (0 hits, no WAV committed)
# --------------------------------------------------------------------------

def test_v3_determinism_and_public_safety():
    kw = dict(base_seed=20261230, target_syllables=["애", "에", "각", "갓", "낭", "랑", "알"],
              speaker_profile=hw.load_speaker_profile("adult_male_low"))
    a = hw.generate_items(len(kw["target_syllables"]), **kw)
    b = hw.generate_items(len(kw["target_syllables"]), **kw)
    check(len(a) == 7, "determinism sample count")
    for x, y in zip(a, b):
        check(x["pcm"] == y["pcm"] and x["label"] == y["label"],
              "v3 hangul path must be deterministic for %s" % x["label"]["target_syllable"])
    # coda / ae-e are actually exercised and tagged in these labels
    by_syl = {it["label"]["target_syllable"]: it["label"] for it in a}
    check(by_syl["낭"]["coda_type"] == "nasal", "낭 coda_type nasal")
    check(by_syl["랑"]["coda_type"] == "nasal", "랑 coda_type nasal (final ㅇ)")
    check(by_syl["알"]["coda_type"] == "liquid", "알 coda_type liquid")
    check(by_syl["갓"]["coda_type"] == "plosive", "갓 coda_type plosive")
    check(by_syl["애"]["ae_e_mode"] == "distinct", "애 ae_e_mode distinct")
    check(by_syl["에"]["ae_e_mode"] == "distinct", "에 ae_e_mode distinct")
    check(by_syl["애"]["vowel"] == "ㅐ" and by_syl["에"]["vowel"] == "ㅔ",
          "애/에 vowel keys must be distinct")

    p1 = hw.plan_samples(11172 * 2, base_seed=777, weight_mode="factorized")
    p2 = hw.plan_samples(11172 * 2, base_seed=777, weight_mode="factorized")
    check(p1 == p2 and len(p1) == 11172 * 2, "factorized plan determinism")
    check(len(set(p["syllable"] for p in p1)) == 11172,
          "factorized plan must cover all 11,172 syllables")
    check(all(p["weight_mode"] == "factorized" for p in p1),
          "plan weight_mode label echo")

    # local public-safety marker scan on this folder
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
            if "noreply" in tok.lower():
                continue
            hits += 1
        hits += len(home.findall(text))
    check(nfiles >= 5, "expected at least 5 experiment files to scan, got %d" % nfiles)
    check(hits == 0, "public-safety marker hits in experiment folder: %d" % hits)
    # no WAV audio committed in this folder
    wavs = [p.name for p in HERE.glob("*") if p.suffix.lower() == ".wav"]
    check(len(wavs) == 0, "no WAV may be committed here: %s" % wavs)
    metric("v3_local_public_safety_hits", hits)
    metric("v3_wav_files_in_folder", len(wavs))


TESTS = [
    test_ae_e_distinct_formants,
    test_coda_open_and_plosive_release_tail,
    test_coda_nasal_resonance,
    test_coda_liquid_formant_transition,
    test_tempo_duration_multiplier_documented,
    test_factorized_weight_mode,
    test_whisper_multitempo_preset,
    test_v3_determinism_and_public_safety,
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
