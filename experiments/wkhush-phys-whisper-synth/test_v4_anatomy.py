#!/usr/bin/env python3
"""Contract tests for the v4 demographics + oral/vocal-tract anatomy model.

Run:  python test_v4_anatomy.py

Covers the v4 additions (pure stdlib, deterministic, no arguments):
  1. neutral anatomy defaults are byte-identical to the legacy v3 synthesis,
     every label carries the v4 metadata keys, ranges are validated;
  2. tract_len_cm (8.5..21.0, default 17.5): s = 17.5/L scales F1/F2/F3/F4
     centres and bandwidths; measured band centroids rise monotonically as
     the tract shortens; optional formant_nonlinear tempers F2..F4;
  3. lip_rounding (0..1) lowers F1..F4, stronger on rounded vowels (우/오);
  4. nasality (0..1) adds the ~275 Hz nasal pole and the ~1 kHz
     oral-nasal antiresonance notch;
  5. wall_loss (0..1) widens F1 > F2 > F3 > F4 bandwidths and rolls off the
     high band (soft oral-wall loss, steering 2026-12-30);
  6. jitter (0..0.05) / shimmer (0..0.30): deterministic glottal period /
     amplitude variation on the voiced source only;
  7. five demographic presets (adult_male, adult_female, child, elder_male,
     elder_female) + --preset all-demographics / --age-group CLI;
  8. pure whisper (f0_hz=null) x 5 demographics stays voiceless;
  9. determinism, local public-safety scan (0 hits), no WAV in the folder.
"""

import contextlib
import io
import json
import math
import re
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import phys_whisper_synth as pws  # noqa: E402
import test_phys_whisper_synth as T  # noqa: E402

METRICS = []
SR = pws.SR


def metric(name, value):
    METRICS.append((name, value))


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


def mean(xs):
    return sum(xs) / float(max(1, len(xs)))


def base_spec(vowel="아", **kw):
    s = dict(preset="v4test", seed=424242, vowel=vowel, vowel2=None, consonant=None,
             coda=None, strength="normal", f0_hz=120.0, breath_ratio=0.30,
             equal_rms=False, vowel_ms=240.0)
    s.update(kw)
    return s


def whisper_spec(vowel="아", **kw):
    s = base_spec(vowel=vowel, f0_hz=None, breath_ratio=1.0)
    s.update(kw)
    return s


def band_centroid(seg, lo, hi):
    """Energy-weighted spectral centroid inside [lo, hi] Hz."""
    pows, df = T.power_spectrum(seg)
    num = 0.0
    den = 0.0
    for k, v in enumerate(pows):
        f = k * df
        if lo <= f <= hi:
            num += f * v
            den += v
    return num / max(den, 1e-30)


