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

Note: the spec/label field "tempo" is a duration multiplier for every
segment (0.7 = fast / 1.0 = original / 2.5 = slow), NOT a playback speed.

v3:
  * --preset whisper-multitempo: one-shot pure whisper (f0_hz=null,
    breath_ratio=1.0) at 3 tempos 0.7 / 1.0 / 1.5, matched triplets.
  * distinct ㅐ/ㅔ formants; v3 coda acoustics (open / plosive release tail /
    nasal low-frequency resonance / liquid formant transition) controlled by
    spec "coda_detail" (default true; --legacy-coda restores v2 bytes).

v4 (this revision) -- demographics (adult male/female, child, elder male/
    female) + a physical oral/vocal-tract anatomy model, all opt-in and
    byte-identical at the neutral default:
  * tract_len_cm (8.5..21.0 cm, default 17.5 adult male): scale s = 17.5/L
    multiplies formant centres and bandwidths F1/F2/F3/F4; optional
    formant_nonlinear compresses F2..F4 (gamma 0.92/0.80/0.70) so a short
    child tract does not push the upper formants unrealistically high.
  * lip_rounding (0..1): effective tract lengthening, stronger on rounded
    vowels (우/오) -> F1/F2/F3/F4 down.
  * nasality (0..1): nasal pole (~275 Hz) coupling + oral-nasal
    antiresonance notch (~1 kHz) proxy.
  * wall_loss (0..1): soft oral-tissue wall loss -- F1 > F2 > F3 > F4
    bandwidth widening (B_eff = B*(1 + wall_loss*k_band)) plus a smooth
    high-frequency tissue damping roll-off (one-pole low-pass).
  * jitter (0..0.05) / shimmer (0..0.30): deterministic per-glottal-cycle
    period / amplitude variation of the voiced source (no effect on f0=null
    whisper, which has no vocal-fold periodicity).
  * --age-group <adult_male|adult_female|child|elder_male|elder_female> and
    --preset all-demographics (all 5 profiles, matched seed/syllable);
    --whisper turns any profile into the voiceless (f0_hz=null) whisper.

v5 (this revision) -- consonant locus formant transitions, coarticulation
    and the stt-natural preset, all opt-in and byte-identical at the neutral
default (locus_transition=0.0, coarticulate=0.0, vowel_scale=1.0):
  * locus_transition (0..1, default 0.0): the first 35-65 ms of the vowel
    nucleus glides (raised-cosine) from the consonant's articulation-place
    locus (F1/F2/F3) to the vowel target formants: bilabial ㅂ/ㅍ/ㅃ (low
    F1, F2 down ~800 Hz, F3 ~2200 Hz), alveolar ㄷ/ㅌ/ㄸ/ㅅ/ㅆ/ㅈ/ㅊ/ㅉ
    (F2 ~1800 Hz, F3 ~2600 Hz), velar ㄱ/ㅋ/ㄲ (velar pinch: F2=F3 converge
    at ~1300 Hz before back vowels / ~2150 Hz before front vowels), nasal
    ㄴ/ㅁ (20-30 ms transition from the 250-300 Hz nasal murmur locus) and
    liquid ㄹ (25-35 ms transition, lowered F3).  A nasal/liquid coda adds
    a short 20-35 ms end-of-vowel formant glide toward the coda locus.
  * coarticulate (0..1) + text helper: synthesize_text()/--text joins the
    syllables of a Korean word with an equal-power crossfade (up to 12 ms,
    no 100 ms silence gap) and a soft F0 declination (up to 6% across the
    word) instead of cutting each syllable out of silence.
  * --preset stt-natural: locus_transition=1.0, coarticulate=0.8,
    wall_loss=0.35, vowel_scale=1.32 (+32% vowel length).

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
MULTITEMPO_PRESET = "whisper-multitempo"
MULTITEMPO_TEMPOS = (0.7, 1.0, 1.5)

# ---------------------------------------------------------------------------
# v4: demographics + oral/vocal-tract anatomy physical model (opt-in)
# ---------------------------------------------------------------------------
DEMOGRAPHIC_PRESET = "all-demographics"
DEMOGRAPHIC_GROUPS = ("adult_male", "adult_female", "child", "elder_male", "elder_female")

# Five deterministic demographic source-filter profiles.  tract_len_cm follows
# the adult-male 17.5 cm reference and typical female (14.1 cm) / child
# (10.8 cm) vocal-tract lengths; elder speakers keep their sex-typical tract
# with slight atrophy (17.8 / 14.5 cm), lowered F0, larger jitter/shimmer,
# more breathiness, a darker (aged) spectral tilt and a 1.18x slower tempo
# (tempo is a duration multiplier: 1.18 = 18% longer segments).  wall_loss is
# the soft oral-tissue wall loss (0 = rigid pipe, 1 = heavily damped): mild in
# adults, lower in children (more compliant tissue), higher in elders.
DEMOGRAPHIC_PRESETS = {
    "adult_male": {
        "tract_len_cm": 17.5, "f0_hz": 120.0, "breath_ratio": 0.20,
        "spectral_tilt": -0.20, "tempo": 1.0, "jitter": 0.008, "shimmer": 0.03,
        "nasality": 0.0, "lip_rounding": 0.0, "wall_loss": 0.35,
        "formant_nonlinear": False},
    "adult_female": {
        "tract_len_cm": 14.1, "f0_hz": 215.0, "breath_ratio": 0.32,
        "spectral_tilt": 0.25, "tempo": 1.0, "jitter": 0.010, "shimmer": 0.04,
        "nasality": 0.0, "lip_rounding": 0.0, "wall_loss": 0.35,
        "formant_nonlinear": False},
    "child": {
        "tract_len_cm": 10.8, "f0_hz": 300.0, "breath_ratio": 0.10,
        "spectral_tilt": 0.20, "tempo": 1.0, "jitter": 0.006, "shimmer": 0.02,
        "nasality": 0.0, "lip_rounding": 0.0, "wall_loss": 0.25,
        "formant_nonlinear": False},
    "elder_male": {
        "tract_len_cm": 17.8, "f0_hz": 112.0, "breath_ratio": 0.42,
        "spectral_tilt": -0.30, "tempo": 1.18, "jitter": 0.020, "shimmer": 0.15,
        "nasality": 0.0, "lip_rounding": 0.0, "wall_loss": 0.50,
        "formant_nonlinear": False},
    "elder_female": {
        "tract_len_cm": 14.5, "f0_hz": 180.0, "breath_ratio": 0.48,
        "spectral_tilt": 0.05, "tempo": 1.18, "jitter": 0.022, "shimmer": 0.17,
        "nasality": 0.0, "lip_rounding": 0.0, "wall_loss": 0.50,
        "formant_nonlinear": False},
}

# Core CV syllables cycled by the demographic presets (matched across groups:
# the same index uses the same seed AND the same syllable for all 5 groups).
DEMO_SYLLABLES = (
    ("가", "ㄱ", "아"), ("나", "ㄴ", "아"), ("다", "ㄷ", "아"), ("라", "ㄹ", "아"),
    ("마", "ㅁ", "아"), ("바", "ㅂ", "아"), ("사", "ㅅ", "아"), ("아", None, "아"),
    ("자", "ㅈ", "아"), ("하", "ㅎ", "아"), ("고", "ㄱ", "오"), ("구", "ㄱ", "우"),
    ("기", "ㄱ", "이"), ("노", "ㄴ", "오"), ("도", "ㄷ", "오"), ("보", "ㅂ", "오"),
)

# Neutral (legacy) anatomy defaults.  When every one of these stays neutral
# the synthesis path is byte-for-byte the v1/v2/v3 path.
DEFAULT_TRACT_LEN_CM = 17.5
TRACT_LEN_MIN = 8.5
TRACT_LEN_MAX = 21.0
JITTER_MAX = 0.05
SHIMMER_MAX = 0.30
WALL_LOSS_MAX = 1.0
F4_BASE = (3400.0, 240.0)            # Hz centre, Hz bandwidth (adult male F4)
FORMANT_GAINS_4 = (1.0, 0.65, 0.40, 0.22)
# Nonlinear F3/F1 (and F2/F4) compression: m_k = 1 + (s-1)*gamma_k.
NONLINEAR_GAMMA_4 = (1.0, 0.92, 0.80, 0.70)
# Lip rounding/protrusion lengthens the effective acoustic tube (max +12%).
LIP_ROUND_LEN_GAIN = 0.12
ROUNDED_VOWELS = ("우", "오")
# Nasal coupling proxy: a low-frequency nasal pole around 275 Hz plus an
# oral-nasal antiresonance notch around 1 kHz.
NASAL_POLE_FC = 275.0
NASAL_POLE_BW = 90.0
NASAL_BRANCH_GAIN = 0.80
NASAL_NOTCH_FC = 1000.0
NASAL_NOTCH_BW = 260.0
NASAL_NOTCH_DEPTH = 0.55
# Soft oral-wall loss: bandwidth widening B_eff = B*(1 + wall_loss*k_band)
# with k(F1) > k(F2) > k(F3) > k(F4), plus a high-frequency damping roll-off.
WALL_LOSS_K_BAND = (1.0, 0.55, 0.32, 0.20)
WALL_DAMP_FC_HI = 5200.0
WALL_DAMP_FC_LO = 2200.0

# ---------------------------------------------------------------------------
# v5: consonant locus transitions + coarticulation + stt-natural preset
# ---------------------------------------------------------------------------
STT_NATURAL_PRESET = "stt-natural"
STT_NATURAL_DEFAULTS = {"locus_transition": 1.0, "coarticulate": 0.8,
                        "wall_loss": 0.35, "vowel_scale": 1.32}
