#!/usr/bin/env python3
"""phys_whisper_synth.py -- deterministic physical whisper synthesiser.

Pure Python standard library only (math, random, wave, struct, json, hashlib):
no NumPy/SciPy, no audio or ML dependency, no network, no external model.

One syllable is a causal source-filter chain:
  source : glottal pulse harmonics (voiced, F0 controlled) mixed with
           band-limited pink-tilted breath noise by breath_ratio
           (0.0 pure voiced .. 1.0 pure voiceless whisper, f0_hz = null)
  filter : parallel 2nd-order biquad band-pass formant resonators
           (F1/F2/F3, BW) per Korean vowel; a time-varying glide across
           the vowel plus frame-RMS equalisation gives a constant-energy
           resonance transition (equal_rms=true) for Hellinger fixtures
  segments: closure silence -> phase-0 micro burst -> aspiration/breath
            transition -> vowel nucleus -> optional weak coda
            (three-stage weak consonant signature)

Every sample carries exact synthetic ground-truth labels written as JSONL:
t0_ms, closure_ms, burst_ms, aspiration_ms, vowel_ms, f0_hz (null when
voiceless), breath_ratio, strength, vowel, consonant_class, equal_rms, seed.

This is a physical proxy dataset for weak/breathy/voiceless reinforcement
learning and evaluation, NOT a recording of a human voice and NOT a speech
recognizer.

No-argument run prints usage and exits 0 (Windows script self-test guard).
"""

import argparse
import hashlib
import json
import math
import random
import struct
import sys
import wave
from pathlib import Path

SR = 16000
LEAD_MS = 100.0
TARGET_RMS_DBFS = -18.0
STRENGTH_DB = {"normal": 0.0, "weak": -4.0, "ultra_weak": -8.0}
STRENGTHS = ("normal", "weak", "ultra_weak")
PRESETS = ("breathy_voiced", "pure_whisper_no_f0", "weak_consonant_t0")

# Korean monophthongs: approximate (F1, F2, F3) centres and bandwidths in Hz.
VOWELS = ("아", "이", "우", "에", "오", "으", "어")
VOWEL_FORMANTS = {
    "아": ((800.0, 90.0), (1200.0, 110.0), (2500.0, 180.0)),
    "이": ((300.0, 60.0), (2300.0, 120.0), (3000.0, 200.0)),
    "우": ((350.0, 65.0), (800.0, 90.0), (2400.0, 170.0)),
    "에": ((500.0, 80.0), (1900.0, 120.0), (2600.0, 190.0)),
    "오": ((500.0, 80.0), (900.0, 95.0), (2500.0, 180.0)),
    "으": ((400.0, 70.0), (1400.0, 110.0), (2500.0, 180.0)),
    "어": ((600.0, 85.0), (1000.0, 100.0), (2500.0, 180.0)),
}
FORMANT_GAINS = (1.0, 0.65, 0.40)
VOICE_BAR_FC = 250.0
VOICE_BAR_GAIN = 0.35
BREATH_BYPASS_FC = 3500.0
BREATH_BYPASS_GAIN = 0.35

# Onset consonant catalogue: class name, burst/frication channel, duration
# ranges in ms (closure, burst, aspiration transition).
CONSONANTS = {
    "ㄱ": {"class": "plosive_lax", "fc": 1800.0, "bw": 700.0,
           "closure": (30.0, 50.0), "burst": (6.0, 12.0), "asp": (15.0, 30.0)},
    "ㄷ": {"class": "plosive_lax", "fc": 3600.0, "bw": 1200.0,
           "closure": (30.0, 50.0), "burst": (6.0, 12.0), "asp": (15.0, 30.0)},
    "ㅂ": {"class": "plosive_lax", "fc": 1000.0, "bw": 500.0,
           "closure": (30.0, 50.0), "burst": (6.0, 12.0), "asp": (15.0, 30.0)},
    "ㅋ": {"class": "plosive_aspirated", "fc": 2200.0, "bw": 800.0,
           "closure": (30.0, 55.0), "burst": (8.0, 14.0), "asp": (50.0, 80.0)},
    "ㅌ": {"class": "plosive_aspirated", "fc": 3800.0, "bw": 1400.0,
           "closure": (30.0, 55.0), "burst": (8.0, 14.0), "asp": (50.0, 80.0)},
    "ㅍ": {"class": "plosive_aspirated", "fc": 1200.0, "bw": 700.0,
           "closure": (30.0, 55.0), "burst": (8.0, 14.0), "asp": (50.0, 80.0)},
    "ㅅ": {"class": "fricative", "fc": 5600.0, "bw": 2400.0,
           "closure": (10.0, 25.0), "burst": (70.0, 110.0), "asp": (0.0, 5.0)},
    "ㅎ": {"class": "glottal", "fc": 2200.0, "bw": 2800.0,
           "closure": (0.0, 0.0), "burst": (55.0, 85.0), "asp": (0.0, 4.0)},
}

