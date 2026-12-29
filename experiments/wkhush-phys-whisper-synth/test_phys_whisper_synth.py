#!/usr/bin/env python3
"""Contract tests for phys_whisper_synth.py (pure stdlib, no arguments).

Run:  python test_phys_whisper_synth.py

Contract checks (all deterministic, fixed seeds):
  1. pure_whisper_no_f0 : voicing score ~0 => F0 = 0 (no glottal periodicity),
                          low band (60-300 Hz) power fraction dropped >= 10 dB
                          vs the voiced control, formant peak preserved.
  2. breathy_voiced     : high-band (3500-7800 Hz) breath fraction rises
                          monotonically with breath_ratio 0.0 -> 1.0.
  3. equal_rms          : constant-energy formant transition keeps 40 ms
                          block RMS deviation < 0.5 dB and both halves matched
                          while a 24-band Hellinger distance between halves
                          stays well above the wkhush strict threshold 0.32.
  4. weak consonant     : closure silence (all-zero) -> phase-0 burst ->
                          aspiration ramp -> vowel three-stage signature.
  5. strength ladder    : normal > weak > ultra_weak burst level.
  6. coda               : silent coda closure then weak coda burst.
  7. background noise   : optional low-band car/road noise SNR mix is present
                          in the closure region and low-band dominated.
  8. label schema       : required ground-truth keys, preset ranges, timing
                          arithmetic and JSONL round trip.
  9. determinism        : identical seed => identical WAV bytes / JSONL.
"""

import hashlib
import json
import math
import sys
import tempfile
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import phys_whisper_synth as pws  # noqa: E402

SR = pws.SR
REQUIRED_LABEL_KEYS = (
    "t0_ms", "closure_ms", "burst_ms", "vowel_ms", "f0_hz", "breath_ratio",
    "strength", "vowel", "consonant_class", "equal_rms", "seed",
)


# --------------------------------------------------------------------------
# Analysis helpers (pure Python)
# --------------------------------------------------------------------------

def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


def rms(x):
    if not x:
        return 0.0
    return math.sqrt(sum(v * v for v in x) / len(x))


def db20(x):
    return 20.0 * math.log10(max(x, 1e-12))


def region(pcm, start_ms, end_ms):
    i0 = int(round(start_ms * SR / 1000.0))
    i1 = int(round(end_ms * SR / 1000.0))
    i0 = max(0, min(len(pcm), i0))
    i1 = max(i0, min(len(pcm), i1))
    return [v / 32768.0 for v in pcm[i0:i1]]


def vowel_seg(pcm, label, trim_ms=10.0):
    return region(pcm, label["vowel_onset_ms"] + trim_ms, label["vowel_end_ms"] - trim_ms)


def _fft(x):
    n = len(x)
    j = 0
    a = [complex(v) for v in x]
    for i in range(1, n):
        bit = n >> 1
        while j & bit:
            j ^= bit
            bit >>= 1
        j ^= bit
        if i < j:
            a[i], a[j] = a[j], a[i]
    length = 2
    while length <= n:
        ang = -2.0 * math.pi / length
        wlen = complex(math.cos(ang), math.sin(ang))
        half = length >> 1
        for i in range(0, n, length):
            w = 1 + 0j
            for k in range(half):
                u = a[i + k]
                v = a[i + k + half] * w
                a[i + k] = u + v
                a[i + k + half] = u - v
                w *= wlen
        length <<= 1
    return a