VOWEL_SCALE_MIN = 0.5
VOWEL_SCALE_MAX = 2.0
# Articulation-place formant loci at vowel onset (adult-male 17.5 cm Hz,
# F1/F2/F3).  Scaled by the same tract factor as the vowel targets and
# blended with the vowel target by the locus_transition amount.
LOCUS_BASE_FORMANTS = {
    "bilabial": (250.0, 800.0, 2200.0),         # ㅂ/ㅍ/ㅃ: low F1, low F2, low F3
    "alveolar": (300.0, 1800.0, 2600.0),        # ㄷ/ㅌ/ㄸ/ㅅ/ㅆ/ㅈ/ㅊ/ㅉ
    "velar_back": (300.0, 1300.0, 1300.0),      # ㄱ/ㅋ/ㄲ + back vowel: velar pinch
    "velar_front": (300.0, 2150.0, 2150.0),     # ㄱ/ㅋ/ㄲ + front vowel: velar pinch
    "nasal_alveolar": (270.0, 1550.0, 2600.0),  # ㄴ onset murmur locus
    "nasal_bilabial": (260.0, 900.0, 2200.0),   # ㅁ onset murmur locus
    "liquid": (320.0, 1450.0, 2100.0),          # ㄹ tap/lateral (lowered F3)
}
LOCUS_BANDWIDTHS = (120.0, 150.0, 200.0)
LOCUS_OBSTRUENT_MS = (35.0, 65.0)   # (min, max) transition length over amount 0..1
LOCUS_NASAL_MS = (20.0, 30.0)
LOCUS_LIQUID_MS = (25.0, 35.0)
VELAR_FRONT_F2_HZ = 1700.0
CONSONANT_PLACE = {
    "ㅂ": "bilabial", "ㅍ": "bilabial", "ㅃ": "bilabial", "ㅁ": "nasal_bilabial",
    "ㄷ": "alveolar", "ㅌ": "alveolar", "ㄸ": "alveolar", "ㅅ": "alveolar",
    "ㅆ": "alveolar", "ㅈ": "alveolar", "ㅊ": "alveolar", "ㅉ": "alveolar",
    "ㄴ": "nasal_alveolar", "ㄹ": "liquid",
    "ㄱ": "velar", "ㅋ": "velar", "ㄲ": "velar",
}
# Nasal / liquid coda targets: the last 20-35 ms of the vowel glides from the
# vowel target to these formants before the coda murmur / liquid tail.
NASAL_CODA_LOCUS = {"ㄴ": (270.0, 1550.0, 2600.0),
                    "ㅁ": (260.0, 900.0, 2200.0),
                    "ㅇ": (280.0, 1100.0, 2400.0)}
LIQUID_CODA_LOCUS = (320.0, 1450.0, 2100.0)
# Coarticulation across syllables of a --text word: equal-power crossfade
# overlap up to 12 ms and a soft F0 declination up to 6% over the word.
# (A wider 24 ms x 0.8 = 19 ms overlap cut the previous syllable's vowel/coda
# too hard and merged syllables for Whisper; 10-12 ms measured clearly better.)
COARTIC_FADE_MAX_MS = 12.0
COARTIC_F0_DECLINATION_MAX = 0.06
COARTIC_LEGACY_GAP_MS = 100.0
TEXT_TAIL_KEEP_MS = 15.0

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

# v3 distinct ㅐ/ㅔ (ae/e) micro formants.  Conservative Seoul Korean acoustics:
# ㅐ is slightly more open (higher F1) with a slightly lower (backer) F2 than
# ㅔ.  The legacy base vowel "에" above is left untouched for the v1 presets and
# for the optional merged compatibility path (hangul_weighted --ae-e-merged).
VOWEL_FORMANTS["ㅐ"] = ((560.0, 85.0), (1820.0, 120.0), (2600.0, 190.0))
VOWEL_FORMANTS["ㅔ"] = ((470.0, 80.0), (1960.0, 120.0), (2600.0, 190.0))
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

# v2 extension for the full 19-initial modern Korean syllable space.  The 8
# entries above are untouched so the three legacy presets stay byte-identical;
# these add tense plosives/affricates, affricates, sonorants and silent ㅇ.
CONSONANTS.update({
    "ㄲ": {"class": "plosive_tense", "fc": 1800.0, "bw": 700.0,
           "closure": (30.0, 50.0), "burst": (5.0, 10.0), "asp": (5.0, 15.0)},
    "ㄸ": {"class": "plosive_tense", "fc": 3600.0, "bw": 1200.0,
           "closure": (30.0, 50.0), "burst": (5.0, 10.0), "asp": (5.0, 15.0)},
    "ㅃ": {"class": "plosive_tense", "fc": 1000.0, "bw": 500.0,
           "closure": (30.0, 50.0), "burst": (5.0, 10.0), "asp": (5.0, 15.0)},
    "ㅆ": {"class": "fricative_tense", "fc": 5600.0, "bw": 2400.0,
           "closure": (10.0, 25.0), "burst": (70.0, 110.0), "asp": (0.0, 5.0)},
    "ㅈ": {"class": "affricate_lax", "fc": 4200.0, "bw": 1800.0,
           "closure": (20.0, 40.0), "burst": (25.0, 45.0), "asp": (15.0, 30.0)},
    "ㅉ": {"class": "affricate_tense", "fc": 4200.0, "bw": 1800.0,
           "closure": (20.0, 40.0), "burst": (20.0, 35.0), "asp": (5.0, 15.0)},
    "ㅊ": {"class": "affricate_aspirated", "fc": 4500.0, "bw": 2000.0,
           "closure": (20.0, 40.0), "burst": (25.0, 45.0), "asp": (50.0, 80.0)},
    "ㄴ": {"class": "nasal", "fc": 350.0, "bw": 600.0, "kind": "murmur",
           "closure": (15.0, 30.0), "burst": (35.0, 60.0), "asp": (0.0, 5.0)},
    "ㄹ": {"class": "liquid", "fc": 1200.0, "bw": 1600.0, "kind": "murmur",
           "closure": (10.0, 20.0), "burst": (25.0, 45.0), "asp": (0.0, 5.0)},
    "ㅁ": {"class": "nasal", "fc": 300.0, "bw": 500.0, "kind": "murmur",
           "closure": (15.0, 30.0), "burst": (35.0, 60.0), "asp": (0.0, 5.0)},
    "ㅇ": {"class": "silent", "fc": 0.0, "bw": 0.0,
           "closure": (0.0, 0.0), "burst": (0.0, 0.0), "asp": (0.0, 0.0)},
})

# 27 modern Korean final (coda) jamo mapped to their surface representative
# under the 7-way neutralisation (ㄱ/ㄷ/ㅂ stop unrelease, ㄴ/ㄹ/ㅁ/ㅇ sonorant).
CODA_SPECS = {}

def _coda_group(rep, finals, cls, fc, bw, kind, closure, burst):
    for f in finals:
        CODA_SPECS[f] = {"rep": rep, "class": cls, "fc": fc, "bw": bw,
                         "kind": kind, "closure": closure, "burst": burst}

_coda_group("ㄱ", ("ㄱ", "ㄲ", "ㅋ", "ㄳ", "ㄺ"), "plosive_lax", 1800.0, 700.0,
            "burst", (25.0, 45.0), (5.0, 10.0))
_coda_group("ㄷ", ("ㄷ", "ㅅ", "ㅆ", "ㅈ", "ㅊ", "ㅌ", "ㅎ"), "plosive_lax", 3600.0, 1200.0,
            "burst", (25.0, 45.0), (5.0, 10.0))
_coda_group("ㅂ", ("ㅂ", "ㅍ", "ㄼ", "ㄿ", "ㅄ"), "plosive_lax", 1000.0, 500.0,
            "burst", (25.0, 45.0), (5.0, 10.0))
_coda_group("ㄴ", ("ㄴ", "ㄵ", "ㄶ"), "nasal", 320.0, 520.0,
            "murmur", (0.0, 0.0), (35.0, 55.0))
_coda_group("ㄹ", ("ㄹ", "ㄽ", "ㄾ", "ㅀ"), "liquid", 1200.0, 1500.0,
            "murmur", (0.0, 0.0), (30.0, 50.0))
_coda_group("ㅁ", ("ㅁ", "ㄻ"), "nasal", 280.0, 460.0,
            "murmur", (0.0, 0.0), (35.0, 55.0))
_coda_group("ㅇ", ("ㅇ",), "nasal", 330.0, 520.0,
            "murmur", (0.0, 0.0), (35.0, 60.0))

# v3 coda acoustics (coda_detail=true, default).  Each coda category gets a
# physically distinct tail after the vowel:
#   open   : vowel fades out, no post-vocalic energy (nothing placed after
#            vowel_end_ms; the energy slope drops to zero)
#   plosive: closure silence -> burst -> short voiceless release tail
#            (decaying band noise at the coda burst channel)
#   nasal  : low-frequency narrow resonance tail (F1 nasal murmur + weak F2:
#            ㄴ 300/1500 Hz, ㅁ 270/850 Hz, ㅇ 330/1100 Hz), no silent gap
#   liquid : formant transition tail gliding from the vowel formants into
#            the liquid targets (320/1450/2500 Hz)
# coda_detail=false reproduces the v2 synthesis byte-for-byte.
CODA_NASAL_RES = {
    "ㄴ": {"fc": 300.0, "bw": 55.0, "f2": 1500.0, "f2_bw": 70.0, "f2_gain": 0.35},
    "ㅁ": {"fc": 270.0, "bw": 50.0, "f2": 850.0, "f2_bw": 55.0, "f2_gain": 0.30},
    "ㅇ": {"fc": 330.0, "bw": 55.0, "f2": 1100.0, "f2_bw": 60.0, "f2_gain": 0.28},
}
LIQUID_CODA_FORMANTS = ((320.0, 90.0), (1450.0, 150.0), (2500.0, 200.0))
CODA_TAIL_MS = (14.0, 22.0)
CODA_TAIL_LEVEL = 0.55

# Consonant burst and aspiration level relative to the vowel nucleus RMS.
BURST_LEVEL = {"normal": 0.70, "weak": 0.25, "ultra_weak": 0.10}
ASP_LEVEL = {"normal": 0.55, "weak": 0.28, "ultra_weak": 0.13}
# Per-class onset level factor (legacy classes stay at 1.0).
CLASS_LEVEL = {
    "plosive_lax": 1.0, "plosive_aspirated": 1.0, "fricative": 1.0,
    "glottal": 1.0, "plosive_tense": 1.15, "fricative_tense": 1.10,
    "affricate_lax": 0.90, "affricate_tense": 1.05, "affricate_aspirated": 1.00,
    "nasal": 0.45, "liquid": 0.55, "silent": 0.0,
}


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


def biquad_notch(fc, bw, sr=SR):
    """RBJ band-stop (notch) biquad, unity gain outside the stop band."""
    q = max(0.1, fc / max(1e-6, bw))
    w0 = 2.0 * math.pi * min(max(fc, 1.0), sr * 0.48) / sr
    alpha = math.sin(w0) / (2.0 * q)
    c = math.cos(w0)
    a0 = 1.0 + alpha
    return (1.0 / a0, -2.0 * c / a0, 1.0 / a0, -2.0 * c / a0, (1.0 - alpha) / a0)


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