# Consonant burst and aspiration level relative to the vowel nucleus RMS.
BURST_LEVEL = {"normal": 0.70, "weak": 0.25, "ultra_weak": 0.10}
ASP_LEVEL = {"normal": 0.55, "weak": 0.28, "ultra_weak": 0.13}


# --------------------------------------------------------------------------
# Basic DSP helpers (pure Python)
# --------------------------------------------------------------------------

def biquad_bandpass(fc, bw, sr=SR):
    """RBJ constant-0dB-peak band-pass biquad. Returns (b0,b1,b2,a1,a2)."""
    q = max(0.1, fc / max(1e-6, bw))
    w0 = 2.0 * math.pi * min(max(fc, 1.0), sr * 0.48) / sr
    alpha = math.sin(w0) / (2.0 * q)
    a0 = 1.0 + alpha
    return (alpha / a0, 0.0, -alpha / a0,
            -2.0 * math.cos(w0) / a0, (1.0 - alpha) / a0)


def biquad_lowpass(fc, q=0.70710678, sr=SR):
    w0 = 2.0 * math.pi * min(max(fc, 1.0), sr * 0.48) / sr
    alpha = math.sin(w0) / (2.0 * q)
    c = math.cos(w0)
    a0 = 1.0 + alpha
    b0 = (1.0 - c) / 2.0
    return (b0 / a0, 2.0 * b0 / a0, b0 / a0, -2.0 * c / a0, (1.0 - alpha) / a0)


def biquad_highpass(fc, q=0.70710678, sr=SR):
    w0 = 2.0 * math.pi * min(max(fc, 1.0), sr * 0.48) / sr
    alpha = math.sin(w0) / (2.0 * q)
    c = math.cos(w0)
    a0 = 1.0 + alpha
    b0 = (1.0 + c) / 2.0
    return (b0 / a0, -2.0 * b0 / a0, b0 / a0, -2.0 * c / a0, (1.0 - alpha) / a0)


def bq_apply(x, coeffs):
    """Transposed direct-form II biquad filter, returns a new list."""
    b0, b1, b2, a1, a2 = coeffs
    s1 = 0.0
    s2 = 0.0
    out = [0.0] * len(x)
    for i in range(len(x)):
        v = x[i]
        y = b0 * v + s1
        s1 = b1 * v - a1 * y + s2
        s2 = b2 * v - a2 * y
        out[i] = y
    return out


def rms(x):
    n = len(x)
    if n == 0:
        return 0.0
    return math.sqrt(sum(v * v for v in x) / n)


def scale_to_rms(x, target):
    r = rms(x)
    if r < 1e-12:
        return list(x)
    g = target / r
    return [v * g for v in x]


def white_noise(n, rng):
    return [rng.gauss(0.0, 1.0) for _ in range(n)]