def f0_near(seg, expected, span=0.15):
    """Best autocorrelation lag F0 within +-span of `expected` Hz."""
    x = seg[:2048]
    m = sum(x) / len(x)
    x = [v - m for v in x]
    lo = max(2, int(round(SR / (expected * (1.0 + span)))))
    hi = min(len(x) // 2 - 1, int(round(SR / (expected * (1.0 - span)))))
    best_lag, best_r = lo, -2.0
    for lag in range(lo, hi + 1):
        r = T._acf_at(x, lag)
        if r > best_r:
            best_r, best_lag = r, lag
    return SR / float(best_lag), best_r


def block_cv(seg, block_ms=20.0, skip_ms=12.0):
    """Coefficient of variation of short-block RMS (amplitude shimmer proxy)."""
    skip = int(round(skip_ms * SR / 1000.0))
    bl = int(round(block_ms * SR / 1000.0))
    core = seg[skip:len(seg) - skip]
    vals = [T.rms(core[i:i + bl]) for i in range(0, len(core) - bl + 1, bl)]
    mu = mean(vals)
    sd = math.sqrt(sum((v - mu) ** 2 for v in vals) / max(1, len(vals)))
    return sd / max(mu, 1e-12)


def peak_ratio_f1(seg, f1, bw=0.22):
    """F1 sharpness: narrow (+-45 Hz) vs wide (+-0.22*f1) band fraction."""
    narrow = T.band_fraction(seg, f1 - 45.0, f1 + 45.0, 60.0, 7800.0)
    wide = T.band_fraction(seg, f1 * (1.0 - bw), f1 * (1.0 + bw), 60.0, 7800.0)
    return narrow / max(wide, 1e-12)


# --------------------------------------------------------------------------
# 1. neutral default is byte-identical + metadata + validation
# --------------------------------------------------------------------------

def test_neutral_default_byte_identical():
    neutral = dict(tract_len_cm=17.5, lip_rounding=0.0, nasality=0.0, jitter=0.0,
                   shimmer=0.0, wall_loss=0.0, formant_nonlinear=False)
    for sp in (base_spec(), whisper_spec(), base_spec(vowel="이", coda="ㄹ"),
               base_spec(vowel="우", consonant="ㄱ", equal_rms=True, vowel2="이")):
        pcm_a, lab_a = pws.synthesize(dict(sp), "legacy")
        pcm_b, lab_b = pws.synthesize(dict(sp, **neutral), "legacy")
        check(pcm_a == pcm_b, "neutral v4 anatomy keys must not change PCM bytes")
        check(lab_a["wav_sha256"] == lab_b["wav_sha256"],
              "neutral v4 anatomy keys must not change WAV sha256")
    lab = pws.synthesize(base_spec(), "meta")[1]
    for key in ("age_group", "tract_len_cm", "lip_rounding", "nasality", "jitter",
                "shimmer", "wall_loss", "formant_nonlinear"):
        check(key in lab, "label missing v4 metadata key %s" % key)
    check(lab["tract_len_cm"] == 17.5 and lab["lip_rounding"] == 0.0
          and lab["nasality"] == 0.0 and lab["jitter"] == 0.0
          and lab["shimmer"] == 0.0 and lab["wall_loss"] == 0.0
          and lab["formant_nonlinear"] is False and lab["age_group"] is None,
          "neutral v4 metadata defaults wrong: %s"
          % {k: lab[k] for k in ("age_group", "tract_len_cm", "wall_loss")})

    # out-of-range values are rejected explicitly
    bad = [dict(tract_len_cm=8.0), dict(tract_len_cm=22.0), dict(lip_rounding=-0.1),
           dict(lip_rounding=1.2), dict(nasality=1.5), dict(jitter=0.06),
           dict(shimmer=0.40), dict(wall_loss=1.5), dict(wall_loss=-0.1)]
    for kw in bad:
        raised = False
        try:
            pws.synthesize(base_spec(**kw), "bad")
        except ValueError:
            raised = True
        check(raised, "out-of-range anatomy value must raise ValueError: %r" % (kw,))
    metric("neutral_default_byte_identical", True)
    metric("anatomy_validation_cases", len(bad))


# --------------------------------------------------------------------------
# 2. tract_len_cm: s = 17.5 / L scales F1..F4 centres + bandwidths
# --------------------------------------------------------------------------

def test_tract_length_scaling_monotonic():
    lengths = (21.0, 17.5, 14.1, 10.8, 8.5)
    tables = {}
    cents = {}
    for L in lengths:
        check(abs(pws.tract_scale(tract_len_cm=L) - 17.5 / L) < 1e-12,
              "tract_scale must equal 17.5/L for L=%.1f" % L)
        table, gains = pws.vowel_formant_table("아", tract_len_cm=L)
        tables[L] = table
        # bandwidths scale with the same factor as centres
        base = pws.VOWEL_FORMANTS["아"]
        for k in range(3):
            check(abs(table[k][1] - base[k][1] * (17.5 / L)) < 1e-9,
                  "bandwidth F%d must scale by 17.5/L at L=%.1f" % (k + 1, L))
        if L != 17.5:
            check(len(table) == 4 and len(gains) == 4,
                  "non-neutral tract must enable the F4 resonator at L=%.1f" % L)
        else:
            check(len(table) == 3 and len(gains) == 3,
                  "neutral 17.5 cm tract keeps the legacy 3-formant filter")
        pcm, lab = pws.synthesize(whisper_spec(tract_len_cm=L), "tr%.1f" % L)
        seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
        cs = [band_centroid(seg, fc * 0.8, fc * 1.25) for fc, _bw in table]
        for k, c in enumerate(cs):
            check(abs(c - table[k][0]) / table[k][0] < 0.08,
                  "L=%.1f F%d band centroid %.0f Hz must sit within 8%% of model %.0f Hz"
                  % (L, k + 1, c, table[k][0]))
        cents[L] = cs
    # as the tract shortens, F1/F2/F3 (and F4 where present) rise monotonically
    seq = [21.0, 17.5, 14.1, 10.8, 8.5]
    for k in range(3):
        vals = [cents[L][k] for L in seq]
        check(all(vals[i] < vals[i + 1] for i in range(len(vals) - 1)),
              "F%d band centroid must rise as tract shortens: %s"
              % (k + 1, [round(v) for v in vals]))
    f4 = [cents[L][3] for L in (21.0, 14.1, 10.8, 8.5)]
    check(all(f4[i] < f4[i + 1] for i in range(len(f4) - 1)),
          "F4 band centroid must rise as tract shortens: %s" % f4)
    metric("tract_f1_centroid_hz", [round(cents[L][0]) for L in seq])
    metric("tract_f2_centroid_hz", [round(cents[L][1]) for L in seq])
    metric("tract_f3_centroid_hz", [round(cents[L][2]) for L in seq])
    metric("tract_f4_centroid_hz", [round(x) for x in f4])

    # nonlinear F2..F4 compression (child/female option): F1 unchanged, F3 lower
    lin, _g = pws.vowel_formant_table("아", tract_len_cm=10.8, formant_nonlinear=False)
    nl, _g = pws.vowel_formant_table("아", tract_len_cm=10.8, formant_nonlinear=True)
    check(abs(lin[0][0] - nl[0][0]) < 1e-9, "nonlinear scaling must keep F1 unchanged")
    check(nl[2][0] < lin[2][0] and nl[1][0] < lin[1][0],
          "nonlinear scaling must lower F2/F3 at short tracts")
    pcm_l, lab_l = pws.synthesize(whisper_spec(tract_len_cm=10.8), "nl-lin")
    pcm_n, lab_n = pws.synthesize(whisper_spec(tract_len_cm=10.8, formant_nonlinear=True),
                                  "nl-nl")
    check(pcm_l != pcm_n and lab_l["formant_nonlinear"] is False
          and lab_n["formant_nonlinear"] is True, "nonlinear option must change audio")
    seg_n = T.vowel_seg(pcm_n, lab_n, trim_ms=10.0)
    c3_nl = band_centroid(seg_n, nl[2][0] * 0.8, nl[2][0] * 1.25)
    seg_l = T.vowel_seg(pcm_l, lab_l, trim_ms=10.0)
    c3_lin = band_centroid(seg_l, lin[2][0] * 0.8, lin[2][0] * 1.25)
    check(c3_nl < c3_lin, "measured F3 must be lower with nonlinear scaling")
    metric("tract_nonlinear_child_f3_hz", [round(lin[2][0]), round(nl[2][0])])
    metric("tract_nonlinear_f3_centroid_hz", [round(c3_lin), round(c3_nl)])

    # voiced path also follows the tract scale (F1/F2 centroids rise)
    v_small = pws.synthesize(base_spec(tract_len_cm=10.8), "v10")[0]
    v_large = pws.synthesize(base_spec(tract_len_cm=21.0), "v21")[0]
    lab_s = pws.synthesize(base_spec(tract_len_cm=10.8), "v10")[1]
    lab_g = pws.synthesize(base_spec(tract_len_cm=21.0), "v21")[1]
    seg_s = T.vowel_seg(v_small, lab_s, trim_ms=10.0)
    seg_g = T.vowel_seg(v_large, lab_g, trim_ms=10.0)
    check(band_centroid(seg_s, 900.0, 1700.0) > band_centroid(seg_g, 550.0, 950.0),
          "voiced F1 must rise for a shorter tract")


# --------------------------------------------------------------------------
# 3. lip_rounding: effective tract lengthening, stronger on rounded vowels
# --------------------------------------------------------------------------

def test_lip_rounding_lowers_formants():
    ratios = {}
    for vowel in ("아", "우"):
        prev = None
        shas = set()
        shifts = []
        base_pcm, base_lab = pws.synthesize(base_spec(vowel=vowel, lip_rounding=0.0), "lr")
        base_seg = T.vowel_seg(base_pcm, base_lab, trim_ms=10.0)
        base_tab, _g = pws.vowel_formant_table(vowel, lip_rounding=0.0)
        base_c2 = band_centroid(base_seg, base_tab[1][0] * 0.8, base_tab[1][0] * 1.25)
        for r in (0.0, 0.5, 1.0):
            pcm, lab = pws.synthesize(base_spec(vowel=vowel, lip_rounding=r), "lr")
            check(lab["lip_rounding"] == r, "lip_rounding label echo")
            shas.add(lab["wav_sha256"])
            seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
            tab, _g = pws.vowel_formant_table(vowel, lip_rounding=r)
            cs = [band_centroid(seg, fc * 0.8, fc * 1.25) for fc, _bw in tab[:3]]
            check(all(tab[k][0] < base_tab[k][0] for k in range(3)) == (r > 0.0),
                  "lip_rounding > 0 must lower model F1..F3 (%s r=%.1f)"
                  % (vowel, r))
            if prev is not None:
                for k in range(3):
                    check(cs[k] < prev[k],
                          "lip_rounding must lower %s F%d centroid: %.1f -> %.1f"
                          % (vowel, k + 1, prev[k], cs[k]))
            prev = cs
            shifts.append(cs[1] / base_c2)
        check(len(shas) == 3, "lip_rounding 0/0.5/1.0 must give 3 distinct WAVs")
        check(shifts[2] < 0.97, "lip_rounding 1.0 must lower F2 by >3%%")
        ratios[vowel] = [round(x, 3) for x in shifts]
        metric("lip_rounding_%s_f2_ratio" % ("a" if vowel == "아" else "u"), ratios[vowel])
    # stronger on the rounded vowel 우 than on 아
    check(ratios["우"][2] < ratios["아"][2],
          "lip_rounding must lower F2 more on 우 (%.3f) than on 아 (%.3f)"
          % (ratios["우"][2], ratios["아"][2]))


# --------------------------------------------------------------------------
# 4. nasality: ~275 Hz nasal pole + ~1 kHz antiresonance notch
# --------------------------------------------------------------------------

def test_nasality_low_resonance_and_notch():
    lows, notches, shas = [], [], set()
    for nas in (0.0, 0.5, 1.0):
        pcm, lab = pws.synthesize(base_spec(nasality=nas), "nas")
        check(lab["nasality"] == nas, "nasality label echo")
        seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
        low = T.band_fraction(seg, 220.0, 330.0, 60.0, 7800.0)
        notch = T.band_fraction(seg, 850.0, 1150.0, 60.0, 7800.0)
        lows.append(low)
        notches.append(notch)
        shas.add(lab["wav_sha256"])
    check(len(shas) == 3, "nasality 0/0.5/1.0 must give 3 distinct WAVs")
    check(lows[0] < lows[1] < lows[2],
          "nasal band (220-330 Hz) fraction must rise monotonically: %s"
          % [round(x, 4) for x in lows])
    check(lows[1] > 0.05 and lows[2] > 0.20,
          "nasality must add real low-band nasal energy: %s" % [round(x, 3) for x in lows])
    check(notches[2] < notches[1] < notches[0],
          "antiresonance notch band (850-1150 Hz) must fall monotonically: %s"
          % [round(x, 4) for x in notches])
    check(notches[2] < 0.7 * notches[0],
          "antiresonance notch must cut the 1 kHz band by >30%%: %s"
          % [round(x, 4) for x in notches])
    metric("nasality_low_band_frac", [round(x, 4) for x in lows])
    metric("nasality_notch_band_frac", [round(x, 4) for x in notches])

    # whisper (f0=null): nasal pole still appears and voicing stays ~0
    wlows = []
    worst = 0.0
    for nas in (0.0, 1.0):
        pcm, lab = pws.synthesize(whisper_spec(nasality=nas), "wnas")
        seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
        wlows.append(T.band_fraction(seg, 220.0, 330.0, 60.0, 7800.0))
        _, _, score, _ = T.voicing_score(seg, max_len=1024)
        worst = max(worst, score)
    check(wlows[1] > wlows[0] * 3.0 and wlows[1] > 0.01,
          "whisper + nasality must raise the low nasal band: %s" % wlows)
    check(worst < 0.25, "whisper + nasality must stay voiceless (%.3f)" % worst)
    metric("nasality_whisper_low_band_frac", [round(x, 4) for x in wlows])


# --------------------------------------------------------------------------
# 5. wall_loss: soft oral-wall bandwidth widening + high-band damping
# --------------------------------------------------------------------------

def test_wall_loss_f1_broadening_and_high_damping():
    # bandwidth widening factors: k(F1) > k(F2) > k(F3) > k(F4)
    b0, _g = pws.vowel_formant_table("아", wall_loss=0.0, tract_len_cm=14.1)
    b1, _g = pws.vowel_formant_table("아", wall_loss=1.0, tract_len_cm=14.1)
    ks = [(b1[k][1] / b0[k][1] - 1.0) for k in range(4)]
    check(all(abs(ks[k] - pws.WALL_LOSS_K_BAND[k]) < 1e-9 for k in range(4)),
          "wall_loss bandwidth factors must match k_band: %s" % ks)
    check(ks[0] > ks[1] > ks[2] > ks[3] > 0.0,
          "wall_loss must widen F1 > F2 > F3 > F4: %s" % ks)
    check(abs(b1[0][1] / b0[0][1] - 2.0) < 1e-9,
          "wall_loss=1.0 must double the F1 bandwidth (got %.3f)" % (b1[0][1] / b0[0][1]))
    # centres untouched by wall_loss alone
    check(all(abs(b1[k][0] - b0[k][0]) < 1e-9 for k in range(4)),
          "wall_loss must not move formant centres")

    # voiced fixture: F1 sharpness (narrow/wide F1 band) falls, highs fall
    sharps, highs, shas = [], [], set()
    for wl in (0.0, 0.35, 0.5, 1.0):
        pcm, lab = pws.synthesize(base_spec(wall_loss=wl), "wl")
        check(lab["wall_loss"] == wl, "wall_loss label echo")
        shas.add(lab["wav_sha256"])
        seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
        f1 = pws.VOWEL_FORMANTS["아"][0][0]
        sharps.append(peak_ratio_f1(seg, f1))
        highs.append(T.band_fraction(seg, 3500.0, 7800.0, 60.0, 7800.0))
    check(len(shas) == 4, "wall_loss 0/0.35/0.5/1.0 must give 4 distinct WAVs")
    check(sharps[0] > sharps[1] > sharps[2] > sharps[3],
          "F1 sharpness must fall monotonically with wall_loss: %s"
          % [round(x, 3) for x in sharps])
    check(sharps[3] < 0.85 * sharps[0],
          "wall_loss=1.0 must broaden F1 (sharpness %.3f vs %.3f)" % (sharps[3], sharps[0]))
    check(highs[3] < 0.6 * highs[0],
          "wall_loss=1.0 must damp the 3.5-7.8 kHz band: %.4f vs %.4f"
          % (highs[3], highs[0]))
    check(all(highs[i] > highs[i + 1] for i in range(3)),
          "high-band energy must fall monotonically: %s" % [round(x, 4) for x in highs])
    metric("wall_loss_f1_sharpness", [round(x, 3) for x in sharps])
    metric("wall_loss_voiced_highband_frac", [round(x, 4) for x in highs])

    # whisper fixture: same direction (high band damped, F1 broadened)
    wsh, whh = [], []
    for wl in (0.0, 1.0):
        pcm, lab = pws.synthesize(whisper_spec(wall_loss=wl), "wwl")
        seg = T.vowel_seg(pcm, lab, trim_ms=10.0)
        wsh.append(peak_ratio_f1(seg, 800.0))
        whh.append(T.band_fraction(seg, 3500.0, 7800.0, 60.0, 7800.0))
    check(wsh[1] < 0.85 * wsh[0],
          "whisper F1 sharpness must fall with wall_loss: %.3f -> %.3f" % tuple(wsh))
    check(whh[1] < 0.7 * whh[0],
          "whisper high band must fall with wall_loss: %.4f -> %.4f" % tuple(whh))
    metric("wall_loss_whisper_highband_frac", [round(x, 4) for x in whh])


# --------------------------------------------------------------------------
# 6. jitter / shimmer on the voiced glottal source
# --------------------------------------------------------------------------

def test_jitter_shimmer_voiced_source():
    pcm0, lab0 = pws.synthesize(base_spec(jitter=0.0, shimmer=0.0), "js0")
    seg0 = T.vowel_seg(pcm0, lab0, trim_ms=10.0)
    _, _, v0, _ = T.voicing_score(seg0)
    cv0 = block_cv(seg0)

    # jitter 0.05 (max range): period perturbation destroys harmonic coherence
    pcm_j, lab_j = pws.synthesize(base_spec(jitter=0.05, shimmer=0.0), "jsj")
    check(lab_j["jitter"] == 0.05, "jitter label echo")
    seg_j = T.vowel_seg(pcm_j, lab_j, trim_ms=10.0)
    _, _, vj, _ = T.voicing_score(seg_j)
    check(lab_j["wav_sha256"] != lab0["wav_sha256"], "jitter must change the WAV")
    check(vj < 0.5 * v0,
          "jitter 0.05 must cut the harmonic voicing coherence: %.3f -> %.3f" % (v0, vj))

    # shimmer 0.30 (max range): cycle-amplitude variation raises block RMS CV
    pcm_s, lab_s = pws.synthesize(base_spec(jitter=0.0, shimmer=0.30), "jss")
    check(lab_s["shimmer"] == 0.30, "shimmer label echo")
    seg_s = T.vowel_seg(pcm_s, lab_s, trim_ms=10.0)
    cvs = block_cv(seg_s)
    check(lab_s["wav_sha256"] != lab0["wav_sha256"], "shimmer must change the WAV")
    check(cvs > 1.4 * cv0,
          "shimmer 0.30 must raise the 20 ms block RMS CV: %.4f -> %.4f" % (cv0, cvs))
    metric("jitter_voicing_score", [round(v0, 4), round(vj, 4)])
    metric("shimmer_block_rms_cv", [round(cv0, 4), round(cvs, 4)])

    # deterministic from the seed
    pcm_j2, lab_j2 = pws.synthesize(base_spec(jitter=0.05, shimmer=0.0), "jsj")
    check(pcm_j2 == pcm_j and lab_j2 == lab_j, "jitter/shimmer must be seed-deterministic")

    # pure whisper (f0=null) has no vocal-fold periodicity -> jitter/shimmer no-op
    pw0, _lw0 = pws.synthesize(whisper_spec(jitter=0.0, shimmer=0.0), "wjs")
    pw1, lw1 = pws.synthesize(whisper_spec(jitter=0.05, shimmer=0.30), "wjs")
    check(pw0 == pw1, "whisper (f0=null) has no glottal period: jitter/shimmer are no-ops")
    check(lw1["jitter"] == 0.05 and lw1["shimmer"] == 0.30,
          "whisper label still records the requested jitter/shimmer values")


# --------------------------------------------------------------------------
# 7. five demographic presets + all-demographics CLI
# --------------------------------------------------------------------------

def test_demographic_presets_and_cli():
    P = pws.DEMOGRAPHIC_PRESETS
    check(tuple(P) == pws.DEMOGRAPHIC_GROUPS and
          pws.DEMOGRAPHIC_GROUPS == ("adult_male", "adult_female", "child",
                                     "elder_male", "elder_female"),
          "5 demographic groups in fixed order")
    expect_L = {"adult_male": 17.5, "adult_female": 14.1, "child": 10.8,
                "elder_male": 17.8, "elder_female": 14.5}
    expect_f0 = {"adult_male": 120.0, "adult_female": 215.0, "child": 300.0,
                 "elder_male": 112.0, "elder_female": 180.0}
    for g, prof in P.items():
        check(prof["tract_len_cm"] == expect_L[g], "%s tract_len_cm" % g)
        check(abs(prof["f0_hz"] - expect_f0[g]) < 1e-9, "%s f0_hz" % g)
        check(0.2 <= prof["wall_loss"] <= 0.5, "%s wall_loss active in preset" % g)
        check(0.0 <= prof["jitter"] <= pws.JITTER_MAX, "%s jitter range" % g)
        check(0.0 <= prof["shimmer"] <= pws.SHIMMER_MAX, "%s shimmer range" % g)
    check(P["child"]["breath_ratio"] < P["adult_female"]["breath_ratio"]
          < P["elder_female"]["breath_ratio"], "breathiness child < female < elder")
    check(P["adult_female"]["spectral_tilt"] > P["adult_male"]["spectral_tilt"],
          "female tilt brighter than male")
    check(P["elder_male"]["tempo"] == 1.18 and P["elder_female"]["tempo"] == 1.18,
          "elder tempo must be 1.18 (duration multiplier)")
    for adult, elder in (("adult_male", "elder_male"), ("adult_female", "elder_female")):
        check(P[elder]["jitter"] > 2.0 * P[adult]["jitter"], "%s jitter increased" % elder)
        check(P[elder]["shimmer"] > 2.0 * P[adult]["shimmer"], "%s shimmer increased" % elder)
        check(P[elder]["breath_ratio"] > P[adult]["breath_ratio"], "%s breathier" % elder)
        check(P[elder]["spectral_tilt"] < P[adult]["spectral_tilt"],
              "%s tilt ages darker" % elder)
        check(P[elder]["wall_loss"] > P[adult]["wall_loss"],
              "%s wall_loss stronger" % elder)

    with tempfile.TemporaryDirectory() as tmp:
        out_a = Path(tmp) / "a"
        out_b = Path(tmp) / "b"
        for out in (out_a, out_b):
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pws.main(["--preset", "all-demographics", "--count", "2",
                               "--seed", "20261230", "--out-dir", str(out), "--wav"])
            check(rc == 0, "all-demographics CLI must exit 0")
        txt_a = (out_a / "labels.jsonl").read_text(encoding="utf-8")
        txt_b = (out_b / "labels.jsonl").read_text(encoding="utf-8")
        check(txt_a == txt_b, "all-demographics JSONL must be byte-identical across runs")
        labels = [json.loads(ln) for ln in txt_a.splitlines() if ln.strip()]
        check(len(labels) == 10, "5 groups x count 2 = 10 samples, got %d" % len(labels))
        items = pws.generate_demographics_dataset(2, base_seed=20261230)
        check([it["label"] for it in items] == labels,
              "in-memory all-demographics labels must equal the CLI JSONL")
        seen = {}
        for lab in labels:
            g = lab["age_group"]
            check(g in pws.DEMOGRAPHIC_GROUPS, "age_group label")
            check(lab["preset"] == "all-demographics", "preset label")
            check(lab["tract_len_cm"] == P[g]["tract_len_cm"], "label tract_len_cm")
            check(lab["wall_loss"] == P[g]["wall_loss"], "label wall_loss")
            check(lab["jitter"] == P[g]["jitter"] and lab["shimmer"] == P[g]["shimmer"],
                  "label jitter/shimmer")
            check(lab["lip_rounding"] == 0.0 and lab["nasality"] == 0.0,
                  "label lip_rounding/nasality")
            check(lab["tempo"] == P[g]["tempo"], "label tempo")
            wav = out_a / (lab["sample_id"] + ".wav")
            check(wav.exists(), "wav written for %s" % lab["sample_id"])
            check(wav.read_bytes() == (out_b / (lab["sample_id"] + ".wav")).read_bytes(),
                  "wav bytes deterministic for %s" % lab["sample_id"])
            seen.setdefault(lab["demographic_index"], {})[g] = lab
        check(sorted(seen) == [0, 1], "two matched indices expected")
        for idx, by_g in seen.items():
            seeds = {l["seed"] for l in by_g.values()}
            vowels = {l["vowel"] for l in by_g.values()}
            check(len(seeds) == 1 and len(vowels) == 1,
                  "matched index %d must share seed and syllable across groups" % idx)
            check(len({l["wav_sha256"] for l in by_g.values()}) == 5,
                  "index %d: 5 groups must give 5 distinct WAVs" % idx)
            durs = {g: by_g[g]["duration_ms"] for g in by_g}
            check(durs["elder_male"] > durs["adult_male"] * 1.1
                  and durs["elder_female"] > durs["adult_female"] * 1.1,
                  "elder tempo 1.18 must lengthen samples: %s" % durs)

        # measured acoustics of the matched samples
        cents = {}
        by_group = {}
        for it in items:
            lab = it["label"]
            g = lab["age_group"]
            seg = T.vowel_seg(it["pcm"], lab, trim_ms=10.0)
            by_group.setdefault(g, []).append((lab, seg))
            if lab["demographic_index"] == 0 and g in ("adult_male", "adult_female", "child"):
                pows, df = T.power_spectrum(seg)
                num = sum(k * df * v for k, v in enumerate(pows) if 60.0 <= k * df <= 7800.0)
                den = sum(v for k, v in enumerate(pows) if 60.0 <= k * df <= 7800.0)
                cents[g] = num / max(den, 1e-30)
        check(cents["child"] > cents["adult_female"] > cents["adult_male"],
              "spectral centroid must order child > female > male: %s"
              % {k: round(v) for k, v in cents.items()})
        metric("demographics_centroid_hz", {k: round(v) for k, v in cents.items()})
        metric("demographics_samples", len(labels))
        # per-group F0 (restricted-lag autocorrelation) within 5% of the preset
        for g, pairs in by_group.items():
            errs, rs = [], []
            for lab, seg in pairs:
                fe, r = f0_near(seg, expect_f0[g])
                errs.append(abs(fe - expect_f0[g]) / expect_f0[g])
                rs.append(r)
            check(max(errs) < 0.05,
                  "%s F0 estimate must sit within 5%% of %.0f Hz (max err %.3f)"
                  % (g, expect_f0[g], max(errs)))
            check(min(rs) > 0.3, "%s voiced autocorrelation %.2f too low" % (g, min(rs)))
            metric("demographics_f0_%s" % g, round(expect_f0[g] * (1.0 - errs[0]), 1))
        # elder vs adult (same sex, matched sample): rougher voice (more shimmer CV,
        # lower harmonic coherence) and slower
        for adult, elder in (("adult_male", "elder_male"),
                             ("adult_female", "elder_female")):
            lab_a, seg_a = by_group[adult][0]
            lab_e, seg_e = by_group[elder][0]
            _, _, va, _ = T.voicing_score(seg_a)
            _, _, ve, _ = T.voicing_score(seg_e)
            check(ve < va, "elder %s voicing coherence %.3f must fall below %s %.3f"
                  % (elder, ve, adult, va))
            if elder == "elder_male":
                check(block_cv(seg_e) > 1.2 * block_cv(seg_a),
                      "elder_male block RMS CV %.3f must exceed adult_male %.3f"
                      % (block_cv(seg_e), block_cv(seg_a)))
        metric("elder_voicing_drop", {
            "m": [round(T.voicing_score(by_group[g][0][1])[2], 3)
                  for g in ("adult_male", "elder_male")],
            "f": [round(T.voicing_score(by_group[g][0][1])[2], 3)
                  for g in ("adult_female", "elder_female")]})

        # --age-group single profile + --whisper combination
        out_c = Path(tmp) / "c"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = pws.main(["--age-group", "elder_female", "--whisper", "--count", "1",
                           "--seed", "7", "--out-dir", str(out_c)])
        check(rc == 0, "--age-group CLI must exit 0")
        rows = [json.loads(ln) for ln in
                (out_c / "labels.jsonl").read_text(encoding="utf-8").splitlines()]
        check(len(rows) == 1 and rows[0]["age_group"] == "elder_female",
              "--age-group elder_female single row")
        check(rows[0]["f0_hz"] is None and rows[0]["breath_ratio"] == 1.0,
              "--whisper must force voiceless whisper")
        check(rows[0]["tract_len_cm"] == 14.5 and rows[0]["wall_loss"] == 0.5
              and rows[0]["jitter"] == 0.022,
              "--whisper keeps the demographic anatomy metadata")
        # CLI anatomy override on the single group
        out_d = Path(tmp) / "d"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = pws.main(["--age-group", "adult_male", "--tract-len-cm", "15.0",
                           "--wall-loss", "0.6", "--lip-rounding", "0.3",
                           "--nasality", "0.2", "--jitter", "0.01", "--shimmer", "0.05",
                           "--count", "1", "--seed", "7", "--out-dir", str(out_d)])
        check(rc == 0, "CLI anatomy override must exit 0")
        row = json.loads((out_d / "labels.jsonl").read_text(encoding="utf-8").splitlines()[0])
        check(row["tract_len_cm"] == 15.0 and row["wall_loss"] == 0.6
              and row["lip_rounding"] == 0.3 and row["nasality"] == 0.2
              and row["jitter"] == 0.01 and row["shimmer"] == 0.05,
              "CLI anatomy overrides must reach the label: %r"
              % {k: row[k] for k in ("tract_len_cm", "wall_loss", "lip_rounding")})


# --------------------------------------------------------------------------
# 8. pure whisper (f0=0/null) x 5 demographics stays voiceless
# --------------------------------------------------------------------------

def test_pure_whisper_times_five_groups():
    items = pws.generate_demographics_dataset(2, whisper=True)
    check(len(items) == 10, "5 groups x 2 whisper samples = 10")
    worst = 0.0
    shas = {}
    for it in items:
        lab = it["label"]
        check(lab["f0_hz"] is None and lab["breath_ratio"] == 1.0,
              "whisper x %s must be f0=null / breath_ratio=1.0" % lab["age_group"])
        check(lab["whisper"] is True, "whisper flag label")
        seg = T.vowel_seg(it["pcm"], lab, trim_ms=10.0)
        _, _, score, _ = T.voicing_score(seg, max_len=1024)
        worst = max(worst, score)
        shas.setdefault(lab["demographic_index"], set()).add(lab["wav_sha256"])
    check(worst < 0.25, "worst whisper voicing across 5 groups %.3f must be < 0.25" % worst)
    check(all(len(v) == 5 for v in shas.values()),
          "5 demographic whispers must still differ per group: %s" % shas)
    again = pws.generate_demographics_dataset(2, whisper=True)
    for a, b in zip(items, again):
        check(a["pcm"] == b["pcm"] and a["label"] == b["label"],
              "whisper x demographics must be deterministic")
    metric("whisper_x5_worst_voicing", round(worst, 4))

    # the legacy v1 pure_whisper_no_f0 preset is untouched by v4
    legacy = pws.generate_dataset("pure_whisper_no_f0", 2, base_seed=31337)
    for it in legacy:
        check(it["label"]["f0_hz"] is None and it["label"]["age_group"] is None
              and it["label"]["tract_len_cm"] == 17.5 and it["label"]["wall_loss"] == 0.0,
              "legacy pure_whisper labels keep neutral v4 metadata")
        seg = T.vowel_seg(it["pcm"], it["label"], trim_ms=10.0)
        _, _, score, _ = T.voicing_score(seg, max_len=1024)
        check(score < 0.25, "legacy whisper preset stays voiceless (%.3f)" % score)


# --------------------------------------------------------------------------
# 9. determinism + local public-safety scan (0 hits, no WAV in the folder)
# --------------------------------------------------------------------------

def test_v4_determinism_and_public_safety():
    kw = dict(base_spec(tract_len_cm=14.1, lip_rounding=0.2, nasality=0.1, jitter=0.02,
                        shimmer=0.15, wall_loss=0.4))
    a = pws.synthesize(dict(kw), "det")
    b = pws.synthesize(dict(kw), "det")
    check(a[0] == b[0] and a[1] == b[1], "v4 anatomy synthesis must be seed-deterministic")

    email = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
    home = re.compile(r"Users[/\\]+kiexp", re.IGNORECASE)
    hits = 0
    nfiles = 0
    for p in sorted(HERE.rglob("*")):
        if not p.is_file() or p.suffix not in (".py", ".md", ".json"):
            continue
        nfiles += 1
        text = p.read_text(encoding="utf-8")
        for m in email.finditer(text):
            if "noreply" in m.group(0).lower():
                continue
            hits += 1
        hits += len(home.findall(text))
    check(nfiles >= 7, "expected at least 7 scanned files, got %d" % nfiles)
    check(hits == 0, "public-safety marker hits in experiment folder: %d" % hits)
    wavs = [p.name for p in HERE.rglob("*") if p.suffix.lower() == ".wav"]
    check(len(wavs) == 0, "no WAV may be committed here: %s" % wavs)
    metric("v4_local_public_safety_hits", hits)
    metric("v4_wav_files_in_folder", len(wavs))


TESTS = [
    test_neutral_default_byte_identical,
    test_tract_length_scaling_monotonic,
    test_lip_rounding_lowers_formants,
    test_nasality_low_resonance_and_notch,
    test_wall_loss_f1_broadening_and_high_damping,
    test_jitter_shimmer_voiced_source,
    test_demographic_presets_and_cli,
    test_pure_whisper_times_five_groups,
    test_v4_determinism_and_public_safety,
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