def apply_spectral_tilt(x, tilt, sr=SR, fc=1000.0):
    """High-band shelf tilt: low band (<= fc) unchanged, high band scaled by
    10^(6*tilt/20). tilt in [-1, +1] => -6..+6 dB high-band shelf."""
    if not x or abs(float(tilt)) < 1e-12:
        return list(x)
    low = bq_apply(x, biquad_lowpass(fc, 0.70710678, sr))
    g = 10.0 ** (6.0 * float(tilt) / 20.0)
    return [low[i] + g * (x[i] - low[i]) for i in range(len(x))]


def formant_filter(x, formants, gains=FORMANT_GAINS):
    """Parallel 2nd-order band-pass formant resonators (F1/F2/F3[/F4])."""
    out = [0.0] * len(x)
    for (fc, bw), g in zip(formants, gains):
        y = bq_apply(x, biquad_bandpass(fc, bw))
        for i in range(len(x)):
            out[i] += g * y[i]
    return out


def formant_glide(x, formants_a, formants_b, sr=SR, block=80, gains=FORMANT_GAINS):
    """Formant resonators whose centres glide linearly a -> b over the segment.

    The biquad state is carried across coefficient blocks so the transition
    is continuous; energy is NOT adjusted here (equal_rms does that).
    """
    n = len(x)
    if n == 0:
        return []
    out = [0.0] * n
    for band, g in enumerate(gains):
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


def formant_path_filter(x, segments, sr=SR, block=40, gains=FORMANT_GAINS):
    """Time-varying parallel formant resonators with continuous biquad state.

    segments is a list of (n_samples, formants_from, formants_to, shape)
    covering len(x).  Within each segment the formant centres and bandwidths
    interpolate from formants_from to formants_to with shape:
      'cos'   raised-cosine 0.5*(1-cos(pi*u))  (v5 locus transition)
      'lin'   linear u                          (legacy diphthong glide)
      'const' stay at formants_from
    Coefficients update per block with the filter state carried across blocks
    so the transition is continuous.  Energy is NOT adjusted here.
    """
    n = len(x)
    if n == 0:
        return []
    out = [0.0] * n
    for band, g in enumerate(gains):
        s1 = 0.0
        s2 = 0.0
        pos = 0
        for (seg_n, f_from, f_to, shape) in segments:
            if seg_n <= 0:
                continue
            seg_end = min(n, pos + seg_n)
            for start in range(pos, seg_end, block):
                end = min(seg_end, start + block)
                mid = ((start + end - 1) * 0.5 - pos) / max(1, seg_n - 1)
                mid = max(0.0, min(1.0, mid))
                if shape == "cos":
                    w = 0.5 * (1.0 - math.cos(math.pi * mid))
                elif shape == "lin":
                    w = mid
                else:
                    w = 0.0
                fa, bwa = f_from[band]
                fb, bwb = f_to[band]
                fc = fa + (fb - fa) * w
                bw = bwa + (bwb - bwa) * w
                b0, b1, b2, a1, a2 = biquad_bandpass(fc, bw, sr)
                for i in range(start, end):
                    v = x[i]
                    y = b0 * v + s1
                    s1 = b1 * v - a1 * y + s2
                    s2 = b2 * v - a2 * y
                    out[i] += g * y
            pos = seg_end
    return out


def tract_scale(tract_len_cm=DEFAULT_TRACT_LEN_CM, lip_rounding=0.0, vtln=1.0,
                vowel=None, vowel2=None):
    """Physical formant scale for the oral/vocal-tract anatomy model.

    s = (17.5 / tract_len_cm) / vtln / (1 + LIP_ROUND_LEN_GAIN * r_eff)
    r_eff is lip_rounding, weighted 1.0 on rounded vowels (우/오) and 0.6
    elsewhere (lip rounding/protrusion lengthens the effective tube).
    """
    if vowel in ROUNDED_VOWELS or vowel2 in ROUNDED_VOWELS:
        r_eff = float(lip_rounding)
    else:
        r_eff = 0.6 * float(lip_rounding)
    return ((DEFAULT_TRACT_LEN_CM / float(tract_len_cm)) / float(vtln)
            / (1.0 + LIP_ROUND_LEN_GAIN * r_eff))


def anatomy_active(tract_len_cm=DEFAULT_TRACT_LEN_CM, lip_rounding=0.0, wall_loss=0.0):
    """True when any v4 anatomy parameter is non-neutral.

    Only then does the 4-formant (F4) resonator join the vowel filter; the
    neutral default keeps the legacy 3-formant synthesis byte-for-byte.
    """
    return (abs(float(tract_len_cm) - DEFAULT_TRACT_LEN_CM) > 1e-9
            or float(lip_rounding) > 1e-12 or float(wall_loss) > 1e-12)


def vowel_formant_table(vowel, tract_len_cm=DEFAULT_TRACT_LEN_CM, lip_rounding=0.0,
                        vtln=1.0, formant_nonlinear=False, wall_loss=0.0,
                        vowel2=None):
    """Scaled (centre, bandwidth) pairs and gains for one vowel.

    - centres and bandwidths are multiplied by s = tract_scale(...)
    - formant_nonlinear=True compresses the upper bands: m_k = 1+(s-1)*gamma_k
      with gamma = (1.0, 0.92, 0.80, 0.70) for F1..F4 (a short child tract does
      not push F3/F4 unrealistically high)
    - wall_loss widens each bandwidth: B_eff = B*m*(1 + wall_loss*k_band),
      k = (1.0, 0.55, 0.32, 0.20) for F1..F4, and enables the F4 resonator
    """
    four = anatomy_active(tract_len_cm, lip_rounding, wall_loss)
    s = tract_scale(tract_len_cm, lip_rounding, vtln, vowel, vowel2)
    bands = tuple(VOWEL_FORMANTS[vowel]) + ((F4_BASE,) if four else ())
    gains = FORMANT_GAINS_4[:len(bands)] if four else FORMANT_GAINS
    out = []
    for k, (fc, bw) in enumerate(bands):
        if formant_nonlinear:
            m = 1.0 + (s - 1.0) * NONLINEAR_GAMMA_4[k]
        else:
            m = s
        out.append((fc * m, bw * m * (1.0 + float(wall_loss) * WALL_LOSS_K_BAND[k])))
    return tuple(out), gains


def consonant_locus_place(consonant, vowel):
    """Articulation-place locus key for an onset consonant (None: no locus).

    Velar stops (ㄱ/ㅋ/ㄲ) pick the velar pinch frequency from the vowel:
    a back vowel keeps F2/F3 converged low (~1300 Hz), a front vowel high
    (~2150 Hz).  ㅇ (silent) and ㅎ (glottal) have no place locus.
    """
    if not consonant:
        return None
    place = CONSONANT_PLACE.get(consonant)
    if place is None:
        return None
    if place == "velar":
        f2 = VOWEL_FORMANTS[vowel][1][0]
        return "velar_front" if f2 >= VELAR_FRONT_F2_HZ else "velar_back"
    return place


def locus_transition_ms(place, amount):
    """Transition length for a place locus at amount 0..1 (0 = none)."""
    a = float(amount)
    if place is None or a <= 0.0:
        return 0.0
    if place in ("nasal_alveolar", "nasal_bilabial"):
        lo, hi = LOCUS_NASAL_MS
    elif place == "liquid":
        lo, hi = LOCUS_LIQUID_MS
    else:
        lo, hi = LOCUS_OBSTRUENT_MS
    return round(lo + (hi - lo) * min(1.0, a), 1)


def locus_formant_table(place, vowel, tract_len_cm=DEFAULT_TRACT_LEN_CM,
                        lip_rounding=0.0, vtln=1.0, formant_nonlinear=False,
                        wall_loss=0.0, vowel2=None, amount=1.0):
    """Formant targets (fc, bw) of a place locus, blended by amount.

    amount=1.0 is the full consonant locus; amount=0.0 equals the vowel
    target table (vowel_formant_table).  Centres/bandwidths use the same
    tract scale and wall-loss widening as the vowel targets.
    """
    target, gains = vowel_formant_table(
        vowel, tract_len_cm, lip_rounding, vtln, formant_nonlinear, wall_loss, vowel2)
    return _locus_blend(LOCUS_BASE_FORMANTS[place], target, gains, vowel,
                        tract_len_cm, lip_rounding, vtln, formant_nonlinear,
                        wall_loss, vowel2, amount)


def coda_locus_formant_table(base_formants, vowel, tract_len_cm=DEFAULT_TRACT_LEN_CM,
                             lip_rounding=0.0, vtln=1.0, formant_nonlinear=False,
                             wall_loss=0.0, vowel2=None, amount=1.0):
    """Formant targets of a nasal/liquid coda locus, blended by amount."""
    target, gains = vowel_formant_table(
        vowel, tract_len_cm, lip_rounding, vtln, formant_nonlinear, wall_loss, vowel2)
    return _locus_blend(base_formants, target, gains, vowel,
                        tract_len_cm, lip_rounding, vtln, formant_nonlinear,
                        wall_loss, vowel2, amount)


def _locus_blend(base_fc, target, gains, vowel, tract_len_cm, lip_rounding,
                 vtln, formant_nonlinear, wall_loss, vowel2, amount):
    four = len(target) == 4
    s = tract_scale(tract_len_cm, lip_rounding, vtln, vowel, vowel2)
    a = max(0.0, min(1.0, float(amount)))
    out = []
    for k in range(len(target)):
        if formant_nonlinear:
            m = 1.0 + (s - 1.0) * NONLINEAR_GAMMA_4[k]
        else:
            m = s
        fc_k = base_fc[k] if k < 3 else F4_BASE[0]
        bw_k = LOCUS_BANDWIDTHS[k] if k < 3 else F4_BASE[1]
        fc_l = fc_k * m
        bw_l = bw_k * m * (1.0 + float(wall_loss) * WALL_LOSS_K_BAND[k])
        out.append((target[k][0] + a * (fc_l - target[k][0]),
                    target[k][1] + a * (bw_l - target[k][1])))
    return tuple(out), gains


def apply_wall_damping(x, wall_loss, sr=SR):
    """Soft oral-wall / radiation high-frequency damping roll-off.

    One-pole low-pass whose cutoff falls from 5.2 kHz (wall_loss 0) to
    2.2 kHz (wall_loss 1): a rigid pipe keeps the highs, soft cheek/mucosa
    absorb them.
    """
    w = float(wall_loss)
    if not x or w <= 1e-12:
        return list(x)
    fc = WALL_DAMP_FC_HI - (WALL_DAMP_FC_HI - WALL_DAMP_FC_LO) * min(1.0, w)
    a = 1.0 - math.exp(-2.0 * math.pi * fc / sr)
    out = [0.0] * len(x)
    lp = 0.0
    for i in range(len(x)):
        lp += a * (x[i] - lp)
        out[i] = lp
    return out