def band_noise(n, rng, lo, hi, sr=SR, pink=0.0):
    """Band-limited noise, optional mild pink tilt, unit RMS."""
    x = white_noise(n, rng)
    if lo:
        x = bq_apply(x, biquad_highpass(lo, 0.70710678, sr))
    if hi:
        x = bq_apply(x, biquad_lowpass(min(hi, sr * 0.46), 0.70710678, sr))
    if pink > 0.0:
        a = 1.0 - math.exp(-2.0 * math.pi * 600.0 / sr)
        lp = 0.0
        mixed = [0.0] * n
        for i in range(n):
            lp += a * (x[i] - lp)
            mixed[i] = (1.0 - pink) * x[i] + pink * lp
        x = mixed
    return scale_to_rms(x, 1.0)


def formant_filter(x, formants):
    """Parallel 2nd-order band-pass formant resonators (F1/F2/F3)."""
    out = [0.0] * len(x)
    for (fc, bw), g in zip(formants, FORMANT_GAINS):
        y = bq_apply(x, biquad_bandpass(fc, bw))
        for i in range(len(x)):
            out[i] += g * y[i]
    return out


def formant_glide(x, formants_a, formants_b, sr=SR, block=80):
    """Formant resonators whose centres glide linearly a -> b over the segment.

    The biquad state is carried across coefficient blocks so the transition
    is continuous; energy is NOT adjusted here (equal_rms does that).
    """
    n = len(x)
    if n == 0:
        return []
    out = [0.0] * n
    for band, g in enumerate(FORMANT_GAINS):
        fa, bw_a = formants_a[band]
        fb, bw_b = formants_b[band]
        s1 = 0.0
        s2 = 0.0
        for start in range(0, n, block):
            end = min(n, start + block)
            mid = (start + end - 1) * 0.5 / max(1, n - 1)
            fc = fa + (fb - fa) * mid
            bw = bw_a + (bw_b - bw_a) * mid
            b0, b1, b2, a1, a2 = biquad_bandpass(fc, bw, sr)
            for i in range(start, end):
                v = x[i]
                y = b0 * v + s1
                s1 = b1 * v - a1 * y + s2
                s2 = b2 * v - a2 * y
                out[i] += g * y
    return out


def voiced_source(n, f0, sr=SR, max_hz=3200.0):
    """Glottal harmonic source: phase-0 sine harmonics with 1/k^1.1 roll-off.

    Sum_{k=1..K} k^-1.1 sin(2*pi*k*f0*t), K = floor(max_hz / f0).
    Evaluated with a complex-rotation recurrence (no per-sample sin call).
    """
    if n <= 0:
        return []
    k_max = max(1, int(max_hz / f0))
    out = [0.0] * n
    for k in range(1, k_max + 1):
        a = 1.0 / (k ** 1.1)
        w = 2.0 * math.pi * k * f0 / sr
        c = math.cos(w)
        s = math.sin(w)
        re = 1.0
        im = 0.0
        for i in range(n):
            out[i] += a * im
            re, im = re * c - im * s, im * c + re * s
    return scale_to_rms(out, 1.0)


# --------------------------------------------------------------------------
# Envelopes, bursts, aspiration
# --------------------------------------------------------------------------

def apply_fades(x, sr=SR, fade_in_ms=4.0, fade_out_ms=8.0):
    n = len(x)
    if n == 0:
        return x
    ni = min(n, max(1, int(round(fade_in_ms * sr / 1000.0))))
    no = min(n, max(1, int(round(fade_out_ms * sr / 1000.0))))
    for i in range(ni):
        w = 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni)) if ni > 1 else 1.0
        x[i] *= w
    for i in range(no):
        w = 0.5 * (1.0 - math.cos(math.pi * (i + 1) / no)) if no > 1 else 1.0
        x[n - 1 - i] *= w
    return x