def power_spectrum(seg):
    """Hann-windowed power spectrum (largest power of two <= len(seg))."""
    n = 1
    while n * 2 <= len(seg):
        n <<= 1
    x = seg[:n]
    w = [0.5 - 0.5 * math.cos(2.0 * math.pi * i / max(1, n - 1)) for i in range(n)]
    X = _fft([x[i] * w[i] for i in range(n)])
    pows = [X[k].real * X[k].real + X[k].imag * X[k].imag for k in range(n // 2 + 1)]
    return pows, SR / float(n)


def band_power(pows, df, lo, hi):
    return sum(v for k, v in enumerate(pows) if lo <= k * df < hi)


def band_fraction(seg, lo, hi, total_lo=50.0, total_hi=7800.0):
    pows, df = power_spectrum(seg)
    tot = band_power(pows, df, total_lo, total_hi)
    return band_power(pows, df, lo, hi) / max(tot, 1e-30)


def _acf_at(x, lag):
    n = len(x)
    s = 0.0
    e1 = 0.0
    e2 = 0.0
    for i in range(n - lag):
        a = x[i]
        b = x[i + lag]
        s += a * b
        e1 += a * a
        e2 += b * b
    return s / math.sqrt(e1 * e2 + 1e-30)


def voicing_score(seg, fmin=60.0, fmax=400.0, max_len=2048):
    """Harmonic autocorrelation voicing score.

    Find the best normalised autocorrelation lag r1 in [SR/fmax, SR/fmin];
    the score is r1 * max(0, r(2*lag)). A periodic voiced signal scores ~0.9+;
    band-limited whisper noise scores < 0.2. F0 estimate = SR / best_lag.
    """
    x = seg[:max_len]
    m = sum(x) / len(x)
    x = [v - m for v in x]
    n = len(x)
    lo = int(SR / fmax)
    hi = int(SR / fmin)
    best_lag = lo
    best_r = -2.0
    for lag in range(lo, hi + 1):
        r = _acf_at(x, lag)
        if r > best_r:
            best_r = r
            best_lag = lag
    lag2 = best_lag * 2
    r2 = _acf_at(x, lag2) if lag2 < n // 2 else 0.0
    return best_r, max(0.0, r2), best_r * max(0.0, r2), SR / float(best_lag)


def hellinger24(seg_a, seg_b):
    """24 log-spaced band (200-7800 Hz) Hellinger distance (wkhush style)."""
    nbands = 24
    lo = 200.0
    hi = 7800.0
    edges = [lo * (hi / lo) ** (i / float(nbands)) for i in range(nbands + 1)]
    pa, dfa = power_spectrum(seg_a)
    pb, dfb = power_spectrum(seg_b)
    ba = [band_power(pa, dfa, edges[i], edges[i + 1]) for i in range(nbands)]
    bb = [band_power(pb, dfb, edges[i], edges[i + 1]) for i in range(nbands)]
    ta = sum(ba) or 1.0
    tb = sum(bb) or 1.0
    return math.sqrt(max(0.0, 1.0 - sum(
        math.sqrt((ba[i] / ta) * (bb[i] / tb)) for i in range(nbands))))


def block_rms_db(seg, block_ms=40.0):
    bl = int(round(block_ms * SR / 1000.0))
    vals = [db20(rms(seg[i:i + bl])) for i in range(0, len(seg) - bl + 1, bl)]
    return vals


# --------------------------------------------------------------------------
# Fixed synthetic fixtures (deterministic seeds)
# --------------------------------------------------------------------------

WHISPER_FIXTURE = dict(
    preset="pure_whisper_no_f0", seed=900001, vowel="아", vowel2=None,
    consonant=None, coda=None, strength="normal", f0_hz=None,
    breath_ratio=1.0, equal_rms=False, vowel_ms=240.0)

VOICED_FIXTURE = dict(
    preset="breathy_voiced", seed=900002, vowel="아", vowel2=None,
    consonant=None, coda=None, strength="normal", f0_hz=120.0,
    breath_ratio=0.0, equal_rms=False, vowel_ms=240.0)

EQ_FIXTURE = dict(
    preset="weak_consonant_t0", seed=424242, vowel="아", vowel2="이",
    consonant="ㄱ", coda=None, strength="weak", f0_hz=130.0,
    breath_ratio=0.30, equal_rms=True, vowel_ms=260.0, snr_db=None)

METRICS = []


def metric(name, value):
    METRICS.append((name, value))


# --------------------------------------------------------------------------
# Contract tests
# --------------------------------------------------------------------------

def test_pure_whisper_no_f0():
    pcm_w, lw = pws.synthesize(WHISPER_FIXTURE, "whisper-fixture")
    pcm_v, lv = pws.synthesize(VOICED_FIXTURE, "voiced-fixture")
    check(lw["f0_hz"] is None, "whisper fixture f0_hz must be null")
    check(lw["breath_ratio"] == 1.0, "whisper fixture breath_ratio must be 1.0")
    check(lv["f0_hz"] == 120.0, "voiced fixture f0_hz must be 120.0")

    seg_w = vowel_seg(pcm_w, lw)
    seg_v = vowel_seg(pcm_v, lv)
    r1w, r2w, score_w, _ = voicing_score(seg_w)
    r1v, r2v, score_v, f0_est = voicing_score(seg_v)
    metric("whisper_voicing_score", round(score_w, 4))
    metric("voiced_voicing_score", round(score_v, 4))
    metric("voiced_f0_est_hz", round(f0_est, 1))
    check(score_w < 0.20, "whisper voicing score %.3f must be < 0.20 (F0=0)" % score_w)
    check(score_v > 0.70, "voiced voicing score %.3f must be > 0.70" % score_v)
    check(abs(f0_est - 120.0) / 120.0 < 0.05,
          "voiced F0 estimate %.1f must be within 5%% of 120 Hz" % f0_est)

    low_w = band_fraction(seg_w, 60.0, 300.0)
    low_v = band_fraction(seg_v, 60.0, 300.0)
    drop_db = 10.0 * math.log10(low_v / max(low_w, 1e-30))
    metric("low_band_frac_voiced_db", round(10.0 * math.log10(low_v), 2))
    metric("low_band_frac_whisper_db", round(10.0 * math.log10(max(low_w, 1e-30)), 2))
    metric("low_band_drop_db", round(drop_db, 2))
    check(drop_db >= 10.0,
          "low-band drop %.1f dB (whisper vs voiced) must be >= 10 dB" % drop_db)

    # Formant peak preserved in whisper: spectral peak near F1 (800 Hz) or
    # F2 (1200 Hz) of /a/, with strong peak-to-median prominence and the F1
    # band holding a substantial part of the power.
    pows, df = power_spectrum(seg_w)
    ks = [(k * df, v) for k, v in enumerate(pows) if 150.0 <= k * df <= 3500.0]
    vals = sorted(v for _, v in ks)
    med = vals[len(vals) // 2]
    peak_hz, peak_v = max(ks, key=lambda x: x[1])
    prom_db = 10.0 * math.log10(peak_v / max(med, 1e-30))
    f1_frac = band_fraction(seg_w, 800.0 * 0.85, 800.0 * 1.15, 50.0, 7800.0)
    metric("whisper_peak_hz", round(peak_hz, 1))
    metric("whisper_peak_prominence_db", round(prom_db, 1))
    metric("whisper_f1_band_frac", round(f1_frac, 3))
    near_f1 = abs(peak_hz - 800.0) <= 800.0 * 0.20
    near_f2 = abs(peak_hz - 1200.0) <= 1200.0 * 0.20
    check(near_f1 or near_f2,
          "whisper spectral peak %.1f Hz must sit near F1 800 or F2 1200 Hz" % peak_hz)
    check(prom_db >= 6.0, "whisper peak prominence %.1f dB must be >= 6 dB" % prom_db)
    check(f1_frac >= 0.10, "whisper F1-band fraction %.3f must be >= 0.10" % f1_frac)


def test_whisper_all_vowels_voiceless():
    # Every Korean vowel under pure_whisper_no_f0 preset stays voiceless.
    worst = 0.0
    for i, vowel in enumerate(pws.VOWELS):
        spec = dict(WHISPER_FIXTURE)
        spec["vowel"] = vowel
        spec["seed"] = 900100 + i
        pcm, label = pws.synthesize(spec, "whisper-vowel-%d" % i)
        _, _, score, _ = voicing_score(vowel_seg(pcm, label), max_len=1024)
        worst = max(worst, score)
    metric("whisper_all_vowels_worst_voicing", round(worst, 4))
    check(worst < 0.25, "worst whisper voicing score over 7 vowels %.3f >= 0.25" % worst)


def test_breathy_voiced_highband_monotonic():
    ratios = []
    for br in (0.0, 0.35, 0.55, 0.75, 1.0):
        spec = dict(preset="breathy_voiced", seed=777, vowel="아", vowel2=None,
                    consonant=None, coda=None, strength="normal",
                    f0_hz=(130.0 if br < 1.0 else None), breath_ratio=br,
                    equal_rms=False, vowel_ms=240.0)
        pcm, label = pws.synthesize(spec, "breath-%0.2f" % br)
        seg = vowel_seg(pcm, label)
        hs = band_fraction(seg, 3500.0, 7800.0, 100.0, 7800.0)
        ratios.append(hs)
    metric("breath_highband_fractions", [round(r, 5) for r in ratios])
    check(ratios[0] < 0.002, "breath_ratio 0.0 high band must stay silent (<0.002)")
    for i in range(1, len(ratios)):
        check(ratios[i] > ratios[i - 1] * 1.05,
              "high-band breath fraction not strictly increasing at step %d: %s"
              % (i, ratios))
    check(ratios[-1] > 0.03, "pure whisper high-band fraction %.4f too small" % ratios[-1])


def test_equal_rms_transition():
    pcm, label = pws.synthesize(EQ_FIXTURE, "eq-fixture")
    check(label["equal_rms"] is True, "fixture equal_rms label must be true")
    check(label["vowel2"] == "이", "fixture vowel2 label must be the glide target")
    seg = vowel_seg(pcm, label, trim_ms=10.0)
    blocks = block_rms_db(seg, 40.0)
    check(len(blocks) >= 4, "need at least 4 40 ms blocks, got %d" % len(blocks))
    mean_db = sum(blocks) / len(blocks)
    dev = max(abs(v - mean_db) for v in blocks)
    half = len(seg) // 2
    r1 = rms(seg[:half])
    r2 = rms(seg[half:])
    half_diff = abs(db20(r1) - db20(r2))
    metric("equal_rms_40ms_block_max_dev_db", round(dev, 3))
    metric("equal_rms_half_rms_diff_db", round(half_diff, 3))
    metric("equal_rms_blocks", len(blocks))
    check(dev < 0.5, "equal_rms 40 ms block RMS deviation %.3f dB must be < 0.5 dB" % dev)
    check(half_diff < 0.5, "equal_rms half RMS difference %.3f dB must be < 0.5 dB" % half_diff)

    # Spectral shape must actually change across the transition: Hellinger
    # distance between halves (24 log bands 200-7800 Hz, wkhush metric).
    h_trans = hellinger24(seg[:half], seg[half:])
    metric("equal_rms_hellinger_halves", round(h_trans, 4))
    check(h_trans > 0.32,
          "transition Hellinger %.3f must exceed the wkhush strict 0.32" % h_trans)

    # Stationary control (same vowel, no glide): spectral change is much lower.
    ctrl = dict(EQ_FIXTURE)
    ctrl["vowel2"] = "아"
    ctrl["seed"] = 424245
    pcm_c, label_c = pws.synthesize(ctrl, "eq-control")
    seg_c = vowel_seg(pcm_c, label_c, trim_ms=10.0)
    half_c = len(seg_c) // 2
    h_ctrl = hellinger24(seg_c[:half_c], seg_c[half_c:])
    metric("equal_rms_hellinger_stationary_control", round(h_ctrl, 4))
    check(h_trans > 2.0 * h_ctrl,
          "transition Hellinger %.3f must clearly exceed stationary control %.3f"
          % (h_trans, h_ctrl))


def test_weak_consonant_three_stage():
    pcm, label = pws.synthesize(EQ_FIXTURE, "stage-fixture")
    check(20.0 <= label["closure_ms"] <= 80.0,
          "closure_ms %.1f must be in 20-80 ms" % label["closure_ms"])
    check(label["consonant_class"] == "plosive_lax", "fixture class must be plosive_lax")
    check(abs(label["t0_ms"] - (label["lead_ms"] + label["closure_ms"])) < 0.11,
          "t0_ms must equal lead_ms + closure_ms")

    closure = region(pcm, label["lead_ms"], label["t0_ms"])
    check(len(closure) > 0, "closure region must not be empty")
    check(all(v == 0.0 for v in closure),
          "closure silence must be exact digital zero without background noise")

    t0 = label["t0_ms"]
    burst_end = t0 + label["burst_ms"]
    burst = region(pcm, t0, burst_end)
    asp = region(pcm, burst_end, label["vowel_onset_ms"])
    vow = vowel_seg(pcm, label)
    b_rms = rms(burst)
    a_rms = rms(asp)
    v_rms = rms(vow)
    metric("stage_closure_rms", round(rms(closure), 5))
    metric("stage_burst_rms", round(b_rms, 5))
    metric("stage_aspiration_rms", round(a_rms, 5))
    metric("stage_vowel_rms", round(v_rms, 4))
    check(b_rms > 0.01, "burst RMS %.4f must be clearly audible" % b_rms)
    check(a_rms > 0.005, "aspiration RMS %.4f must be present" % a_rms)
    check(3.0 <= label["burst_ms"] <= 25.0,
          "plosive burst_ms %.1f must be a short micro burst" % label["burst_ms"])
    check(label["aspiration_ms"] >= 5.0,
          "weak onset needs an aspiration transition after the burst")

    # Phase-0 release: the first 1 ms carries the strongest part of the burst.
    first_ms = region(pcm, t0, t0 + 1.0)
    ratio = rms(first_ms) / max(b_rms, 1e-9)
    metric("stage_burst_first1ms_over_burst_rms", round(ratio, 2))
    check(ratio > 1.3, "burst must start at phase 0 with a sharp onset (ratio %.2f)" % ratio)

    # Aspiration ramps up into the vowel onset.
    q = max(1, len(asp) // 4)
    ramp = rms(asp[-q:]) / max(rms(asp[:q]), 1e-9)
    metric("stage_aspiration_ramp_last_over_first_quarter", round(ramp, 2))
    check(ramp > 1.3, "aspiration envelope must ramp up into the vowel (ratio %.2f)" % ramp)

    # Vowel nucleus reaches the strength target level (weak = -22 dBFS).
    target = 10.0 ** ((pws.TARGET_RMS_DBFS + pws.STRENGTH_DB["weak"]) / 20.0)
    check(abs(db20(v_rms) - db20(target)) < 1.0,
          "vowel RMS %.2f dBFS must be within 1 dB of target %.2f dBFS"
          % (db20(v_rms), db20(target)))


def test_strength_ladder():
    ratios = []
    for strength in ("normal", "weak", "ultra_weak"):
        spec = dict(EQ_FIXTURE)
        spec["strength"] = strength
        pcm, label = pws.synthesize(spec, "strength-" + strength)
        burst = region(pcm, label["t0_ms"], label["t0_ms"] + label["burst_ms"])
        vow = vowel_seg(pcm, label)
        ratios.append(rms(burst) / max(rms(vow), 1e-12))
    metric("strength_burst_over_vowel_ratios", [round(r, 3) for r in ratios])
    check(ratios[0] > ratios[1] * 1.5 and ratios[1] > ratios[2] * 1.5,
          "burst/vowel ratio must fall steeply normal > weak > ultra_weak: %s" % ratios)


def test_coda_weak_burst():
    spec = dict(EQ_FIXTURE)
    spec["coda"] = "ㄱ"
    spec["seed"] = 424243
    pcm, label = pws.synthesize(spec, "coda-fixture")
    check(label["coda_class"] == "plosive_lax", "coda_class must be plosive_lax")
    check(label["coda_t0_ms"] is not None, "coda_t0_ms must be labelled")
    check(abs(label["coda_t0_ms"] - (label["vowel_end_ms"] + label["coda_closure_ms"])) < 0.11,
          "coda_t0_ms must equal vowel_end_ms + coda_closure_ms")
    coda_closure = region(pcm, label["vowel_end_ms"], label["coda_t0_ms"])
    check(all(v == 0.0 for v in coda_closure), "coda closure must be silent")
    coda_burst = region(pcm, label["coda_t0_ms"], label["coda_t0_ms"] + label["coda_burst_ms"])
    vow = vowel_seg(pcm, label)
    ratio = rms(coda_burst) / max(rms(vow), 1e-12)
    metric("coda_burst_rms", round(rms(coda_burst), 5))
    metric("coda_burst_over_vowel", round(ratio, 3))
    check(rms(coda_burst) > 0.002, "coda burst must be present and weak")
    check(ratio < 0.35, "coda burst must stay clearly weaker than the vowel (ratio %.2f)" % ratio)


def test_background_noise_snr():
    spec = dict(EQ_FIXTURE)
    spec["snr_db"] = 10.0
    spec["seed"] = 424244
    pcm, label = pws.synthesize(spec, "snr-fixture")
    check(label["snr_db"] == 10.0, "snr_db label must be echoed")
    check(label["bg_noise"] == "car_lowband", "bg_noise label must be car_lowband")
    closure = region(pcm, label["lead_ms"], label["t0_ms"])
    vow = vowel_seg(pcm, label)
    c_pow = rms(closure) ** 2
    v_pow = rms(vow) ** 2
    check(c_pow > 0.0, "background noise must fill the closure region")
    sig_pow = max(v_pow - c_pow, 1e-12)
    snr_est = 10.0 * math.log10(sig_pow / c_pow)
    metric("bg_noise_measured_snr_db", round(snr_est, 2))
    check(abs(snr_est - 10.0) <= 1.5,
          "measured background SNR %.2f dB must be within 1.5 dB of 10 dB" % snr_est)
    low_frac = band_fraction(closure, 20.0, 500.0, 20.0, 7800.0)
    metric("bg_noise_lowband_frac", round(low_frac, 3))
    check(low_frac > 0.80, "background noise must be low-band dominated (%.2f)" % low_frac)

    # Without snr_db the closure region stays exact silence.
    pcm0, label0 = pws.synthesize(EQ_FIXTURE, "snr-none")
    check(label0["snr_db"] is None and label0["bg_noise"] is None,
          "default sample must not carry background noise labels")
    check(all(v == 0.0 for v in region(pcm0, label0["lead_ms"], label0["t0_ms"])),
          "default closure must stay exact digital zero")


def test_label_schema_and_presets():
    base_seed = 20261230
    for preset in pws.PRESETS:
        items = pws.generate_dataset(preset, 3, base_seed=base_seed)
        check(len(items) == 3, "dataset count mismatch for %s" % preset)
        for it in items:
            lab = it["label"]
            for key in REQUIRED_LABEL_KEYS:
                check(key in lab, "label missing required key %s (%s)" % (key, preset))
            check(lab["preset"] == preset, "preset label mismatch")
            check(lab["vowel"] in pws.VOWELS, "unknown vowel label %r" % (lab["vowel"],))
            check(lab["strength"] in pws.STRENGTHS, "unknown strength %r" % (lab["strength"],))
            check(isinstance(lab["seed"], int), "seed must be int")
            check(lab["sr_hz"] == SR, "sr_hz must be 16000")
            check(lab["n_samples"] > 0 and lab["duration_ms"] > 0, "duration fields")
            check(abs(lab["vowel_onset_ms"] - (lab["t0_ms"] + lab["burst_ms"] + lab["aspiration_ms"])) < 0.11,
                  "vowel_onset_ms arithmetic")
            check(abs(lab["vowel_end_ms"] - (lab["vowel_onset_ms"] + lab["vowel_ms"])) < 0.11,
                  "vowel_end_ms arithmetic")
            check(abs(lab["duration_ms"] - lab["n_samples"] * 1000.0 / SR) < 0.02,
                  "duration_ms arithmetic")
            check(0.0 <= lab["breath_ratio"] <= 1.0, "breath_ratio range")
            check((lab["f0_hz"] is None) == (lab["breath_ratio"] == 1.0),
                  "f0_hz null iff breath_ratio 1.0")
            check(lab["consonant_class"] in ("none", "plosive_lax", "plosive_aspirated",
                                             "fricative", "glottal"),
                  "consonant_class label %r" % (lab["consonant_class"],))
            if preset == "pure_whisper_no_f0":
                check(lab["f0_hz"] is None and lab["breath_ratio"] == 1.0,
                      "pure_whisper preset must be voiceless")
                check(lab["equal_rms"] is False, "pure_whisper equal_rms must be false")
            elif preset == "breathy_voiced":
                check(lab["f0_hz"] is not None, "breathy_voiced f0_hz must be set")
                check(0.35 <= lab["breath_ratio"] <= 0.75,
                      "breathy_voiced breath_ratio %.3f out of 0.35-0.75" % lab["breath_ratio"])
                check(lab["equal_rms"] is False, "breathy_voiced equal_rms must be false")
            elif preset == "weak_consonant_t0":
                check(lab["equal_rms"] is True, "weak_consonant_t0 equal_rms must be true")
                check(lab["strength"] in ("weak", "ultra_weak"),
                      "weak_consonant_t0 strength must be weak/ultra_weak")
                check(lab["consonant_class"] == "plosive_lax",
                      "weak_consonant_t0 consonant must be a lax plosive")
                check(lab["vowel2"] is not None and lab["vowel2"] != lab["vowel"],
                      "weak_consonant_t0 must carry a vowel glide target")
        seeds = [it["label"]["seed"] for it in items]
        check(len(set(seeds)) == len(seeds), "sample seeds must be unique")


def test_dataset_write_and_jsonl():
    items = []
    for preset in pws.PRESETS:
        items.extend(pws.generate_dataset(preset, 2, base_seed=555, start_index=len(items)))
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp)
        target = pws.write_dataset(items, out, write_wav=True)
        check(target.exists(), "labels.jsonl must be written")
        text = target.read_text(encoding="utf-8")
        lines = [ln for ln in text.splitlines() if ln.strip()]
        check(len(lines) == len(items), "JSONL line count mismatch")
        for ln, it in zip(lines, items):
            parsed = json.loads(ln)
            check(parsed == it["label"], "JSONL round trip mismatch for %s" % it["label"]["sample_id"])
        check(text == pws.labels_jsonl(items), "labels_jsonl() must match written file")
        for it in items:
            wav_path = out / (it["label"]["sample_id"] + ".wav")
            check(wav_path.exists(), "wav file missing: %s" % wav_path.name)
            raw = wav_path.read_bytes()
            check(hashlib.sha256(raw).hexdigest() == it["label"]["wav_sha256"],
                  "wav_sha256 label must match written WAV bytes")
            with wave.open(str(wav_path), "rb") as w:
                check(w.getnchannels() == 1 and w.getsampwidth() == 2,
                      "wav must be mono 16-bit")
                check(w.getframerate() == SR, "wav sample rate must be 16000")
                check(w.getnframes() == it["label"]["n_samples"], "wav frame count mismatch")


def test_seed_byte_determinism():
    with tempfile.TemporaryDirectory() as tmp:
        out_a = Path(tmp) / "a"
        out_b = Path(tmp) / "b"
        out_c = Path(tmp) / "c"
        for preset in ("breathy_voiced", "weak_consonant_t0"):
            items_a = pws.generate_dataset(preset, 2, base_seed=31337)
            items_b = pws.generate_dataset(preset, 2, base_seed=31337)
            pws.write_dataset(items_a, out_a, write_wav=True, name=preset + ".jsonl")
            pws.write_dataset(items_b, out_b, write_wav=True, name=preset + ".jsonl")
            for it_a, it_b in zip(items_a, items_b):
                check(it_a["pcm"] == it_b["pcm"], "same seed must give identical PCM")
                check(it_a["label"] == it_b["label"], "same seed must give identical labels")
                wa = out_a / (it_a["label"]["sample_id"] + ".wav")
                wb = out_b / (it_b["label"]["sample_id"] + ".wav")
                check(wa.read_bytes() == wb.read_bytes(),
                      "same seed must give byte-identical WAV")
            check((out_a / (preset + ".jsonl")).read_bytes()
                  == (out_b / (preset + ".jsonl")).read_bytes(),
                  "same seed must give byte-identical JSONL")
        # Different base seed must change the audio bytes.
        base_items = pws.generate_dataset("breathy_voiced", 2, base_seed=31337)
        items_c = pws.generate_dataset("breathy_voiced", 2, base_seed=31338)
        check(items_c[0]["label"]["wav_sha256"] != base_items[0]["label"]["wav_sha256"],
              "different seed must change WAV bytes")


TESTS = [
    test_pure_whisper_no_f0,
    test_whisper_all_vowels_voiceless,
    test_breathy_voiced_highband_monotonic,
    test_equal_rms_transition,
    test_weak_consonant_three_stage,
    test_strength_ladder,
    test_coda_weak_burst,
    test_background_noise_snr,
    test_label_schema_and_presets,
    test_dataset_write_and_jsonl,
    test_seed_byte_determinism,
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