def apply_nasal_notch(x, depth, sr=SR):
    """Oral-nasal antiresonance proxy: blend toward a ~1 kHz band-stop."""
    d = float(depth)
    if not x or d <= 1e-12:
        return list(x)
    y = bq_apply(x, biquad_notch(NASAL_NOTCH_FC, NASAL_NOTCH_BW, sr))
    return [(1.0 - d) * x[i] + d * y[i] for i in range(len(x))]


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


def voiced_source_variable(n, f0, sr=SR, max_hz=3200.0, jitter=0.0, shimmer=0.0,
                           rng=None):
    """Glottal harmonic source with deterministic cycle-to-cycle jitter/shimmer.

    Each nominal glottal cycle draws u, w in [-1, 1] from a dedicated seeded
    RNG: the cycle duration (and instantaneous F0) is scaled by (1 + jitter*u)
    and the cycle amplitude by (1 + shimmer*w).  Harmonic phases stay
    continuous across cycles (per-harmonic rotation accumulator).  Used only
    when jitter > 0 or shimmer > 0, so the legacy voiced_source path is
    untouched.
    """
    if n <= 0:
        return []
    k_max = max(1, int(max_hz / f0))
    rng = rng if rng is not None else random.Random(0x9E37)
    cycles = []
    nom = sr / float(f0)
    i = 0
    while i < n:
        u = rng.uniform(-1.0, 1.0) if jitter > 0.0 else 0.0
        w = rng.uniform(-1.0, 1.0) if shimmer > 0.0 else 0.0
        dur = max(2.0, nom * (1.0 + float(jitter) * u))
        j = min(n, i + int(round(dur)))
        if j <= i:
            j = min(n, i + 1)
        f_inst = f0 / (1.0 + float(jitter) * u)
        cycles.append((i, j, f_inst, 1.0 + float(shimmer) * w))
        i = j
    out = [0.0] * n
    re = [1.0] * (k_max + 1)
    im = [0.0] * (k_max + 1)
    for (a, b, f_inst, amp) in cycles:
        for k in range(1, k_max + 1):
            coef = (1.0 / (k ** 1.1)) * amp
            dphi = 2.0 * math.pi * k * f_inst / sr
            c = math.cos(dphi)
            s = math.sin(dphi)
            rk = re[k]
            ik = im[k]
            for idx in range(a, b):
                out[idx] += coef * ik
                rk, ik = rk * c - ik * s, ik * c + rk * s
            re[k] = rk
            im[k] = ik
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


def make_murmur(n_b, fc, bw, rng, sr=SR):
    """Low-frequency sonorant murmur (nasal/liquid) with a soft hump envelope."""
    if n_b <= 0:
        return []
    lo = max(80.0, fc * 0.5)
    hi = min(sr * 0.45, max(600.0, fc * 2.5))
    x = band_noise(n_b, rng, lo, hi, sr, pink=0.3)
    ni = min(n_b, max(1, int(round(8.0 * sr / 1000.0))))
    no = min(n_b, max(1, int(round(10.0 * sr / 1000.0))))
    out = list(x)
    for i in range(ni):
        out[i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni))
    for i in range(no):
        out[n_b - 1 - i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / no))
    return scale_to_rms(out, 1.0)


def make_nasal_murmur(n_b, fc, bw, rng, sr=SR, f2=None, f2_gain=0.0, f2_bw=None):
    """v3 nasal coda tail: low-frequency narrow band-pass resonances excited
    by pink low-band noise (F1 nasal murmur plus a weaker F2), soft attack and
    decay, unit RMS before the caller's level gain."""
    if n_b <= 0:
        return []
    src = band_noise(n_b, rng, 80.0, 2600.0, sr, pink=0.5)
    y = bq_apply(src, biquad_bandpass(fc, max(24.0, float(bw)), sr))
    if f2:
        fb = float(f2_bw) if f2_bw else max(40.0, float(bw) * 1.4)
        y2 = bq_apply(src, biquad_bandpass(float(f2), max(30.0, fb), sr))
        y = [y[i] + float(f2_gain) * y2[i] for i in range(len(y))]
    ni = min(n_b, max(1, int(round(4.0 * sr / 1000.0))))
    no = min(n_b, max(1, int(round(18.0 * sr / 1000.0))))
    out = list(y)
    for i in range(ni):
        out[i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni))
    for i in range(no):
        out[n_b - 1 - i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / no))
    return scale_to_rms(out, 1.0)


def make_liquid_transition(n_b, formants_from, formants_to, rng, sr=SR):
    """v3 liquid coda tail: band noise through resonators gliding from the
    preceding vowel formants into the liquid formants with a decaying
    envelope (a lateral/tap-like formant transition), unit RMS."""
    if n_b <= 0:
        return []
    src = band_noise(n_b, rng, 150.0, 4500.0, sr, pink=0.25)
    y = formant_glide(src, formants_from, formants_to, sr=sr)
    tau = max(1.0, n_b / 2.4)
    out = [y[i] * math.exp(-i / tau) for i in range(len(y))]
    ni = min(n_b, max(1, int(round(2.0 * sr / 1000.0))))
    for i in range(ni):
        out[i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni))
    no = min(n_b, max(1, int(round(6.0 * sr / 1000.0))))
    for i in range(no):
        out[n_b - 1 - i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / no))
    return scale_to_rms(out, 1.0)


def make_release_tail(n_t, fc, bw, rng, sr=SR):
    """v3 voiceless release tail after a coda plosive burst: short decaying
    band-limited noise at the (widened) burst channel, unit RMS."""
    if n_t <= 0:
        return []
    w = white_noise(n_t, rng)
    y = scale_to_rms(
        bq_apply(w, biquad_bandpass(min(fc * 1.15, sr * 0.45), max(60.0, bw * 1.8), sr)), 1.0)
    tau = max(1.0, n_t / 3.0)
    out = [y[i] * math.exp(-i / tau) for i in range(n_t)]
    ni = min(n_t, max(1, int(round(2.0 * sr / 1000.0))))
    for i in range(ni):
        out[i] *= 0.5 * (1.0 - math.cos(math.pi * (i + 1) / ni))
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

def vowel_signal(vowel, vowel2, n, f0, br, rng, equal_rms, strength, sr=SR,
                 vtln=1.0, spectral_tilt=0.0, tract_len_cm=DEFAULT_TRACT_LEN_CM,
                 lip_rounding=0.0, nasality=0.0, jitter=0.0, shimmer=0.0,
                 wall_loss=0.0, formant_nonlinear=False, vib_rng=None,
                 locus_start=None, locus_trans_ms=0.0, coda_locus=None,
                 coda_trans_ms=0.0):
    """Vowel nucleus source-filter mix, normalised to its target RMS level.

    vtln (vocal-tract-length normalisation factor, ~0.85..1.15) scales every
    formant centre and bandwidth by 1/vtln: a longer tract (vtln > 1) lowers
    the formants.  spectral_tilt applies a high-band shelf in [-1, +1].

    v4 anatomy (all neutral by default -> legacy path): tract_len_cm,
    lip_rounding, formant_nonlinear (vowel_formant_table), wall_loss
    (bandwidth widening + high-frequency damping), nasality (nasal pole +
    antiresonance notch), jitter/shimmer (variable glottal source).
    """
    formants_a, f_gains = vowel_formant_table(
        vowel, tract_len_cm, lip_rounding, vtln, formant_nonlinear, wall_loss, vowel2)
    glide = vowel2 is not None and vowel2 != vowel and vowel2 in VOWEL_FORMANTS
    if glide:
        formants_b = vowel_formant_table(
            vowel2, tract_len_cm, lip_rounding, vtln, formant_nonlinear, wall_loss,
            vowel)[0]
    else:
        formants_b = None

    # v5: onset locus transition (raised-cosine locus -> vowel target) and/or
    # end-of-vowel coda glide.  Neutral defaults keep the legacy filter path.
    trans_n = 0
    coda_n = 0
    if locus_start is not None and locus_trans_ms > 0.0:
        trans_n = int(round(float(locus_trans_ms) * sr / 1000.0))
        trans_n = max(0, min(n - 1, trans_n))
    if coda_locus is not None and coda_trans_ms > 0.0:
        coda_n = int(round(float(coda_trans_ms) * sr / 1000.0))
        coda_n = max(0, min(n - 1 - trans_n, coda_n))
    if trans_n > 0 or coda_n > 0:
        segs = []
        if trans_n > 0:
            segs.append((trans_n, locus_start, formants_a, "cos"))
        body_n = n - trans_n - coda_n
        if body_n > 0:
            if formants_b is not None:
                segs.append((body_n, formants_a, formants_b, "lin"))
            else:
                segs.append((body_n, formants_a, formants_a, "const"))
        if coda_n > 0:
            tail_from = formants_b if formants_b is not None else formants_a
            segs.append((coda_n, tail_from, coda_locus, "cos"))

        def filt(sig):
            return formant_path_filter(sig, segs, sr=sr, gains=f_gains)
    else:
        def filt(sig):
            if formants_b is None:
                return formant_filter(sig, formants_a, f_gains)
            return formant_glide(sig, formants_a, formants_b, sr=sr, gains=f_gains)

    def nasal_filt(sig):
        return bq_apply(sig, biquad_bandpass(NASAL_POLE_FC, NASAL_POLE_BW, sr))

    # breath path: band-limited pink-tilted noise through formants + high bypass
    breath_src = band_noise(n, rng, 1000.0, 7000.0, sr, pink=0.25)
    b_fil = scale_to_rms(filt(breath_src), 1.0)
    hp = scale_to_rms(bq_apply(breath_src, biquad_highpass(BREATH_BYPASS_FC, 0.70710678, sr)), 1.0)
    breath_unit = scale_to_rms(
        [b_fil[i] + BREATH_BYPASS_GAIN * hp[i] for i in range(n)], 1.0)

    if f0 is None:
        mixed = breath_unit
        if nasality > 1e-12:
            nb = scale_to_rms(nasal_filt(breath_src), 1.0)
            mixed = [mixed[i] + NASAL_BRANCH_GAIN * nasality * nb[i] for i in range(n)]
    else:
        if jitter > 1e-12 or shimmer > 1e-12:
            voiced_src = voiced_source_variable(
                n, f0, sr, jitter=jitter, shimmer=shimmer, rng=vib_rng)
        else:
            voiced_src = voiced_source(n, f0, sr)
        v_fil = scale_to_rms(filt(voiced_src), 1.0)
        lp = scale_to_rms(bq_apply(voiced_src, biquad_lowpass(VOICE_BAR_FC, 0.70710678, sr)), 1.0)
        voiced_unit = scale_to_rms(
            [v_fil[i] + VOICE_BAR_GAIN * lp[i] for i in range(n)], 1.0)
        wv = 1.0 - br
        mixed = [wv * voiced_unit[i] + br * breath_unit[i] for i in range(n)]
        if nasality > 1e-12:
            nv = scale_to_rms(nasal_filt(voiced_src), 1.0)
            nb = scale_to_rms(nasal_filt(breath_src), 1.0)
            g = NASAL_BRANCH_GAIN * nasality
            mixed = [mixed[i] + g * (wv * nv[i] + br * nb[i]) for i in range(n)]

    if nasality > 1e-12:
        mixed = apply_nasal_notch(mixed, NASAL_NOTCH_DEPTH * nasality, sr)
    if wall_loss > 1e-12:
        mixed = apply_wall_damping(mixed, wall_loss, sr)

    if abs(float(spectral_tilt)) > 1e-12:
        mixed = apply_spectral_tilt(mixed, spectral_tilt, sr)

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