def equalize_frame_rms(x, sr=SR, win_ms=20.0, hop_ms=5.0):
    """Constant-energy resonance mode: WOLA short-frame RMS normalisation.

    Overlapping Hann-windowed 20 ms frames on a 5 ms hop are each scaled to
    the mean frame RMS and overlap-added (weighted by the squared window), so
    the corrected signal keeps changing formants while its short-time RMS
    stays flat: 20 ms frame RMS deviation stays below 0.5 dB.
    """
    n = len(x)
    if n < 16:
        return list(x)
    w = max(8, int(round(win_ms * sr / 1000.0)))
    if w > n:
        w = n if n % 2 == 0 else n - 1
    h = max(1, int(round(hop_ms * sr / 1000.0)))
    hann = [0.5 - 0.5 * math.cos(2.0 * math.pi * i / (w - 1)) for i in range(w)]
    wsum = sum(v * v for v in hann)
    num = [0.0] * n
    den = [0.0] * n
    frames = []
    c = w // 2
    while c < n - w // 2:
        a = c - w // 2
        e = 0.0
        for i in range(w):
            hv = hann[i] * x[a + i]
            e += hv * hv
        frames.append((a, math.sqrt(max(e / wsum, 1e-18))))
        c += h
    if not frames:
        return list(x)
    mean_r = math.exp(sum(math.log(max(r, 1e-9)) for _, r in frames) / len(frames))
    for a, r in frames:
        g = mean_r / r
        for i in range(w):
            ww = hann[i]
            num[a + i] += ww * g * ww * x[a + i]
            den[a + i] += ww * ww
    return [num[i] / den[i] if den[i] > 1e-9 else x[i] for i in range(n)]


def make_burst(n_b, fc, bw, rng, sr=SR):
    """Phase-0 weak plosive burst: band noise + phase-0 sine transient,
    exponential decay, unit RMS before the caller's level gain."""
    if n_b <= 0:
        return []
    w = white_noise(n_b, rng)
    y = scale_to_rms(bq_apply(w, biquad_bandpass(fc, bw, sr)), 1.0)
    tau = max(1.0, n_b / 3.5)
    out = [0.0] * n_b
    for i in range(n_b):
        e = math.exp(-i / tau)
        ph = 2.0 * math.pi * fc * i / sr  # phase 0 at the release sample
        out[i] = (0.7 * y[i] + 0.3 * math.sin(ph)) * e
    return scale_to_rms(out, 1.0)


def make_frication(n_b, fc, bw, rng, sr=SR):
    """Sustained fricative noise burst with a short raised-cosine onset."""
    if n_b <= 0:
        return []
    w = white_noise(n_b, rng)
    y = scale_to_rms(bq_apply(w, biquad_bandpass(fc, bw, sr)), 1.0)
    ni = min(n_b, max(1, int(round(3.0 * sr / 1000.0))))
    no = min(n_b, max(1, int(round(5.0 * sr / 1000.0))))
    out = list(y)
    for i in range(ni):
        out[i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni))
    for i in range(no):
        out[n_b - 1 - i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / no))
    return scale_to_rms(out, 1.0)


def make_glottal_onset(n_b, rng, sr=SR):
    """Breath-only glottal onset (h): smooth noise rise, no closure."""
    if n_b <= 0:
        return []
    x = band_noise(n_b, rng, 800.0, 6000.0, sr, pink=0.3)
    out = [0.0] * n_b
    for i in range(n_b):
        t = i / max(1, n_b - 1)
        out[i] = x[i] * (0.15 + 0.85 * (0.5 - 0.5 * math.cos(math.pi * t)))
    return scale_to_rms(out, 1.0)


def make_aspiration(n_a, rng, sr=SR):
    """Aspiration / breath transition noise ramping into the vowel onset."""
    if n_a <= 0:
        return []
    x = band_noise(n_a, rng, 1000.0, 7000.0, sr, pink=0.2)
    out = [0.0] * n_a
    for i in range(n_a):
        t = (i + 1) / n_a
        out[i] = x[i] * (0.30 + 0.70 * t)
    return scale_to_rms(out, 1.0)


def place(buf, start_idx, sig, gain):
    n = len(buf)
    for i, v in enumerate(sig):
        j = start_idx + i
        if 0 <= j < n:
            buf[j] += v * gain


# --------------------------------------------------------------------------
# Vowel nucleus
# --------------------------------------------------------------------------

