#!/usr/bin/env python3
"""Contract tests for the v5 consonant locus transition + coarticulation.

Run:  python test_v5_locus.py

Covers the v5 additions (pure stdlib, deterministic, no arguments):
  1. neutral v5 defaults (locus_transition=0.0, coarticulate=0.0,
     vowel_scale=1.0) are byte-identical to the legacy synthesis, every label
     carries the v5 metadata keys, ranges are validated;
  2. articulation-place locus tables: bilabial F2 down-locus, alveolar F2
     up-locus, velar pinch (F2=F3) low before back vowels / high before front
     vowels, nasal 250-300 Hz F1 murmur locus, liquid lowered F3, transition
     lengths 35-65 ms (nasal 20-30 ms, liquid 25-35 ms), amount blending;
  3. measured vowel-onset F2 transition direction: 바 early F2 << 다 early F2,
     가 velar pinch, 기 (front) high vs 구 (back) low, and no transition at 0.0;
  4. nasal/liquid coda glide: vowel tail moves toward the coda locus
     (low-band nasal energy appears, F2 band falls) only when locus > 0;
  5. coarticulation: --text "가나다" crossfade removes the 100 ms silence gap
     (longest low-energy run 145 ms -> 45 ms), shortens the word, F0 declines,
     equal-power crossfade arithmetic; coarticulate=0 keeps legacy 100 ms gaps;
  6. text helper determinism + CLI (--preset stt-natural --text ... --wav),
     whisper (--f0-hz 0) stays voiceless, demo syllables without --text;
  7. stt-natural preset: locus=1.0, coarticulate=0.8, wall_loss=0.35,
     vowel_scale in +25..40% (+32% measured);
  8. determinism, results/v5_stt_ab.json schema, local public-safety scan
     (0 hits) and no WAV committed in the folder.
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
import hangul_weighted as hw  # noqa: E402
import test_phys_whisper_synth as T  # noqa: E402

METRICS = []
SR = pws.SR


def metric(name, value):
    METRICS.append((name, value))


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)


def syll_spec(syllable, seed=20261230, f0=130.0, br=0.0, **kw):
    """Hangul syllable spec (v4/v5 neutral unless kw overrides)."""
    ov = {"vtln": 1.0, "f0_hz": (0.0 if f0 is None else f0),
          "breathy_ratio": (1.0 if f0 is None else br), "tempo": 1.0,
          "spectral_tilt": 0.0, "snr_db": None}
    spec, _extra, _pert = hw.build_syllable_spec(
        syllable, seed, "v5test", {}, overrides=ov, strength="normal",
        ae_e_distinct=True, coda_detail=True)
    spec["lead_ms"] = 0.0
    spec.update(kw)
    return spec


def region(pcm, a_ms, b_ms):
    i0 = max(0, int(round(a_ms * SR / 1000.0)))
    i1 = max(i0, min(len(pcm), int(round(b_ms * SR / 1000.0))))
    return [v / 32768.0 for v in pcm[i0:i1]]


def frac(seg, lo, hi):
    return T.band_fraction(seg, lo, hi, 60.0, 7800.0)


def longest_low_run_ms(pcm, rel=0.01, frame_ms=5.0):
    """Longest run where the 5 ms frame peak stays below rel * clip peak."""
    fl = int(round(frame_ms * SR / 1000.0))
    peak = max(abs(v) for v in pcm) if pcm else 0
    if peak == 0:
        return len(pcm) * 1000.0 / SR
    thr = rel * peak
    best = 0
    cur = 0
    for i in range(0, max(1, len(pcm) - fl + 1), fl):
        if max(abs(v) for v in pcm[i:i + fl]) < thr:
            cur += fl
            if cur > best:
                best = cur
        else:
            cur = 0
    return best * 1000.0 / SR


# --------------------------------------------------------------------------
# 1. neutral defaults byte-identical + v5 metadata + validation
# --------------------------------------------------------------------------

def test_neutral_v5_defaults_byte_identical():
    specs = [
        syll_spec("가"),
        syll_spec("바", f0=None),
        syll_spec("간", coda_detail=True, wall_loss=0.35),
        syll_spec("라", locus_transition=0.0, coarticulate=0.0, vowel_scale=1.0),
    ]
    for sp in specs:
        pcm_a, lab_a = pws.synthesize(dict(sp), "legacy")
        neutral = dict(sp)
        neutral.pop("locus_transition", None)
        neutral.pop("coarticulate", None)
        neutral.pop("vowel_scale", None)
        pcm_b, lab_b = pws.synthesize(neutral, "legacy")
        check(pcm_a == pcm_b, "neutral v5 keys must not change PCM bytes")
        check(lab_a["wav_sha256"] == lab_b["wav_sha256"],
              "neutral v5 keys must not change WAV sha256")
    lab = pws.synthesize(syll_spec("가"), "meta")[1]
    for key in ("locus_transition", "locus_place", "locus_transition_ms",
                "coda_locus_transition_ms", "coarticulate", "vowel_scale"):
        check(key in lab, "label missing v5 metadata key %s" % key)
    check(lab["locus_transition"] == 0.0 and lab["locus_place"] is None
          and lab["locus_transition_ms"] == 0.0
          and lab["coda_locus_transition_ms"] == 0.0
          and lab["coarticulate"] == 0.0 and lab["vowel_scale"] == 1.0,
          "neutral v5 metadata defaults wrong")

    bad = [dict(locus_transition=-0.1), dict(locus_transition=1.5),
           dict(coarticulate=-0.1), dict(coarticulate=1.2),
           dict(vowel_scale=0.4), dict(vowel_scale=2.5)]
    for kw in bad:
        raised = False
        try:
            pws.synthesize(syll_spec("가", **kw), "bad")
        except ValueError:
            raised = True
        check(raised, "out-of-range v5 value must raise ValueError: %r" % (kw,))
    metric("v5_neutral_byte_identical", True)
    metric("v5_validation_cases", len(bad))


# --------------------------------------------------------------------------
# 2. articulation-place locus tables and transition lengths
# --------------------------------------------------------------------------

def test_locus_tables_place_directions():
    # target table for 아: F1 800, F2 1200, F3 2500
    tgt_a, gains_a = pws.vowel_formant_table("아")
    check(abs(tgt_a[1][0] - 1200.0) < 1e-9, "아 target F2 must be 1200 Hz")

    bil, g = pws.locus_formant_table("bilabial", "아", amount=1.0)
    alv, _ = pws.locus_formant_table("alveolar", "아", amount=1.0)
    vel, _ = pws.locus_formant_table("velar_back", "아", amount=1.0)
    check(g == gains_a, "locus gains must equal the vowel table gains")
    check(200.0 <= bil[0][0] <= 300.0, "bilabial F1 locus must be 200-300 Hz (%.0f)" % bil[0][0])
    check(700.0 <= bil[1][0] <= 900.0, "bilabial F2 locus must be 700-900 Hz (%.0f)" % bil[1][0])
    check(2000.0 <= bil[2][0] <= 2300.0, "bilabial F3 locus ~2200 Hz (%.0f)" % bil[2][0])
    check(bil[1][0] < tgt_a[1][0], "bilabial F2 locus must lie BELOW the vowel F2 target")
    check(1700.0 <= alv[1][0] <= 1900.0, "alveolar F2 locus must be 1700-1900 Hz (%.0f)" % alv[1][0])
    check(2500.0 <= alv[2][0] <= 2700.0, "alveolar F3 locus ~2600 Hz (%.0f)" % alv[2][0])
    check(alv[1][0] > tgt_a[1][0], "alveolar F2 locus must lie ABOVE the vowel F2 target")
    check(1200.0 <= vel[1][0] <= 1400.0 and abs(vel[1][0] - vel[2][0]) < 1e-9,
          "velar pinch before a back vowel must converge F2=F3 at 1200-1400 Hz")

    # velar pinch before a front vowel (이): F2=F3 at 2000-2300 Hz
    vel_f, _ = pws.locus_formant_table("velar_front", "이", amount=1.0)
    vel_b, _ = pws.locus_formant_table("velar_back", "이", amount=1.0)
    check(2000.0 <= vel_f[1][0] <= 2300.0 and abs(vel_f[1][0] - vel_f[2][0]) < 1e-9,
          "velar pinch before a front vowel must converge at 2000-2300 Hz")
    check(vel_f[1][0] > vel_b[1][0] + 600.0,
          "front-vowel velar pinch %.0f must sit well above back-vowel %.0f"
          % (vel_f[1][0], vel_b[1][0]))
    check(pws.consonant_locus_place("ㄱ", "이") == "velar_front"
          and pws.consonant_locus_place("ㄱ", "우") == "velar_back"
          and pws.consonant_locus_place("ㅇ", "아") is None
          and pws.consonant_locus_place("ㅎ", "아") is None,
          "consonant_locus_place mapping (velar front/back, ㅇ/ㅎ none)")

    # nasal murmurs: low 250-300 Hz F1 locus; liquid: lowered F3
    nas_n, _ = pws.locus_formant_table("nasal_alveolar", "아", amount=1.0)
    nas_m, _ = pws.locus_formant_table("nasal_bilabial", "아", amount=1.0)
    liq, _ = pws.locus_formant_table("liquid", "아", amount=1.0)
    for tab in (nas_n, nas_m):
        check(250.0 <= tab[0][0] <= 300.0,
              "nasal onset F1 locus must be 250-300 Hz (%.0f)" % tab[0][0])
    check(liq[2][0] < tgt_a[2][0], "liquid F3 locus must be lowered below the vowel F3")
    check(nas_m[1][0] < nas_n[1][0], "ㅁ F2 locus must be lower than ㄴ F2 locus")

    # transition lengths: obstruent 35-65 ms, nasal 20-30 ms, liquid 25-35 ms
    check(pws.locus_transition_ms("bilabial", 0.0) == 0.0, "amount 0 -> 0 ms")
    check(pws.locus_transition_ms("bilabial", 1.0) == 65.0, "amount 1 -> 65 ms")
    check(35.0 <= pws.locus_transition_ms("alveolar", 0.5) <= 65.0,
          "half amount stays inside 35-65 ms")
    check(pws.locus_transition_ms("nasal_alveolar", 1.0) == 30.0
          and pws.locus_transition_ms("nasal_bilabial", 0.2) >= 20.0,
          "nasal transitions stay in 20-30 ms")
    check(pws.locus_transition_ms("liquid", 1.0) == 35.0
          and pws.locus_transition_ms("liquid", 0.5) >= 25.0,
          "liquid transitions stay in 25-35 ms")

    # amount blending: 0.0 reproduces the vowel target, 1.0 the full locus
    zero, _ = pws.locus_formant_table("bilabial", "아", amount=0.0)
    check(all(abs(zero[k][0] - tgt_a[k][0]) < 1e-9 for k in range(3)),
          "amount 0 must equal the vowel target table")
    half, _ = pws.locus_formant_table("bilabial", "아", amount=0.5)
    check(abs(half[1][0] - 0.5 * (bil[1][0] + tgt_a[1][0])) < 1e-9,
          "amount 0.5 must sit halfway between locus and target")
    metric("locus_f2_bilabial_hz", round(bil[1][0]))
    metric("locus_f2_alveolar_hz", round(alv[1][0]))
    metric("locus_velar_pinch_hz", [round(vel[1][0]), round(vel_f[1][0])])
    metric("locus_transition_ms", [pws.locus_transition_ms("bilabial", 0.0),
                                   pws.locus_transition_ms("bilabial", 0.5),
                                   pws.locus_transition_ms("bilabial", 1.0)])

    # the locus scales with the tract (same factor as vowel targets)
    small, _ = pws.locus_formant_table("alveolar", "아", tract_len_cm=14.1, amount=1.0)
    check(abs(small[1][0] / alv[1][0] - 17.5 / 14.1) < 1e-9,
          "locus formants must follow the tract scale 17.5/L")


# --------------------------------------------------------------------------
# 3. measured vowel-onset F2 transition direction (bilabial / alveolar / velar)
# --------------------------------------------------------------------------

def test_locus_measured_f2_transition_direction():
    pcm = {}
    lab = {}
    for syl in ("바", "다", "가", "기", "구"):
        p, l = pws.synthesize(syll_spec(syl, locus_transition=1.0), "loc")
        pcm[syl], lab[syl] = p, l
        check(l["locus_transition"] == 1.0 and l["locus_transition_ms"] == 65.0,
              "%s must carry a 65 ms locus transition" % syl)

    def early(syl):
        v0 = lab[syl]["vowel_onset_ms"]
        return region(pcm[syl], v0 + 3.0, v0 + 28.0)

    def late(syl):
        v1 = lab[syl]["vowel_end_ms"]
        return region(pcm[syl], v1 - 40.0, v1 - 4.0)

    # bilabial: F2 down-locus (~800 Hz) -> low-F2 energy dominates the onset
    e_ba, e_da, e_ga = early("바"), early("다"), early("가")
    lo_ba, lo_da = frac(e_ba, 650.0, 950.0), frac(e_da, 650.0, 950.0)
    hi_ba, hi_da = frac(e_ba, 1650.0, 1950.0), frac(e_da, 1650.0, 1950.0)
    check(lo_ba > 3.0 * lo_da,
          "바 early low-F2 band must dominate 다: %.4f vs %.4f" % (lo_ba, lo_da))
    check(hi_da > 3.0 * hi_ba,
          "다 early high-F2 band (alveolar locus) must dominate 바: %.4f vs %.4f"
          % (hi_da, hi_ba))
    check(lo_ba > frac(e_ga, 650.0, 950.0),
          "velar 가 must not show the bilabial low-F2 locus")
    # the transition moves toward the vowel target: late windows converge
    l_ba, l_da = frac(late("바"), 650.0, 950.0), frac(late("다"), 650.0, 950.0)
    check(l_ba > 3.0 * lo_ba, "바 F2 must rise toward the 아 target by the vowel end")
    check(abs(l_ba - l_da) < 0.25 * max(l_ba, l_da),
          "late-vowel spectra of 바/다 must converge on the same 아 target")

    # velar pinch: front vowel 이 starts high (~2150 Hz), back vowel 구 low (~1300 Hz)
    e_gi, e_gu = early("기"), early("구")
    hi_gi = frac(e_gi, 1950.0, 2350.0)
    hi_gu = frac(e_gu, 1950.0, 2350.0)
    check(hi_gi > 2.0 * hi_gu,
          "기 (front vowel velar pinch) must show high F2/F3 onset energy vs 구: "
          "%.4f vs %.4f" % (hi_gi, hi_gu))
    check(lab["기"]["locus_place"] == "velar_front"
          and lab["구"]["locus_place"] == "velar_back"
          and lab["바"]["locus_place"] == "bilabial"
          and lab["다"]["locus_place"] == "alveolar",
          "locus_place labels: %s" % [lab[s]["locus_place"] for s in ("바", "다", "기", "구")])

    # neutral (locus 0): 바/다/가 share the same steady onset (no place cue)
    flat = {}
    for syl in ("바", "다", "가"):
        p, l = pws.synthesize(syll_spec(syl), "flat")
        v0 = l["vowel_onset_ms"]
        flat[syl] = frac(region(p, v0 + 3.0, v0 + 28.0), 650.0, 950.0)
    check(max(flat.values()) - min(flat.values()) < 0.05,
          "neutral synthesis must not carry a place cue: %s" % flat)
    metric("locus_early_low_band_ba_da_ga", [round(lo_ba, 4), round(lo_da, 4),
                                              round(frac(e_ga, 650.0, 950.0), 4)])
    metric("locus_early_high_band_da_ba", [round(hi_da, 4), round(hi_ba, 4)])
    metric("locus_velar_front_back_high_gi_gu", [round(hi_gi, 4), round(hi_gu, 4)])
    metric("locus_neutral_flat_low_band", [round(flat[s], 4) for s in ("바", "다", "가")])


# --------------------------------------------------------------------------
# 4. nasal / liquid coda glide at the end of the vowel
# --------------------------------------------------------------------------

def test_coda_locus_glide_nasal_and_liquid():
    tails = {}
    for syl in ("간", "감", "강", "갈", "가"):
        pcm, lab = pws.synthesize(syll_spec(syl, locus_transition=1.0), "coda")
        v0, v1 = lab["vowel_onset_ms"], lab["vowel_end_ms"]
        mid = region(pcm, v0 + (v1 - v0) * 0.4, v0 + (v1 - v0) * 0.6)
        tail = region(pcm, v1 - 25.0, v1 - 1.0)
        low_mid, low_tail = frac(mid, 220.0, 330.0), frac(tail, 220.0, 330.0)
        f2_mid, f2_tail = frac(mid, 1000.0, 1350.0), frac(tail, 1000.0, 1350.0)
        tails[syl] = (low_mid, low_tail, f2_mid, f2_tail, lab["coda_locus_transition_ms"])
    for syl in ("간", "감", "강"):
        low_mid, low_tail, f2_mid, f2_tail, coda_ms = tails[syl]
        check(coda_ms == 30.0, "%s nasal coda glide must be 30 ms (got %s)" % (syl, coda_ms))
        check(low_tail > 10.0 * max(low_mid, 1e-4) and low_tail > 0.02,
              "%s vowel tail must gain 220-330 Hz nasal-band energy: %.4f -> %.4f"
              % (syl, low_mid, low_tail))
        check(f2_tail < 0.8 * f2_mid,
              "%s F2 band must fall toward the nasal locus at the vowel end: %.4f -> %.4f"
              % (syl, f2_mid, f2_tail))
    check(tails["간"][3] < 0.5 * tails["간"][2],
          "alveolar nasal coda(간) F2 band must fall strongly (< 50%%): %.4f -> %.4f"
          % (tails["간"][2], tails["간"][3]))
    check(tails["강"][3] < 0.8 * tails["강"][2], "velar nasal coda(강) F2 band must fall toward 1100 Hz")
    low_mid, low_tail, f2_mid, f2_tail, coda_ms = tails["갈"]
    check(coda_ms == 35.0, "갈 liquid coda glide must be 35 ms (got %s)" % coda_ms)
    check(low_tail > 10.0 * max(low_mid, 1e-4),
          "갈 vowel tail must glide toward the lowered-F3 liquid locus: %.4f -> %.4f"
          % (low_mid, low_tail))
    low_mid, low_tail, f2_mid, f2_tail, coda_ms = tails["가"]
    check(coda_ms == 0.0 and low_tail < 0.01,
          "open syllable 가 must keep coda_locus_transition_ms 0 and no nasal tail")

    # neutral (locus 0): no coda glide -> tail looks like the vowel middle
    pcm0, lab0 = pws.synthesize(syll_spec("간"), "coda0")
    check(lab0["coda_locus_transition_ms"] == 0.0, "neutral 간 has no coda glide")
    v0, v1 = lab0["vowel_onset_ms"], lab0["vowel_end_ms"]
    mid0 = region(pcm0, v0 + (v1 - v0) * 0.4, v0 + (v1 - v0) * 0.6)
    tail0 = region(pcm0, v1 - 25.0, v1 - 1.0)
    check(frac(tail0, 220.0, 330.0) < 0.01,
          "neutral 간 tail must stay a steady 아 vowel")
    check(abs(frac(tail0, 1000.0, 1350.0) - frac(mid0, 1000.0, 1350.0)) < 0.05,
          "neutral 간 tail F2 band must match the vowel middle")
    metric("coda_tail_low_band_gan_gam_gang_gal_ga",
           [round(tails[s][1], 4) for s in ("간", "감", "강", "갈", "가")])


# --------------------------------------------------------------------------
# 5. coarticulation: crossfade boundary continuity + F0 declination
# --------------------------------------------------------------------------

def test_coarticulate_boundary_energy_continuity():
    kw = dict(seed=20261230, f0_hz=130.0, breathy_ratio=0.0, locus_transition=1.0,
              wall_loss=0.35, vowel_scale=1.32, preset="stt-natural")
    pcm0, lab0 = pws.synthesize_text("가나다", coarticulate=0.0, **kw)
    pcm8, lab8 = pws.synthesize_text("가나다", coarticulate=0.8, **kw)

    run0 = longest_low_run_ms(pcm0)
    run8 = longest_low_run_ms(pcm8)
    check(run0 >= 120.0,
          "coarticulate=0 must keep the legacy 100 ms silence gap (longest low run %.0f ms)" % run0)
    check(run8 < 0.5 * run0 and run8 <= 60.0,
          "coarticulate=0.8 must remove the silence gap (longest low run %.0f -> %.0f ms)"
          % (run0, run8))
    check(lab8["duration_ms"] < lab0["duration_ms"] - 150.0,
          "crossfade word must be shorter than the gapped word: %.1f vs %.1f ms"
          % (lab8["duration_ms"], lab0["duration_ms"]))
    check(lab8["coarticulate"] == 0.8 and abs(lab8["coarticulate_fade_ms"] - 9.6) < 1e-9,
          "coarticulate 0.8 -> 9.6 ms crossfade (got %s)" % lab8["coarticulate_fade_ms"])
    check(lab0["coarticulate_fade_ms"] == 0.0 and lab0["f0_declination"] == 0.0,
          "coarticulate=0 must have no fade and no declination")

    # soft natural F0 declination across the word (voiced), none for whisper
    f0s = [s["f0_hz"] for s in lab8["syllables"]]
    check(len(f0s) == 3 and all(f0s[i] > f0s[i + 1] for i in range(2)),
          "F0 must decline across the voiced word: %s" % f0s)
    check(abs(f0s[0] - 130.0) < 1e-9 and abs(f0s[-1] - 130.0 * (1.0 - 0.048)) < 0.05,
          "F0 declination 4.8%% at coarticulate 0.8 (got %s)" % f0s)
    check(lab0["syllables"][1]["f0_hz"] == 130.0,
          "coarticulate=0 keeps a flat F0 across syllables")
    pw, lw = pws.synthesize_text("가나다", coarticulate=0.8, f0_hz=None, breathy_ratio=1.0,
                                 locus_transition=1.0, wall_loss=0.35, vowel_scale=1.32)
    check(all(s["f0_hz"] is None for s in lw["syllables"]) and lw["f0_declination"] == 0.0,
          "whisper text must stay f0=null with no declination")

    # equal-power crossfade arithmetic
    a = [1000.0] * 100
    b = [2000.0] * 100
    out = pws._crossfade_join(a, b, 10)
    check(len(out) == 190, "crossfade length = len(a)+len(b)-fade (got %d)" % len(out))
    check(out[0] == 1000.0 and out[-1] == 2000.0,
          "crossfade must preserve the outer samples")
    mid = out[94]  # i=4 of the 10-sample overlap: w = pi/2 * (4+1)/10 = pi/4
    check(abs(mid - (1000.0 * math.cos(math.pi * 0.25) + 2000.0 * math.sin(math.pi * 0.25))) < 1e-6,
          "equal-power crossfade weights (cos/sin) must be used")
    check(pws._crossfade_join(a, b, 0) == a + b, "fade 0 must concatenate")

    # coarticulate=0 syllable layout = trimmed syllables + 100 ms gaps
    check(lab0["n_syllables"] == 3, "gapped word layout")
    n_gap = int(round(100.0 * SR / 1000.0))
    check(len(pcm0) - 2 * n_gap > 0, "gapped word length includes two 100 ms gaps")
    check(len(pcm0) == sum(len(pws._trim_tail(pws.synthesize(
        syll_spec(s, seed=20261230 + j * 7, locus_transition=1.0, wall_loss=0.35,
                  vowel_scale=1.32), "t")[0])) for j, s in enumerate("가나다")) + 2 * n_gap,
          "coarticulate=0 must be trimmed syllables + two 100 ms silence gaps")
    metric("coarticulate_longest_low_run_ms", [round(run0, 1), round(run8, 1)])
    metric("coarticulate_word_duration_ms", [round(lab0["duration_ms"], 1),
                                             round(lab8["duration_ms"], 1)])
    metric("coarticulate_f0_declination", f0s)


# --------------------------------------------------------------------------
# 6. text determinism + CLI (stt-natural --text, whisper, demo syllables)
# --------------------------------------------------------------------------

def test_text_determinism_and_cli():
    kw = dict(seed=99, f0_hz=130.0, breathy_ratio=0.2, locus_transition=1.0,
              coarticulate=0.8, wall_loss=0.35, vowel_scale=1.32, preset="stt-natural")
    a = pws.synthesize_text("가나다", sample_id="t", **kw)
    b = pws.synthesize_text("가나다", sample_id="t", **kw)
    check(a[0] == b[0] and a[1] == b[1], "synthesize_text must be seed-deterministic")
    check(a[1]["text"] == "가나다" and a[1]["n_syllables"] == 3
          and a[1]["kind"] == "text" and a[1]["preset"] == "stt-natural",
          "text label identity fields: %r" % {k: a[1].get(k) for k in ("text", "n_syllables", "preset")})
    check([s["syllable"] for s in a[1]["syllables"]] == ["가", "나", "다"],
          "text syllables label order")
    check(a[1]["wav_sha256"] == b[1]["wav_sha256"], "text wav sha deterministic")

    with tempfile.TemporaryDirectory() as tmp:
        out_a = Path(tmp) / "a"
        out_b = Path(tmp) / "b"
        for out in (out_a, out_b):
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = pws.main(["--preset", "stt-natural", "--text", "가나다 바나나",
                               "--seed", "20261230", "--out-dir", str(out), "--wav"])
            check(rc == 0, "stt-natural --text CLI must exit 0")
        txt_a = (out_a / "labels.jsonl").read_text(encoding="utf-8")
        txt_b = (out_b / "labels.jsonl").read_text(encoding="utf-8")
        check(txt_a == txt_b, "text CLI JSONL must be byte-identical across runs")
        labels = [json.loads(ln) for ln in txt_a.splitlines() if ln.strip()]
        check(len(labels) == 2, "two whitespace tokens -> two samples, got %d" % len(labels))
        check([l["text"] for l in labels] == ["가나다", "바나나"], "text tokens")
        for lab in labels:
            check(lab["preset"] == "stt-natural", "CLI preset echo")
            check(lab["locus_transition"] == 1.0 and lab["coarticulate"] == 0.8
                  and lab["wall_loss"] == 0.35 and lab["vowel_scale"] == 1.32,
                  "stt-natural preset values must reach the label")
            wav = out_a / (lab["sample_id"] + ".wav")
            check(wav.exists(), "wav written for %s" % lab["sample_id"])
            check(wav.read_bytes() == (out_b / (lab["sample_id"] + ".wav")).read_bytes(),
                  "text wav bytes deterministic")
            check(lab["f0_hz"] == 130.0 and lab["breath_ratio"] == 0.2,
                  "text CLI default voice is voiced 130 Hz / br 0.2")

        # whisper text (--f0-hz 0) stays pure voiceless
        out_w = Path(tmp) / "w"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = pws.main(["--preset", "stt-natural", "--text", "가나다", "--f0-hz", "0",
                           "--seed", "5", "--out-dir", str(out_w)])
        check(rc == 0, "whisper --text CLI must exit 0")
        lw = json.loads((out_w / "labels.jsonl").read_text(encoding="utf-8").splitlines()[0])
        check(lw["f0_hz"] is None and lw["breath_ratio"] == 1.0,
              "--f0-hz 0 must produce pure whisper")
        check(all(s["f0_hz"] is None for s in lw["syllables"]),
              "whisper syllables have f0=null")

        # stt-natural without --text -> 16 demo syllables
        out_d = Path(tmp) / "d"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = pws.main(["--preset", "stt-natural", "--seed", "11", "--out-dir", str(out_d)])
        check(rc == 0, "stt-natural without --text must exit 0")
        rows = [json.loads(ln) for ln in
                (out_d / "labels.jsonl").read_text(encoding="utf-8").splitlines() if ln.strip()]
        check(len(rows) == len(pws.DEMO_SYLLABLES) == 16,
              "stt-natural demo must emit 16 syllables, got %d" % len(rows))
        check(all(r["n_syllables"] == 1 for r in rows), "demo samples are single syllables")

        # invalid text / voice combination is a clean exit 2
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(io.StringIO()):
            rc_bad = pws.main(["--preset", "stt-natural", "--text", "abc", "--out-dir", str(Path(tmp) / "x")])
        check(rc_bad == 2, "non-Hangul --text must exit 2 (got %s)" % rc_bad)
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            rc_bad2 = pws.main(["--preset", "stt-natural", "--text", "가", "--f0-hz", "0",
                                "--breathy-ratio", "0.5", "--out-dir", str(Path(tmp) / "y")])
        check(rc_bad2 == 2, "whisper with breathy_ratio != 1.0 must exit 2")
    metric("text_cli_samples", 2)


# --------------------------------------------------------------------------
# 7. stt-natural preset constants + vowel stretch (+25..40%)
# --------------------------------------------------------------------------

def test_stt_natural_preset_values():
    d = pws.STT_NATURAL_DEFAULTS
    check(d["locus_transition"] == 1.0 and d["coarticulate"] == 0.8
          and d["wall_loss"] == 0.35, "stt-natural preset values: %s" % d)
    check(1.25 <= d["vowel_scale"] <= 1.40,
          "stt-natural vowel_scale must lie in +25..40%% (got %.2f)" % d["vowel_scale"])
    check(pws.STT_NATURAL_PRESET == "stt-natural", "preset name")

    base, lab0 = pws.synthesize(syll_spec("간", locus_transition=0.0), "vs0")
    stretched, lab1 = pws.synthesize(
        syll_spec("간", locus_transition=0.0, vowel_scale=d["vowel_scale"]), "vs1")
    ratio = lab1["vowel_ms"] / lab0["vowel_ms"]
    check(abs(ratio - d["vowel_scale"]) < 0.03,
          "vowel stretch must lengthen the vowel nucleus by ~%.2fx (got %.3f)"
          % (d["vowel_scale"], ratio))
    check(lab1["duration_ms"] > lab0["duration_ms"], "stretched vowel must lengthen the clip")
    check(lab1["vowel_scale"] == d["vowel_scale"], "vowel_scale label echo")
    # preset on a single syllable: locus transition + wall_loss reach the labels
    p2, l2 = pws.synthesize(syll_spec("바", locus_transition=1.0, wall_loss=0.35,
                                      vowel_scale=d["vowel_scale"]), "preset1")
    check(l2["locus_place"] == "bilabial" and l2["locus_transition_ms"] == 65.0
          and l2["wall_loss"] == 0.35 and l2["vowel_scale"] == d["vowel_scale"],
          "stt-natural single syllable labels")
    metric("stt_natural_vowel_stretch", round(ratio, 3))


# --------------------------------------------------------------------------
# 8. whisper stays voiceless, determinism, results schema, public safety
# --------------------------------------------------------------------------

def test_v5_whisper_results_and_public_safety():
    worst = 0.0
    for syl in ("가", "다", "바", "간"):
        pcm, lab = pws.synthesize(
            syll_spec(syl, f0=None, locus_transition=1.0, wall_loss=0.35, vowel_scale=1.32), "w")
        v0, v1 = lab["vowel_onset_ms"], lab["vowel_end_ms"]
        seg = region(pcm, v0 + 10.0, v1 - 10.0)
        _, _, score, _ = T.voicing_score(seg, max_len=1024)
        worst = max(worst, score)
    check(worst < 0.25, "v5 locus/whisper must stay voiceless (worst %.3f)" % worst)
    metric("v5_whisper_worst_voicing", round(worst, 4))

    # results/v5_stt_ab.json schema (BEFORE -> AFTER summary, no WAV)
    res = HERE / "results" / "v5_stt_ab.json"
    check(res.exists(), "results/v5_stt_ab.json must exist")
    data = json.loads(res.read_text(encoding="utf-8"))
    check("engines" in data and len(data["engines"]) >= 2,
          "results must hold at least 2 STT engines")
    for name, eng in data["engines"].items():
        for v in ("v4", "v5"):
            ov = eng["overall"][v]
            check(ov["n"] == 111, "%s/%s overall must score 111 clips (got %s)" % (name, v, ov["n"]))
            check("exact_pct" in ov and "jamo_cer" in ov, "%s/%s metrics" % (name, v))
        for cc in ("voiced", "breathy", "pure_whisper"):
            for kk in ("syllable", "word"):
                key = "%s/%s" % (cc, kk)
                check(key in eng["by_kind_condition"]
                      and eng["by_kind_condition"][key]["v4"]["n"] == (25 if kk == "syllable" else 12)
                      and eng["by_kind_condition"][key]["v5"]["n"] == (25 if kk == "syllable" else 12),
                      "%s %s cell must hold 25/12 clips on both sides" % (name, key))
        check(len(eng["rows"]) == 222, "%s rows must be 222 (111 v4 + 111 v5)" % name)
    check(data.get("v5_settings", {}).get("preset") == "stt-natural"
          or "locus_transition" in json.dumps(data), "v5 settings recorded")
    metric("v5_results_engines", sorted(data["engines"].keys()))

    # determinism of a full v5 text + single syllable
    a = pws.synthesize_text("학교", seed=77, f0_hz=130.0, breathy_ratio=0.0,
                            locus_transition=1.0, coarticulate=0.8, wall_loss=0.35,
                            vowel_scale=1.32, preset="stt-natural")
    b = pws.synthesize_text("학교", seed=77, f0_hz=130.0, breathy_ratio=0.0,
                            locus_transition=1.0, coarticulate=0.8, wall_loss=0.35,
                            vowel_scale=1.32, preset="stt-natural")
    check(a[0] == b[0] and a[1] == b[1], "v5 text determinism")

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
    check(nfiles >= 10, "expected at least 10 scanned files, got %d" % nfiles)
    check(hits == 0, "public-safety marker hits in experiment folder: %d" % hits)
    wavs = [p.name for p in HERE.rglob("*") if p.suffix.lower() == ".wav"]
    check(len(wavs) == 0, "no WAV may be committed here: %s" % wavs)
    metric("v5_local_public_safety_hits", hits)
    metric("v5_wav_files_in_folder", len(wavs))


TESTS = [
    test_neutral_v5_defaults_byte_identical,
    test_locus_tables_place_directions,
    test_locus_measured_f2_transition_direction,
    test_coda_locus_glide_nasal_and_liquid,
    test_coarticulate_boundary_energy_continuity,
    test_text_determinism_and_cli,
    test_stt_natural_preset_values,
    test_v5_whisper_results_and_public_safety,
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