def synthesize(spec, sample_id=None, extra_labels=None):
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
    vtln = float(spec.get("vtln", 1.0))
    tempo = float(spec.get("tempo", 1.0))
    spectral_tilt = float(spec.get("spectral_tilt", 0.0))
    vowel_ms = round(float(spec["vowel_ms"]), 1)
    snr_db = spec.get("snr_db")
    lead_ms = float(spec.get("lead_ms", LEAD_MS))
    coda_detail = bool(spec.get("coda_detail", True))
    # v4 anatomy (neutral defaults keep the legacy synthesis byte-identical)
    age_group = spec.get("age_group")
    tract_len_cm = float(spec.get("tract_len_cm", DEFAULT_TRACT_LEN_CM))
    lip_rounding = float(spec.get("lip_rounding", 0.0))
    nasality = float(spec.get("nasality", 0.0))
    jitter = float(spec.get("jitter", 0.0))
    shimmer = float(spec.get("shimmer", 0.0))
    wall_loss = float(spec.get("wall_loss", 0.0))
    formant_nonlinear = bool(spec.get("formant_nonlinear", False))
    # v5: locus transition, coarticulation and vowel stretch (neutral defaults)
    locus_transition = float(spec.get("locus_transition", 0.0))
    coarticulate = float(spec.get("coarticulate", 0.0))
    vowel_scale = float(spec.get("vowel_scale", 1.0))

    if vowel not in VOWEL_FORMANTS:
        raise ValueError("unknown vowel: %r" % (vowel,))
    if consonant and consonant not in CONSONANTS:
        raise ValueError("unknown consonant: %r" % (consonant,))
    if coda and coda not in CODA_SPECS:
        raise ValueError("unknown coda: %r" % (coda,))
    if strength not in STRENGTH_DB:
        raise ValueError("unknown strength: %r" % (strength,))
    if not (0.0 <= br <= 1.0):
        raise ValueError("breath_ratio out of range: %r" % (br,))
    if f0 is None and abs(br - 1.0) > 1e-9:
        raise ValueError("f0_hz=null requires breath_ratio=1.0")
    if f0 is not None and float(f0) <= 0.0:
        raise ValueError("f0_hz must be positive")
    if not (0.5 <= vtln <= 2.0):
        raise ValueError("vtln out of range (0.5..2.0): %r" % (vtln,))
    if not (0.25 <= tempo <= 4.0):
        raise ValueError("tempo out of range (0.25..4.0): %r" % (tempo,))
    if not (-3.0 <= spectral_tilt <= 3.0):
        raise ValueError("spectral_tilt out of range (-3..3): %r" % (spectral_tilt,))
    if not (TRACT_LEN_MIN <= tract_len_cm <= TRACT_LEN_MAX):
        raise ValueError("tract_len_cm out of range (%.1f..%.1f): %r"
                         % (TRACT_LEN_MIN, TRACT_LEN_MAX, tract_len_cm))
    if not (0.0 <= lip_rounding <= 1.0):
        raise ValueError("lip_rounding out of range (0..1): %r" % (lip_rounding,))
    if not (0.0 <= nasality <= 1.0):
        raise ValueError("nasality out of range (0..1): %r" % (nasality,))
    if not (0.0 <= jitter <= JITTER_MAX):
        raise ValueError("jitter out of range (0..%.2f): %r" % (JITTER_MAX, jitter))
    if not (0.0 <= shimmer <= SHIMMER_MAX):
        raise ValueError("shimmer out of range (0..%.2f): %r" % (SHIMMER_MAX, shimmer))
    if not (0.0 <= wall_loss <= WALL_LOSS_MAX):
        raise ValueError("wall_loss out of range (0..1): %r" % (wall_loss,))
    if not (0.0 <= locus_transition <= 1.0):
        raise ValueError("locus_transition out of range (0..1): %r" % (locus_transition,))
    if not (0.0 <= coarticulate <= 1.0):
        raise ValueError("coarticulate out of range (0..1): %r" % (coarticulate,))
    if not (VOWEL_SCALE_MIN <= vowel_scale <= VOWEL_SCALE_MAX):
        raise ValueError("vowel_scale out of range (%.1f..%.1f): %r"
                         % (VOWEL_SCALE_MIN, VOWEL_SCALE_MAX, vowel_scale))
    vowel2 = spec.get("vowel2")
    if equal_rms and vowel2 == vowel:
        vowel2 = None
    if not equal_rms and not bool(spec.get("allow_glide", False)):
        vowel2 = None

    def _tm(v):
        if tempo == 1.0:
            return round(v, 1)
        return round(v * tempo, 1)

    raw_vowel_ms = float(spec["vowel_ms"])
    if abs(vowel_scale - 1.0) > 1e-12:
        raw_vowel_ms = round(raw_vowel_ms * vowel_scale, 1)
    vowel_ms = _tm(raw_vowel_ms)

    # ---- v5: consonant articulation-place locus (onset transition) ----
    locus_place = None
    locus_start = None
    locus_ms = 0.0
    if locus_transition > 0.0 and consonant:
        locus_place = consonant_locus_place(consonant, vowel)
        if locus_place is not None:
            locus_ms = locus_transition_ms(locus_place, locus_transition)
            locus_start, _lg = locus_formant_table(
                locus_place, vowel, tract_len_cm, lip_rounding, vtln,
                formant_nonlinear, wall_loss, vowel2, amount=locus_transition)

    # ---- durations (deterministic from seed) ----
    if consonant:
        cd = CONSONANTS[consonant]
        cls = cd["class"]
        closure_ms = _tm(rng_dur.uniform(*cd["closure"])) if cd["closure"][1] > 0 else 0.0
        burst_ms = _tm(rng_dur.uniform(*cd["burst"]))
        asp_ms = _tm(rng_dur.uniform(*cd["asp"])) if cd["asp"][1] > 0 else 0.0
    else:
        cls = "none"
        closure_ms = 0.0
        burst_ms = 0.0
        asp_ms = 0.0

    if coda:
        cdd = CODA_SPECS[coda]
        coda_class = cdd["class"]
        coda_closure_ms = _tm(rng_dur.uniform(*cdd["closure"])) if cdd["closure"][1] > 0 else 0.0
        coda_burst_ms = _tm(rng_dur.uniform(*cdd["burst"]))
    else:
        coda_class = None
        coda_closure_ms = 0.0
        coda_burst_ms = 0.0
    coda_tail_ms = 0.0
    if coda and coda_detail and cdd["kind"] == "burst":
        coda_tail_ms = _tm(rng_dur.uniform(*CODA_TAIL_MS))

    # ---- v5: nasal/liquid coda formant glide at the end of the vowel ----
    coda_locus = None
    coda_locus_ms = 0.0
    if locus_transition > 0.0 and coda and coda_detail:
        coda_base = None
        if cdd["kind"] == "murmur" and cdd["rep"] in NASAL_CODA_LOCUS:
            coda_base = NASAL_CODA_LOCUS[cdd["rep"]]
            lo_hi = LOCUS_NASAL_MS
        elif coda_class == "liquid":
            coda_base = LIQUID_CODA_LOCUS
            lo_hi = LOCUS_LIQUID_MS
        if coda_base is not None:
            coda_locus_ms = round(lo_hi[0] + (lo_hi[1] - lo_hi[0]) * locus_transition, 1)
            coda_locus, _cg = coda_locus_formant_table(
                coda_base, vowel, tract_len_cm, lip_rounding, vtln,
                formant_nonlinear, wall_loss, vowel2, amount=locus_transition)

    t0_ms = round(lead_ms + closure_ms, 1)
    vowel_start_ms = round(t0_ms + burst_ms + asp_ms, 1)
    coda_t0_ms = round(vowel_start_ms + vowel_ms + coda_closure_ms, 1) if coda else None
    end_ms = vowel_start_ms + vowel_ms + (
        coda_closure_ms + coda_burst_ms + coda_tail_ms if coda else 0.0) + 10.0
    n = int(round(end_ms * sr / 1000.0))
    buf = [0.0] * n

    target = 10.0 ** ((TARGET_RMS_DBFS + STRENGTH_DB[strength]) / 20.0)

    # ---- vowel nucleus ----
    v_idx = int(round(vowel_start_ms * sr / 1000.0))
    nv = int(round(vowel_ms * sr / 1000.0))
    vib_rng = None
    if jitter > 1e-12 or shimmer > 1e-12:
        vib_rng = random.Random(seed ^ 0x4A17)
    vsig = vowel_signal(vowel, vowel2, nv, f0, br, rng, equal_rms, strength, sr,
                        vtln=vtln, spectral_tilt=spectral_tilt,
                        tract_len_cm=tract_len_cm, lip_rounding=lip_rounding,
                        nasality=nasality, jitter=jitter, shimmer=shimmer,
                        wall_loss=wall_loss, formant_nonlinear=formant_nonlinear,
                        vib_rng=vib_rng, locus_start=locus_start,
                        locus_trans_ms=locus_ms, coda_locus=coda_locus,
                        coda_trans_ms=coda_locus_ms)
    place(buf, v_idx, vsig, 1.0)

    # ---- onset consonant: closure (zeros) -> burst -> aspiration ----
    t0_idx = int(round(t0_ms * sr / 1000.0))
    nb = int(round(burst_ms * sr / 1000.0))
    na = int(round(asp_ms * sr / 1000.0))
    if consonant:
        fc = cd["fc"]
        bw = cd["bw"]
        if cls == "silent":
            pass  # initial ㅇ: no acoustic onset event
        else:
            if cls == "glottal":
                b = make_glottal_onset(nb, rng, sr)
            elif cls in ("fricative", "fricative_tense"):
                b = make_frication(nb, fc, bw, rng, sr)
            elif cd.get("kind") == "murmur":
                b = make_murmur(nb, fc, bw, rng, sr)
            else:
                b = make_burst(nb, fc, bw, rng, sr)
            bgain = target * BURST_LEVEL[strength] * CLASS_LEVEL.get(cls, 1.0)
            place(buf, t0_idx, b, bgain)
            if na > 0:
                a = make_aspiration(na, rng, sr)
                again = target * ASP_LEVEL[strength]
                if cls != "plosive_aspirated":
                    again *= 0.6
                place(buf, t0_idx + nb, a, again)

    # ---- optional weak coda: closure zeros -> weak burst / sonorant murmur ----
    if coda:
        cb_idx = int(round((vowel_start_ms + vowel_ms + coda_closure_ms) * sr / 1000.0))
        ncb = int(round(coda_burst_ms * sr / 1000.0))
        cgain = target * BURST_LEVEL[strength] * 0.6 * CLASS_LEVEL.get(coda_class, 1.0)
        if not coda_detail:
            # v2 legacy behaviour (byte-identical when coda_detail=false)
            if cdd["kind"] == "murmur":
                cb = make_murmur(ncb, cdd["fc"], cdd["bw"], rng, sr)
            else:
                cb = make_burst(ncb, cdd["fc"], cdd["bw"], rng, sr)
            place(buf, cb_idx, cb, cgain)
        elif cdd["kind"] == "burst":
            # plosive coda: closure silence -> burst -> voiceless release tail
            cb = make_burst(ncb, cdd["fc"], cdd["bw"], rng, sr)
            place(buf, cb_idx, cb, cgain)
            nct = int(round(coda_tail_ms * sr / 1000.0))
            if nct > 0:
                t_sig = make_release_tail(nct, cdd["fc"], cdd["bw"], rng, sr)
                place(buf, cb_idx + ncb, t_sig, cgain * CODA_TAIL_LEVEL)
        elif coda_class == "liquid":
            # liquid coda: formant transition tail (vowel -> liquid formants)
            vt_scale = (1.0 / vtln) if abs(vtln - 1.0) > 1e-9 else 1.0
            glide_key = vowel2 if (vowel2 and vowel2 in VOWEL_FORMANTS) else vowel
            forms_from = tuple((fc * vt_scale, bw * vt_scale)
                               for fc, bw in VOWEL_FORMANTS[glide_key])
            forms_to = tuple((fc * vt_scale, bw * vt_scale)
                             for fc, bw in LIQUID_CODA_FORMANTS)
            cb = make_liquid_transition(ncb, forms_from, forms_to, rng, sr)
            place(buf, cb_idx, cb, cgain)
        else:
            # nasal coda: low-frequency resonance tail (F1 murmur + weak F2)
            ns = CODA_NASAL_RES[cdd["rep"]]
            cb = make_nasal_murmur(ncb, ns["fc"], ns["bw"], rng, sr,
                                   f2=ns["f2"], f2_gain=ns["f2_gain"],
                                   f2_bw=ns.get("f2_bw"))
            if locus_transition > 0.0:
                # v5: nasal murmur carries the ~1 kHz oral-nasal antiresonance
                cb = scale_to_rms(
                    apply_nasal_notch(cb, NASAL_NOTCH_DEPTH * 0.5 * locus_transition, sr), 1.0)
            place(buf, cb_idx, cb, cgain)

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

    if coda:
        if cdd["kind"] == "burst":
            coda_type = "plosive"
        elif coda_class == "liquid":
            coda_type = "liquid"
        else:
            coda_type = "nasal"
    else:
        coda_type = "open"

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
        "coda_type": coda_type,
        "coda_closure_ms": round(coda_closure_ms, 1) if coda else None,
        "coda_burst_ms": round(coda_burst_ms, 1) if coda else None,
        "coda_tail_ms": round(coda_tail_ms, 1) if coda else None,
        "coda_detail": coda_detail,
        "coda_t0_ms": coda_t0_ms,
        "equal_rms": equal_rms,
        "snr_db": float(snr_db) if snr_db is not None else None,
        "bg_noise": "car_lowband" if snr_db is not None else None,
        "vowel_target_rms_dbfs": round(TARGET_RMS_DBFS + STRENGTH_DB[strength], 1),
        "vtln": round(vtln, 4),
        "tempo": round(tempo, 4),
        "spectral_tilt": round(spectral_tilt, 4),
        "age_group": age_group,
        "tract_len_cm": round(tract_len_cm, 2),
        "lip_rounding": round(lip_rounding, 3),
        "nasality": round(nasality, 3),
        "jitter": round(jitter, 4),
        "shimmer": round(shimmer, 3),
        "wall_loss": round(wall_loss, 3),
        "formant_nonlinear": formant_nonlinear,
        "locus_transition": round(locus_transition, 3),
        "locus_place": locus_place,
        "locus_transition_ms": round(locus_ms, 1),
        "coda_locus_transition_ms": round(coda_locus_ms, 1),
        "coarticulate": round(coarticulate, 3),
        "vowel_scale": round(vowel_scale, 3),
        "speaker_profile_id": spec.get("speaker_profile_id", "legacy_default"),
        "perturbation": {
            "vtln": round(vtln, 4),
            "f0_hz": round(float(f0), 2) if f0 is not None else None,
            "breathy_ratio": br,
            "tempo": round(tempo, 4),
            "spectral_tilt": round(spectral_tilt, 4),
            "snr_db": float(snr_db) if snr_db is not None else None,
        },
        "wav_sha256": hashlib.sha256(pcm_to_wav_bytes(pcm, sr)).hexdigest(),
    }
    if extra_labels:
        label.update(extra_labels)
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