def vowel_signal(vowel, vowel2, n, f0, br, rng, equal_rms, strength, sr=SR):
    """Vowel nucleus source-filter mix, normalised to its target RMS level."""
    formants_a = VOWEL_FORMANTS[vowel]
    glide = vowel2 is not None and vowel2 != vowel and vowel2 in VOWEL_FORMANTS
    formants_b = VOWEL_FORMANTS[vowel2] if glide else None

    def filt(sig):
        if formants_b is None:
            return formant_filter(sig, formants_a)
        return formant_glide(sig, formants_a, formants_b, sr=sr)

    # breath path: band-limited pink-tilted noise through formants + high bypass
    breath_src = band_noise(n, rng, 1000.0, 7000.0, sr, pink=0.25)
    b_fil = scale_to_rms(filt(breath_src), 1.0)
    hp = scale_to_rms(bq_apply(breath_src, biquad_highpass(BREATH_BYPASS_FC, 0.70710678, sr)), 1.0)
    breath_unit = scale_to_rms(
        [b_fil[i] + BREATH_BYPASS_GAIN * hp[i] for i in range(n)], 1.0)

    if f0 is None:
        mixed = breath_unit
    else:
        voiced_src = voiced_source(n, f0, sr)
        v_fil = scale_to_rms(filt(voiced_src), 1.0)
        lp = scale_to_rms(bq_apply(voiced_src, biquad_lowpass(VOICE_BAR_FC, 0.70710678, sr)), 1.0)
        voiced_unit = scale_to_rms(
            [v_fil[i] + VOICE_BAR_GAIN * lp[i] for i in range(n)], 1.0)
        wv = 1.0 - br
        mixed = [wv * voiced_unit[i] + br * breath_unit[i] for i in range(n)]

    if equal_rms:
        mixed = equalize_frame_rms(mixed, sr)

    target = 10.0 ** ((TARGET_RMS_DBFS + STRENGTH_DB[strength]) / 20.0)
    mixed = scale_to_rms(mixed, target)
    return apply_fades(mixed, sr, 4.0, 8.0)


# --------------------------------------------------------------------------
# Syllable synthesis + ground-truth label
# --------------------------------------------------------------------------

def pcm_to_wav_bytes(pcm, sr=SR):
    """Mono 16-bit PCM WAV bytes (deterministic standard 44-byte header)."""
    import io
    bio = io.BytesIO()
    w = wave.open(bio, "wb")
    try:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(struct.pack("<%dh" % len(pcm), *pcm))
    finally:
        w.close()
    return bio.getvalue()


def _clip16(v):
    i = int(round(v * 32767.0))
    if i > 32767:
        return 32767
    if i < -32768:
        return -32768
    return i


def synthesize(spec, sample_id=None):
    """Synthesise one syllable spec. Returns (int16 pcm list, label dict)."""
    seed = int(spec["seed"])
    rng_dur = random.Random(seed ^ 0x0A53C)
    rng = random.Random(seed ^ 0x5EED)
    sr = SR

    preset = spec["preset"]
    vowel = spec["vowel"]
    consonant = spec.get("consonant") or ""
    coda = spec.get("coda") or ""
    strength = spec["strength"]
    f0 = spec.get("f0_hz")
    br = float(spec["breath_ratio"])
    equal_rms = bool(spec.get("equal_rms", False))
    vowel_ms = round(float(spec["vowel_ms"]), 1)
    snr_db = spec.get("snr_db")
    lead_ms = float(spec.get("lead_ms", LEAD_MS))

    if vowel not in VOWEL_FORMANTS:
        raise ValueError("unknown vowel: %r" % (vowel,))
    if consonant and consonant not in CONSONANTS:
        raise ValueError("unknown consonant: %r" % (consonant,))
    if coda and coda not in CONSONANTS:
        raise ValueError("unknown coda: %r" % (coda,))
    if strength not in STRENGTH_DB:
        raise ValueError("unknown strength: %r" % (strength,))
    if not (0.0 <= br <= 1.0):
        raise ValueError("breath_ratio out of range: %r" % (br,))
    if f0 is None and abs(br - 1.0) > 1e-9:
        raise ValueError("f0_hz=null requires breath_ratio=1.0")
    if f0 is not None and float(f0) <= 0.0:
        raise ValueError("f0_hz must be positive")
    vowel2 = spec.get("vowel2")
    if equal_rms and vowel2 == vowel:
        vowel2 = None
    if not equal_rms:
        vowel2 = None

    # ---- durations (deterministic from seed) ----
    if consonant:
        cd = CONSONANTS[consonant]
        cls = cd["class"]
        closure_ms = round(rng_dur.uniform(*cd["closure"]), 1) if cd["closure"][1] > 0 else 0.0
        burst_ms = round(rng_dur.uniform(*cd["burst"]), 1)
        asp_ms = round(rng_dur.uniform(*cd["asp"]), 1) if cd["asp"][1] > 0 else 0.0
    else:
        cls = "none"
        closure_ms = 0.0
        burst_ms = 0.0
        asp_ms = 0.0

    if coda:
        cdd = CONSONANTS[coda]
        coda_class = cdd["class"]
        coda_closure_ms = round(rng_dur.uniform(25.0, 45.0), 1) if cdd["closure"][1] > 0 else 0.0
        coda_burst_ms = round(rng_dur.uniform(5.0, 10.0), 1)
    else:
        coda_class = None
        coda_closure_ms = 0.0
        coda_burst_ms = 0.0

    t0_ms = round(lead_ms + closure_ms, 1)
    vowel_start_ms = round(t0_ms + burst_ms + asp_ms, 1)
    coda_t0_ms = round(vowel_start_ms + vowel_ms + coda_closure_ms, 1) if coda else None
    end_ms = vowel_start_ms + vowel_ms + (coda_closure_ms + coda_burst_ms if coda else 0.0) + 10.0
    n = int(round(end_ms * sr / 1000.0))
    buf = [0.0] * n

    target = 10.0 ** ((TARGET_RMS_DBFS + STRENGTH_DB[strength]) / 20.0)

    # ---- vowel nucleus ----
    v_idx = int(round(vowel_start_ms * sr / 1000.0))
    nv = int(round(vowel_ms * sr / 1000.0))
    vsig = vowel_signal(vowel, vowel2, nv, f0, br, rng, equal_rms, strength, sr)
    place(buf, v_idx, vsig, 1.0)

    # ---- onset consonant: closure (zeros) -> burst -> aspiration ----
    t0_idx = int(round(t0_ms * sr / 1000.0))
    nb = int(round(burst_ms * sr / 1000.0))
    na = int(round(asp_ms * sr / 1000.0))
    if consonant:
        fc = cd["fc"]
        bw = cd["bw"]
        if cls == "glottal":
            b = make_glottal_onset(nb, rng, sr)
            bgain = target * BURST_LEVEL[strength]
        elif cls == "fricative":
            b = make_frication(nb, fc, bw, rng, sr)
            bgain = target * BURST_LEVEL[strength]
        else:
            b = make_burst(nb, fc, bw, rng, sr)
            bgain = target * BURST_LEVEL[strength]
        place(buf, t0_idx, b, bgain)
        if na > 0:
            a = make_aspiration(na, rng, sr)
            again = target * ASP_LEVEL[strength]
            if cls != "plosive_aspirated":
                again *= 0.6
            place(buf, t0_idx + nb, a, again)

    # ---- optional weak coda: closure zeros -> weak burst ----
    if coda:
        cb_idx = int(round((vowel_start_ms + vowel_ms + coda_closure_ms) * sr / 1000.0))
        ncb = int(round(coda_burst_ms * sr / 1000.0))
        cb = make_burst(ncb, cdd["fc"], cdd["bw"], rng, sr)
        place(buf, cb_idx, cb, target * BURST_LEVEL[strength] * 0.6)

    # ---- optional low-band background (car / road rumble) SNR mix ----
    if snr_db is not None:
        raw = white_noise(n, rng)
        bg = bq_apply(raw, biquad_lowpass(320.0, 0.70710678, sr))
        bg = bq_apply(bg, biquad_highpass(30.0, 0.70710678, sr))
        f_hum = rng.uniform(45.0, 70.0)
        w_hum = 2.0 * math.pi * f_hum / sr
        for i in range(n):
            bg[i] += 0.35 * math.sin(w_hum * i)
        bg = scale_to_rms(bg, target * (10.0 ** (-float(snr_db) / 20.0)))
        for i in range(n):
            buf[i] += bg[i]

    pcm = [_clip16(v) for v in buf]

    label = {
        "sample_id": sample_id if sample_id is not None else ("%s-%d" % (preset, seed)),
        "preset": preset,
        "seed": seed,
        "sr_hz": sr,
        "n_samples": n,
        "duration_ms": round(n * 1000.0 / sr, 2),
        "lead_ms": round(lead_ms, 1),
        "t0_ms": t0_ms,
        "closure_ms": round(closure_ms, 1),
        "burst_ms": round(burst_ms, 1),
        "aspiration_ms": round(asp_ms, 1),
        "vowel_onset_ms": vowel_start_ms,
        "vowel_ms": round(vowel_ms, 1),
        "vowel_end_ms": round(vowel_start_ms + vowel_ms, 1),
        "f0_hz": round(float(f0), 2) if f0 is not None else None,
        "breath_ratio": br,
        "strength": strength,
        "vowel": vowel,
        "vowel2": vowel2,
        "consonant": consonant or None,
        "consonant_class": cls,
        "coda_class": coda_class,
        "coda_closure_ms": round(coda_closure_ms, 1) if coda else None,
        "coda_burst_ms": round(coda_burst_ms, 1) if coda else None,
        "coda_t0_ms": coda_t0_ms,
        "equal_rms": equal_rms,
        "snr_db": float(snr_db) if snr_db is not None else None,
        "bg_noise": "car_lowband" if snr_db is not None else None,
        "vowel_target_rms_dbfs": round(TARGET_RMS_DBFS + STRENGTH_DB[strength], 1),
        "wav_sha256": hashlib.sha256(pcm_to_wav_bytes(pcm, sr)).hexdigest(),
    }
    return pcm, label