def generate_dataset(preset, count, base_seed=20261230, snr_db=None, start_index=0,
                     coda_detail=True, anatomy=None):
    """Generate `count` samples of one preset; returns list of dicts.

    anatomy (optional dict) overlays v4 anatomy keys (tract_len_cm,
    lip_rounding, nasality, jitter, shimmer, wall_loss, formant_nonlinear) on
    every sampled spec; when None the legacy path is byte-identical.
    """
    items = []
    for i in range(start_index, start_index + count):
        seed = make_sample_seed(base_seed, i)
        spec = sample_spec(preset, seed, snr_db=snr_db)
        spec["coda_detail"] = bool(coda_detail)
        if anatomy:
            spec.update(anatomy)
        sample_id = "%s-%04d" % (preset, i)
        pcm, label = synthesize(spec, sample_id=sample_id)
        items.append({"label": label, "pcm": pcm})
    return items


def demographic_spec(group, index, base_seed=20261230, snr_db=None, whisper=False,
                     overrides=None, preset_label=None):
    """Deterministic spec for one age-group sample (matched by `index`).

    The same index uses the same seed AND the same core syllable for every
    group, so the 5 demographic profiles form a matched comparison.
    """
    if group not in DEMOGRAPHIC_PRESETS:
        raise ValueError("unknown age group: %r" % (group,))
    prof = dict(DEMOGRAPHIC_PRESETS[group])
    if overrides:
        prof.update(overrides)
    seed = make_sample_seed(base_seed, index)
    syllable, consonant, vowel = DEMO_SYLLABLES[index % len(DEMO_SYLLABLES)]
    rng = random.Random(seed ^ 0x51EC)
    vowel_ms = round(rng.uniform(180.0, 260.0), 1)
    f0 = None if whisper else float(prof["f0_hz"])
    br = 1.0 if whisper else float(prof["breath_ratio"])
    spec = dict(
        preset=preset_label or DEMOGRAPHIC_PRESET, seed=seed, vowel=vowel, vowel2=None,
        consonant=consonant, coda=None, strength="normal", f0_hz=f0, breath_ratio=br,
        equal_rms=False, vowel_ms=vowel_ms, spectral_tilt=float(prof["spectral_tilt"]),
        tempo=float(prof["tempo"]), age_group=group,
        tract_len_cm=float(prof["tract_len_cm"]), lip_rounding=float(prof["lip_rounding"]),
        nasality=float(prof["nasality"]), jitter=float(prof["jitter"]),
        shimmer=float(prof["shimmer"]), wall_loss=float(prof["wall_loss"]),
        formant_nonlinear=bool(prof["formant_nonlinear"]))
    if snr_db is not None:
        spec["snr_db"] = float(snr_db)
    return spec, syllable


def generate_demographics_dataset(count, groups=None, base_seed=20261230, snr_db=None,
                                  start_index=0, whisper=False, overrides=None,
                                  preset_label=None):
    """Generate matched demographic samples: for each group, `count` samples.

    Returns len(groups) * count items.  sample_id =
    all-demographics-<group>-<index> (or demographics-<group>-<index> when a
    single --age-group is used).  With whisper=True every profile keeps its
    tract/anatomy parameters but f0_hz = null and breath_ratio = 1.0.
    """
    if groups is None:
        groups = DEMOGRAPHIC_GROUPS
    items = []
    for group in groups:
        for i in range(start_index, start_index + count):
            spec, _syl = demographic_spec(
                group, i, base_seed=base_seed, snr_db=snr_db, whisper=whisper,
                overrides=overrides, preset_label=preset_label)
            sample_id = "%s-%s-%04d" % (preset_label or DEMOGRAPHIC_PRESET, group, i)
            pcm, label = synthesize(spec, sample_id=sample_id)
            label["demographic_index"] = i
            if whisper:
                label["whisper"] = True
            items.append({"label": label, "pcm": pcm})
    return items


def generate_multitempo_dataset(count, base_seed=20261230, snr_db=None, start_index=0):
    """One-shot pure-whisper (f0_hz = null, breath_ratio = 1.0) x 3 tempos.

    For each index a matched triplet is generated at tempo 0.7 (fast),
    1.0 (normal) and 1.5 (slow).  The three samples share the same seed,
    syllable, consonant, strength and vowel length BEFORE the tempo
    multiplier, so only segment durations differ (0.7 < 1.0 < 1.5).
    Returns 3 * count items.
    """
    items = []
    for i in range(start_index, start_index + count):
        seed = make_sample_seed(base_seed, i)
        base = sample_spec("pure_whisper_no_f0", seed, snr_db=snr_db)
        for tempo in MULTITEMPO_TEMPOS:
            spec = dict(base)
            spec["preset"] = MULTITEMPO_PRESET
            spec["tempo"] = float(tempo)
            sample_id = "%s-%04d-t%02d" % (MULTITEMPO_PRESET, i, int(round(tempo * 10)))
            pcm, label = synthesize(spec, sample_id=sample_id)
            label["tempo_group"] = i
            items.append({"label": label, "pcm": pcm})
    return items


def labels_jsonl(items):
    return "".join(json.dumps(it["label"], ensure_ascii=False, sort_keys=True) + "\n"
                   for it in items)


# --------------------------------------------------------------------------
# v5: coarticulated word / phrase synthesis (--text helper)
# --------------------------------------------------------------------------

def _trim_tail(pcm, tail_ms=TEXT_TAIL_KEEP_MS, sr=SR):
    """Cut a syllable clip after its last non-zero sample + tail_ms (v5 text)."""
    last = 0
    for k in range(len(pcm) - 1, -1, -1):
        if pcm[k] != 0:
            last = k
            break
    keep = int(round(tail_ms * sr / 1000.0))
    return list(pcm[:min(len(pcm), last + keep)])


def _crossfade_join(buf, nxt, fade_n):
    """Equal-power crossfade: overlap buf's last fade_n samples with nxt's
    first fade_n samples (output length = len(buf) + len(nxt) - f)."""
    if fade_n <= 0 or not buf or not nxt:
        return list(buf) + list(nxt)
    f = min(int(fade_n), len(buf), len(nxt))
    if f <= 0:
        return list(buf) + list(nxt)
    out = list(buf[:-f])
    for i in range(f):
        w = math.pi * 0.5 * (i + 1) / float(f)
        out.append(buf[len(buf) - f + i] * math.cos(w) + nxt[i] * math.sin(w))
    out.extend(nxt[f:])
    return out


def synthesize_text(text, seed=20261230, f0_hz=130.0, breathy_ratio=0.2,
                    strength="normal", locus_transition=0.0, coarticulate=0.0,
                    wall_loss=0.0, vowel_scale=1.0, tract_len_cm=DEFAULT_TRACT_LEN_CM,
                    lip_rounding=0.0, nasality=0.0, jitter=0.0, shimmer=0.0,
                    formant_nonlinear=False, vtln=1.0, tempo=1.0, spectral_tilt=0.0,
                    snr_db=None, coda_detail=True, ae_e_distinct=True,
                    preset=None, sample_id=None):
    """v5 word/phrase helper: synthesise a Hangul string as ONE clip.

    Each syllable j uses the hangul_weighted seed recipe (seed + j*7) and the
    v5 settings.  With coarticulate=0 the syllables are joined with the legacy
    100 ms silent gap (byte-identical to the legacy word assembly); with
    coarticulate>0 adjacent syllables are equal-power crossfaded (overlap up
    to COARTIC_FADE_MAX_MS * amount, no silent gap) and the voiced F0 falls
    smoothly across the word (up to COARTIC_F0_DECLINATION_MAX * amount).
    f0_hz=None or <= 0 gives a pure voiceless whisper (breath_ratio 1.0).
    """
    import hangul_weighted as hw  # local import: hangul_weighted imports us

    if not isinstance(text, str) or not text.strip():
        raise ValueError("text must be a non-empty Hangul string")
    syllables = [ch for ch in text if not ch.isspace()]
    for ch in syllables:
        hw.decompose(ch)  # validates every character is a modern Hangul syllable
    if not (0.0 <= float(locus_transition) <= 1.0):
        raise ValueError("locus_transition out of range (0..1): %r" % (locus_transition,))
    if not (0.0 <= float(coarticulate) <= 1.0):
        raise ValueError("coarticulate out of range (0..1): %r" % (coarticulate,))
    if not (VOWEL_SCALE_MIN <= float(vowel_scale) <= VOWEL_SCALE_MAX):
        raise ValueError("vowel_scale out of range (%.1f..%.1f): %r"
                         % (VOWEL_SCALE_MIN, VOWEL_SCALE_MAX, vowel_scale))
    whisper = f0_hz is None or float(f0_hz) <= 0.0
    n_syl = len(syllables)
    decl = 0.0
    if not whisper and n_syl > 1:
        decl = COARTIC_F0_DECLINATION_MAX * float(coarticulate)
    fade_ms = COARTIC_FADE_MAX_MS * float(coarticulate)
    fade_n = int(round(fade_ms * SR / 1000.0)) if coarticulate > 0.0 else 0
    if preset:
        preset_name = preset
    elif (locus_transition > 0.0 or coarticulate > 0.0 or vowel_scale != 1.0
          or wall_loss > 0.0):
        preset_name = STT_NATURAL_PRESET
    else:
        preset_name = "hangul_text"

    total = []
    syl_labels = []
    for j, ch in enumerate(syllables):
        syl_seed = int(seed) + j * 7
        if whisper:
            f0_j = 0.0
            br_j = 1.0
        else:
            frac = (j / float(n_syl - 1)) if n_syl > 1 else 0.0
            f0_j = round(float(f0_hz) * (1.0 - decl * frac), 2)
            br_j = float(breathy_ratio)
        ov = {"vtln": float(vtln), "f0_hz": f0_j, "breathy_ratio": br_j,
              "tempo": float(tempo), "spectral_tilt": float(spectral_tilt),
              "snr_db": snr_db}
        spec, extra, _pert = hw.build_syllable_spec(
            ch, syl_seed, "text_" + preset_name, {}, overrides=ov,
            strength=strength, ae_e_distinct=ae_e_distinct, coda_detail=coda_detail)
        spec["preset"] = preset_name
        spec["lead_ms"] = 0.0
        spec["locus_transition"] = float(locus_transition)
        spec["coarticulate"] = float(coarticulate)
        spec["vowel_scale"] = float(vowel_scale)
        spec["tract_len_cm"] = float(tract_len_cm)
        spec["lip_rounding"] = float(lip_rounding)
        spec["nasality"] = float(nasality)
        spec["jitter"] = float(jitter)
        spec["shimmer"] = float(shimmer)
        spec["wall_loss"] = float(wall_loss)
        spec["formant_nonlinear"] = bool(formant_nonlinear)
        sid = ("%s-s%02d" % (sample_id, j)) if sample_id else (
            "%s-%d-s%02d" % (preset_name, seed, j))
        pcm, lab = synthesize(spec, sample_id=sid, extra_labels=extra)
        body = _trim_tail(pcm)
        if j == 0:
            total = list(body)
        elif coarticulate > 0.0:
            total = _crossfade_join(total, body, fade_n)
        else:
            total.extend([0] * int(round(COARTIC_LEGACY_GAP_MS * SR / 1000.0)))
            total.extend(body)
        syl_labels.append({
            "sample_id": sid, "syllable": ch, "seed": syl_seed,
            "consonant": spec.get("consonant"), "vowel": spec["vowel"],
            "vowel2": spec.get("vowel2"), "coda": spec.get("coda"),
            "vowel_ms": lab["vowel_ms"], "f0_hz": lab["f0_hz"],
            "breath_ratio": lab["breath_ratio"],
            "t0_ms": lab["t0_ms"], "vowel_onset_ms": lab["vowel_onset_ms"],
            "vowel_end_ms": lab["vowel_end_ms"],
            "duration_ms": lab["duration_ms"],
            "locus_place": lab["locus_place"],
            "locus_transition_ms": lab["locus_transition_ms"],
            "coda_locus_transition_ms": lab["coda_locus_transition_ms"],
        })

    total_pcm = [max(-32768, min(32767, int(round(v)))) for v in total]
    label = {
        "sample_id": sample_id if sample_id is not None else (
            "%s-%d" % (preset_name, seed)),
        "preset": preset_name,
        "kind": "text",
        "text": "".join(syllables),
        "seed": int(seed),
        "sr_hz": SR,
        "n_syllables": n_syl,
        "n_samples": len(total_pcm),
        "duration_ms": round(len(total_pcm) * 1000.0 / SR, 2),
        "f0_hz": None if whisper else round(float(f0_hz), 2),
        "breath_ratio": 1.0 if whisper else float(breathy_ratio),
        "strength": strength,
        "locus_transition": round(float(locus_transition), 3),
        "coarticulate": round(float(coarticulate), 3),
        "coarticulate_fade_ms": round(fade_ms, 1),
        "f0_declination": round(decl, 4),
        "vowel_scale": round(float(vowel_scale), 3),
        "tract_len_cm": round(float(tract_len_cm), 2),
        "lip_rounding": round(float(lip_rounding), 3),
        "nasality": round(float(nasality), 3),
        "jitter": round(float(jitter), 4),
        "shimmer": round(float(shimmer), 3),
        "wall_loss": round(float(wall_loss), 3),
        "formant_nonlinear": bool(formant_nonlinear),
        "vtln": round(float(vtln), 4),
        "tempo": round(float(tempo), 4),
        "spectral_tilt": round(float(spectral_tilt), 4),
        "snr_db": float(snr_db) if snr_db is not None else None,
        "coda_detail": bool(coda_detail),
        "ae_e_mode": "distinct" if ae_e_distinct else "merged",
        "syllables": syl_labels,
        "wav_sha256": hashlib.sha256(pcm_to_wav_bytes(total_pcm, sr=SR)).hexdigest(),
    }
    return total_pcm, label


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