# --------------------------------------------------------------------------
# Presets and dataset / JSONL output
# --------------------------------------------------------------------------

def make_sample_seed(base_seed, index):
    return (int(base_seed) * 1000003 + int(index) * 7919 + 17) & 0x7FFFFFFF


def sample_spec(preset, seed, snr_db=None):
    """Sample a deterministic parameter spec for one of the 3 presets."""
    rng = random.Random(int(seed) ^ 0x51EC)
    if preset == "breathy_voiced":
        # voiced syllable with glottal breath overlap (breath_ratio 0.35-0.75)
        vowel = rng.choice(VOWELS)
        consonant = rng.choice(["", "", "", "ㄱ", "ㄷ", "ㅂ", "ㅅ"])
        strength = rng.choice(["normal", "normal", "weak"])
        f0 = round(rng.uniform(100.0, 200.0), 1)
        br = round(rng.uniform(0.35, 0.75), 3)
        vowel_ms = round(rng.uniform(180.0, 260.0), 1)
        spec = dict(preset=preset, seed=int(seed), vowel=vowel, vowel2=None,
                    consonant=consonant or None, coda=None, strength=strength,
                    f0_hz=f0, breath_ratio=br, equal_rms=False, vowel_ms=vowel_ms)
    elif preset == "pure_whisper_no_f0":
        # no vocal-fold periodicity at all: f0_hz = null, breath_ratio = 1.0
        vowel = rng.choice(VOWELS)
        consonant = rng.choice(["", "ㄱ", "ㄷ", "ㅂ", "ㅅ", "ㅎ", "ㅌ", "ㅍ"])
        strength = rng.choice(["normal", "weak", "ultra_weak"])
        vowel_ms = round(rng.uniform(190.0, 280.0), 1)
        spec = dict(preset=preset, seed=int(seed), vowel=vowel, vowel2=None,
                    consonant=consonant or None, coda=None, strength=strength,
                    f0_hz=None, breath_ratio=1.0, equal_rms=False, vowel_ms=vowel_ms)
    elif preset == "weak_consonant_t0":
        # weak onset/coda plosive + constant-energy formant transition
        vowel = rng.choice(VOWELS)
        vowel2 = rng.choice([v for v in VOWELS if v != vowel])
        consonant = rng.choice(["ㄱ", "ㄷ", "ㅂ"])
        strength = rng.choice(["weak", "weak", "ultra_weak"])
        f0 = round(rng.uniform(95.0, 185.0), 1)
        br = round(rng.uniform(0.15, 0.55), 3)
        vowel_ms = round(rng.uniform(220.0, 300.0), 1)
        coda = rng.choice([None, "ㄱ", "ㄷ", "ㅂ"])
        spec = dict(preset=preset, seed=int(seed), vowel=vowel, vowel2=vowel2,
                    consonant=consonant, coda=coda, strength=strength,
                    f0_hz=f0, breath_ratio=br, equal_rms=True, vowel_ms=vowel_ms)
    else:
        raise ValueError("unknown preset: %r" % (preset,))
    if snr_db is not None:
        spec["snr_db"] = float(snr_db)
    return spec