def build_parser():
    ap = argparse.ArgumentParser(
        description="Deterministic physical whisper synthesiser (pure stdlib) "
                    "with v4 demographics and oral/vocal-tract anatomy.")
    ap.add_argument("--preset",
                    choices=list(PRESETS) + ["all", MULTITEMPO_PRESET, DEMOGRAPHIC_PRESET,
                                             STT_NATURAL_PRESET],
                    default=None,
                    help="preset name (default breathy_voiced, or hangul_text with --text); "
                         "whisper-multitempo = pure whisper (f0_hz=0, "
                         "breathy_ratio=1.0) at tempo 0.7/1.0/1.5 (3 samples per count); "
                         "all-demographics = 5 matched age profiles (5 samples per count); "
                         "stt-natural = locus_transition 1.0 + coarticulate 0.8 + "
                         "wall_loss 0.35 + vowel_scale 1.32 (use with --text)")
    ap.add_argument("--count", type=int, default=4, help="samples per preset / per age group")
    ap.add_argument("--seed", type=int, default=20261230)
    ap.add_argument("--out-dir", default=None,
                    help="write labels.jsonl (and WAVs with --wav) here")
    ap.add_argument("--wav", action="store_true",
                    help="also write 16 kHz mono WAV files (do not commit them)")
    ap.add_argument("--snr-db", type=float, default=None,
                    help="mix low-band car/road background noise at this SNR (dB)")
    ap.add_argument("--legacy-coda", action="store_true",
                    help="legacy v2 coda acoustics (default: v3 open/plosive/nasal/liquid)")
    # ---- v4: demographics + anatomy ----
    ap.add_argument("--age-group", choices=list(DEMOGRAPHIC_GROUPS), default=None,
                    help="v4 demographic profile: adult_male | adult_female | child | "
                         "elder_male | elder_female (5 matched profiles with "
                         "--preset all-demographics)")
    ap.add_argument("--whisper", action="store_true",
                    help="v4: force voiceless whisper (f0_hz=null, breath_ratio=1.0) on "
                         "the chosen age group / demographic preset")
    ap.add_argument("--tract-len-cm", type=float, default=None,
                    help="v4 vocal-tract length 8.5..21.0 cm (default 17.5 adult male); "
                         "scale = 17.5/L scales F1..F4 and bandwidths")
    ap.add_argument("--lip-rounding", type=float, default=None,
                    help="v4 lip rounding/protrusion 0..1 (lower F1..F4, stronger on 우/오)")
    ap.add_argument("--nasality", type=float, default=None,
                    help="v4 nasal coupling 0..1 (~275 Hz nasal pole + ~1 kHz notch)")
    ap.add_argument("--jitter", type=float, default=None,
                    help="v4 glottal period jitter 0..0.05 (voiced source only)")
    ap.add_argument("--shimmer", type=float, default=None,
                    help="v4 glottal amplitude shimmer 0..0.30 (voiced source only)")
    ap.add_argument("--wall-loss", type=float, default=None,
                    help="v4 soft oral-wall loss 0..1 (F1>F2>F3>F4 bandwidth widening + "
                         "high-frequency damping; default 0.0, 0.35-0.50 in presets)")
    ap.add_argument("--formant-nonlinear", action="store_true",
                    help="v4 nonlinear F2..F4 compression (gamma 0.92/0.80/0.70) for "
                         "short child / female tracts")
    # ---- v5: consonant locus transition + coarticulation + text helper ----
    ap.add_argument("--locus-transition", type=float, default=None,
                    help="v5 consonant articulation-place F2/F3 locus transition 0..1 "
                         "(default 0.0; stt-natural preset 1.0)")
    ap.add_argument("--coarticulate", type=float, default=None,
                    help="v5 syllable crossfade coarticulation 0..1 (with --text; "
                         "default 0.0, stt-natural preset 0.8)")
    ap.add_argument("--vowel-scale", type=float, default=None,
                    help="v5 vowel length multiplier 0.5..2.0 (default 1.0; "
                         "stt-natural preset 1.32 = +32%%)")
    ap.add_argument("--text", default=None,
                    help="v5 Hangul word/phrase helper: whitespace-separated tokens, "
                         "each synthesised as one coarticulated sample")
    ap.add_argument("--f0-hz", type=float, default=None,
                    help="v5 text mode voiced F0 in Hz (0 = pure whisper f0_hz=null; "
                         "default 130.0)")
    ap.add_argument("--breathy-ratio", type=float, default=None,
                    help="v5 text mode breath_ratio 0..1 (default 0.2 voiced / 1.0 whisper)")
    return ap


def main(argv=None):
    ap = build_parser()
    args = ap.parse_args(argv)
    if args.preset is None:
        args.preset = "hangul_text" if args.text is not None else "breathy_voiced"

    anatomy = {}
    if args.tract_len_cm is not None:
        anatomy["tract_len_cm"] = float(args.tract_len_cm)
    if args.lip_rounding is not None:
        anatomy["lip_rounding"] = float(args.lip_rounding)
    if args.nasality is not None:
        anatomy["nasality"] = float(args.nasality)
    if args.jitter is not None:
        anatomy["jitter"] = float(args.jitter)
    if args.shimmer is not None:
        anatomy["shimmer"] = float(args.shimmer)
    if args.wall_loss is not None:
        anatomy["wall_loss"] = float(args.wall_loss)
    if args.formant_nonlinear:
        anatomy["formant_nonlinear"] = True

    # ---- v5: locus / coarticulation / vowel stretch (stt-natural preset) ----
    stt_natural = args.preset == STT_NATURAL_PRESET
    locus_transition = args.locus_transition
    coarticulate = args.coarticulate
    vowel_scale = args.vowel_scale
    if stt_natural:
        if locus_transition is None:
            locus_transition = STT_NATURAL_DEFAULTS["locus_transition"]
        if coarticulate is None:
            coarticulate = STT_NATURAL_DEFAULTS["coarticulate"]
        if vowel_scale is None:
            vowel_scale = STT_NATURAL_DEFAULTS["vowel_scale"]
        if "wall_loss" not in anatomy:
            anatomy["wall_loss"] = STT_NATURAL_DEFAULTS["wall_loss"]
    if locus_transition is not None:
        anatomy["locus_transition"] = float(locus_transition)
    if coarticulate is not None:
        anatomy["coarticulate"] = float(coarticulate)
    if vowel_scale is not None:
        anatomy["vowel_scale"] = float(vowel_scale)

    items = []
    if args.text is not None or stt_natural:
        # ---- v5 text helper: one coarticulated sample per whitespace token ----
        if args.text is not None:
            tokens = [t for t in args.text.split() if t]
            if not tokens:
                print("error: --text is empty", file=sys.stderr)
                return 2
        else:
            tokens = [syl for syl, _c, _v in DEMO_SYLLABLES]
        if args.f0_hz is None:
            f0 = 130.0  # stt-natural default: natural voiced 130 Hz voice
        elif args.f0_hz <= 0.0:
            f0 = None
        else:
            f0 = float(args.f0_hz)
        if args.breathy_ratio is None:
            br = 1.0 if f0 is None else 0.2
        else:
            br = float(args.breathy_ratio)
        if f0 is None and abs(br - 1.0) > 1e-9:
            print("error: pure whisper (--f0-hz 0) requires --breathy-ratio 1.0",
                  file=sys.stderr)
            return 2
        for i, tok in enumerate(tokens):
            sid = "%s-text-%04d" % (args.preset, i)
            seed_i = make_sample_seed(args.seed, i)
            try:
                pcm, lab = synthesize_text(
                    tok, seed=seed_i, f0_hz=f0, breathy_ratio=br,
                    strength="normal",
                    locus_transition=anatomy.get("locus_transition", 0.0),
                    coarticulate=anatomy.get("coarticulate", 0.0),
                    vowel_scale=anatomy.get("vowel_scale", 1.0),
                    wall_loss=anatomy.get("wall_loss", 0.0),
                    tract_len_cm=anatomy.get("tract_len_cm", DEFAULT_TRACT_LEN_CM),
                    lip_rounding=anatomy.get("lip_rounding", 0.0),
                    nasality=anatomy.get("nasality", 0.0),
                    jitter=anatomy.get("jitter", 0.0),
                    shimmer=anatomy.get("shimmer", 0.0),
                    formant_nonlinear=anatomy.get("formant_nonlinear", False),
                    preset=args.preset, sample_id=sid)
            except ValueError as exc:
                print("error: %s" % exc, file=sys.stderr)
                return 2
            items.append({"label": lab, "pcm": pcm})
        print("%s: %d text samples" % (args.preset, len(items)))
    elif args.preset == DEMOGRAPHIC_PRESET or args.age_group is not None:
        if args.preset == DEMOGRAPHIC_PRESET and args.age_group is not None:
            print("error: choose either --preset all-demographics or --age-group", file=sys.stderr)
            return 2
        if args.preset == DEMOGRAPHIC_PRESET:
            groups = list(DEMOGRAPHIC_GROUPS)
        else:
            groups = [args.age_group]
        batch = generate_demographics_dataset(
            args.count, groups=groups, base_seed=args.seed, snr_db=args.snr_db,
            whisper=args.whisper, overrides=anatomy or None,
            preset_label=DEMOGRAPHIC_PRESET)
        items.extend(batch)
        for g in groups:
            print("%s %s: %d samples" % (DEMOGRAPHIC_PRESET, g, args.count))
    elif args.preset == MULTITEMPO_PRESET:
        batch = generate_multitempo_dataset(args.count, args.seed, snr_db=args.snr_db,
                                            start_index=len(items))
        if anatomy:
            # anatomy overrides on top of the sampled multi-tempo specs
            batch = []
            for i in range(args.count):
                seed = make_sample_seed(args.seed, i)
                base = sample_spec("pure_whisper_no_f0", seed, snr_db=args.snr_db)
                for tempo in MULTITEMPO_TEMPOS:
                    spec = dict(base)
                    spec["preset"] = MULTITEMPO_PRESET
                    spec["tempo"] = float(tempo)
                    spec.update(anatomy)
                    sid = "%s-%04d-t%02d" % (MULTITEMPO_PRESET, i, int(round(tempo * 10)))
                    pcm, lab = synthesize(spec, sample_id=sid)
                    lab["tempo_group"] = i
                    batch.append({"label": lab, "pcm": pcm})
        items.extend(batch)
        print("%s: %d samples" % (MULTITEMPO_PRESET, len(batch)))
    else:
        presets = PRESETS if args.preset == "all" else (args.preset,)
        for p in presets:
            batch = generate_dataset(p, args.count, args.seed, snr_db=args.snr_db,
                                     start_index=len(items),
                                     coda_detail=not args.legacy_coda,
                                     anatomy=anatomy or None)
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
              "--preset breathy_voiced|pure_whisper_no_f0|weak_consonant_t0|all|"
              "whisper-multitempo|all-demographics "
              "--count N --seed S [--out-dir DIR] [--wav] [--snr-db 10] [--legacy-coda]")
        print("       [--age-group adult_male|adult_female|child|elder_male|elder_female] "
              "[--whisper] [--tract-len-cm 17.5] [--lip-rounding 0] [--nasality 0]")
        print("       [--jitter 0] [--shimmer 0] [--wall-loss 0] [--formant-nonlinear]")
        print("       [--locus-transition 0] [--coarticulate 0] [--vowel-scale 1.0] "
              "[--text \"가나다\"] [--f0-hz 130] [--breathy-ratio 0.2]")
        print("       --preset stt-natural = locus 1.0 + coarticulate 0.8 + wall_loss 0.35 + "
              "vowel_scale 1.32")
        print("see SPEC.md / README.md; contract tests: python test_phys_whisper_synth.py")
        sys.exit(0)
    sys.exit(main())