def generate_dataset(preset, count, base_seed=20261230, snr_db=None, start_index=0):
    """Generate `count` samples of one preset; returns list of dicts."""
    items = []
    for i in range(start_index, start_index + count):
        seed = make_sample_seed(base_seed, i)
        spec = sample_spec(preset, seed, snr_db=snr_db)
        sample_id = "%s-%04d" % (preset, i)
        pcm, label = synthesize(spec, sample_id=sample_id)
        items.append({"label": label, "pcm": pcm})
    return items


def labels_jsonl(items):
    return "".join(json.dumps(it["label"], ensure_ascii=False, sort_keys=True) + "\n"
                   for it in items)


def write_dataset(items, out_dir, write_wav=False, name="labels.jsonl"):
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    target = out / name
    with open(target, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(labels_jsonl(items))
    if write_wav:
        for it in items:
            path = out / (it["label"]["sample_id"] + ".wav")
            path.write_bytes(pcm_to_wav_bytes(it["pcm"]))
    return target


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="Deterministic physical whisper synthesiser (pure stdlib).")
    ap.add_argument("--preset", choices=list(PRESETS) + ["all"], default="breathy_voiced")
    ap.add_argument("--count", type=int, default=4, help="samples per preset")
    ap.add_argument("--seed", type=int, default=20261230)
    ap.add_argument("--out-dir", default=None,
                    help="write labels.jsonl (and WAVs with --wav) here")
    ap.add_argument("--wav", action="store_true",
                    help="also write 16 kHz mono WAV files (do not commit them)")
    ap.add_argument("--snr-db", type=float, default=None,
                    help="mix low-band car/road background noise at this SNR (dB)")
    args = ap.parse_args(argv)

    presets = PRESETS if args.preset == "all" else (args.preset,)
    items = []
    for p in presets:
        batch = generate_dataset(p, args.count, args.seed, snr_db=args.snr_db,
                                 start_index=len(items))
        items.extend(batch)
        print("%s: %d samples" % (p, len(batch)))
    if args.out_dir:
        path = write_dataset(items, args.out_dir, write_wav=args.wav)
        print("labels: %s (%d lines)" % (path, len(items)))
        if args.wav:
            print("wav: %d files" % len(items))
    return 0


if __name__ == "__main__":
    if len(sys.argv) == 1:
        print("phys_whisper_synth: deterministic pure-stdlib physical whisper synthesiser")
        print("usage: python phys_whisper_synth.py "
              "--preset breathy_voiced|pure_whisper_no_f0|weak_consonant_t0|all "
              "--count N --seed S [--out-dir DIR] [--wav] [--snr-db 10]")
        print("see SPEC.md / README.md; contract tests: python test_phys_whisper_synth.py")
        sys.exit(0)
    sys.exit(main())
