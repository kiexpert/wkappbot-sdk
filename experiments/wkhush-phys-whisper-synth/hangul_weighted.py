#!/usr/bin/env python3
"""hangul_weighted.py -- 11,172 modern Hangul weighted / speaker-print
/ confusion-pair extension of phys_whisper_synth.py (v2).

Pure Python standard library only.  No NumPy/SciPy, no audio/ML package, no
network, no external model, no WAV binary committed.

What this adds on top of PR #1620:
  * Full modern Hangul syllable space: 19 initial x 21 medial x 28 final
    = 11,172 syllables (U+AC00..U+D7A3), decomposed and mapped to the
    source-filter synthesiser with a min_samples >= 1 floor so no syllable
    is ever missing.
  * Popularity-weighted sampling with gentle weights (zipf | log | sqrt |
    uniform; default sqrt).  Default prior is the existing in-repo table
    experiments/pronunciation-tts/priority.csv (transformed FLEURS Korean
    spelling frequency, CC BY 4.0; 1022 ranked syllables, 10,150 unranked
    with no asserted frequency -> one equal lowest tier, still floor 1).
    If that file is absent, a built-in analytic jamo prior approximation is
    used (explicitly NOT a corpus frequency table).  A caller JSON or CSV
    table can replace either via --freq-table.
  * Confusion-pair hard negatives: lax/tense/aspirated onsets, confused
    vowels (ㅏ/ㅓ, ㅗ/ㅜ, ㅐ/ㅔ, ㅓ/ㅡ), 7-way final neutralisation
    (ㄱ/ㄷ/ㅂ/ㄴ/ㄹ/ㅁ/ㅇ) with matched-pair labels:
    target_syllable, confusion_group, error_pair_of, error_pair_syllable.
  * Deterministic speaker-print perturbation per sample: VTLN 0.85..1.15,
    F0 (0 = pure voiceless whisper), breathy_ratio, tempo, spectral tilt,
    SNR; recorded in JSONL under speaker_profile_id + perturbation.
  * Targeted speaker-print x confusion-group CLI arguments so a single
    combination can be generated in isolation (see README).

v3 additions (this revision, contract tests in test_v3_gaps.py):
  * Distinct ㅐ / ㅔ micro formants (ㅐ F1 560 / F2 1820 Hz, ㅔ F1 470 /
    F2 1960 Hz) by default; --ae-e-merged restores the v2 shared 에 path.
  * Coda acoustics: open vs plosive (closure + burst + voiceless release
    tail) vs nasal (low-frequency resonance tail, F1+F2 per ㄴ/ㅁ/ㅇ) vs
    liquid (formant transition tail).  --legacy-coda restores v2 codas.
  * --weight-mode factorized: fills the 10,150 priority.csv-unranked
    syllables with jamo-marginal independence priors estimated from the
    1,022 ranked rows (Laplace-smoothed; sqrt-compressed like sqrt mode).
  * --tempo is a duration multiplier (0.7 fast .. 2.5 slow), documented in
    --help / README / SPEC; the CLI contract is unchanged.

No-argument run prints usage and exits 0 (Windows CI script self-test guard).
"""

import argparse
import csv
import json
import math
import os
import random
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import phys_whisper_synth as pws  # noqa: E402

# In-repo syllable frequency prior (reused, not copied): transformed spelling
# frequency from Google FLEURS Korean train.tsv (CC BY 4.0), 1022 ranked
# syllables out of 11,172; the other 10,150 are unranked (no frequency is
# asserted for them).  See experiments/pronunciation-tts/README.md.
REPO_PRIORITY_CSV = HERE.parent / "pronunciation-tts" / "priority.csv"

# --------------------------------------------------------------------------
# Modern Hangul jamo tables (Unicode order)
# --------------------------------------------------------------------------

INITIALS = ("ㄱ", "ㄲ", "ㄴ", "ㄷ", "ㄸ", "ㄹ", "ㅁ", "ㅂ", "ㅃ", "ㅅ",
            "ㅆ", "ㅇ", "ㅈ", "ㅉ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")
MEDIALS = ("ㅏ", "ㅐ", "ㅑ", "ㅒ", "ㅓ", "ㅔ", "ㅕ", "ㅖ", "ㅗ", "ㅘ", "ㅙ",
           "ㅚ", "ㅛ", "ㅜ", "ㅝ", "ㅞ", "ㅟ", "ㅠ", "ㅡ", "ㅢ", "ㅣ")
FINALS = ("", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ",
          "ㄼ", "ㄽ", "ㄾ", "ㄿ", "ㅀ", "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ",
          "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")

N_SYLLABLES = 11172
assert len(INITIALS) == 19 and len(MEDIALS) == 21 and len(FINALS) == 28
assert len(INITIALS) * len(MEDIALS) * len(FINALS) == N_SYLLABLES

# Medial jamo -> (base vowel key used by the 7-vowel formant table, glide
# target or None).  Compound vowels/diphthongs are approximated as a formant
# glide; ㅐ/ㅔ share the 에 formant set (approximation, documented).
MEDIAL_SPECS = {
    "ㅏ": ("아", None), "ㅐ": ("ㅐ", None), "ㅑ": ("이", "아"), "ㅒ": ("이", "ㅐ"),
    "ㅓ": ("어", None), "ㅔ": ("ㅔ", None), "ㅕ": ("이", "어"), "ㅖ": ("이", "ㅔ"),
    "ㅗ": ("오", None), "ㅘ": ("우", "아"), "ㅙ": ("우", "ㅐ"), "ㅚ": ("우", "이"),
    "ㅛ": ("이", "오"), "ㅜ": ("우", None), "ㅝ": ("우", "어"), "ㅞ": ("우", "ㅔ"),
    "ㅟ": ("우", "이"), "ㅠ": ("이", "우"), "ㅡ": ("으", None), "ㅢ": ("으", "이"),
    "ㅣ": ("이", None),
}
# v2 compatibility: ㅐ and ㅔ shared the 에 formants (--ae-e-merged).
LEGACY_AE_E = {"ㅐ": "에", "ㅔ": "에"}


def medial_vowels(medial, ae_e_distinct=True):
    """Return (base_vowel, glide_vowel) for one medial jamo."""
    base_vowel, glide = MEDIAL_SPECS[medial]
    if ae_e_distinct:
        return base_vowel, glide
    return (LEGACY_AE_E.get(base_vowel, base_vowel),
            LEGACY_AE_E.get(glide, glide) if glide else glide)

# 27 final jamo -> 7-way neutralised surface representative.
FINAL_REP = {}
for _rep, _finals in (
        ("ㄱ", ("ㄱ", "ㄲ", "ㅋ", "ㄳ", "ㄺ")),
        ("ㄷ", ("ㄷ", "ㅅ", "ㅆ", "ㅈ", "ㅊ", "ㅌ", "ㅎ")),
        ("ㅂ", ("ㅂ", "ㅍ", "ㄼ", "ㄿ", "ㅄ")),
        ("ㄴ", ("ㄴ", "ㄵ", "ㄶ")),
        ("ㄹ", ("ㄹ", "ㄽ", "ㄾ", "ㅀ")),
        ("ㅁ", ("ㅁ", "ㄻ")),
        ("ㅇ", ("ㅇ",))):
    for _f in _finals:
        FINAL_REP[_f] = _rep
assert len(FINAL_REP) == 27

FINAL_REP_GROUP = {"ㄱ": "final_rep_G", "ㄷ": "final_rep_D", "ㅂ": "final_rep_B",
                   "ㄴ": "final_rep_N", "ㄹ": "final_rep_R", "ㅁ": "final_rep_M",
                   "ㅇ": "final_rep_NG"}

# Confusion families (hard-negative pairs).
ONSET_FAMILIES = {
    "onset_velar": ("ㄱ", "ㄲ", "ㅋ"),
    "onset_alveolar": ("ㄷ", "ㄸ", "ㅌ"),
    "onset_bilabial": ("ㅂ", "ㅃ", "ㅍ"),
    "onset_sibilant": ("ㅅ", "ㅆ"),
    "onset_affricate": ("ㅈ", "ㅉ", "ㅊ"),
}
VOWEL_CONFUSION = {
    "vowel_a_eo": ("ㅏ", "ㅓ"),
    "vowel_o_u": ("ㅗ", "ㅜ"),
    "vowel_ae_e": ("ㅐ", "ㅔ"),
    "vowel_eo_eu": ("ㅓ", "ㅡ"),
}
CONFUSION_GROUP_NAMES = tuple(sorted(
    list(ONSET_FAMILIES) + list(VOWEL_CONFUSION) + list(FINAL_REP_GROUP.values())))


def compose_idx(li, mi, fi):
    return chr(0xAC00 + (li * 21 + mi) * 28 + fi)


def decompose(syllable):
    """Return (initial, medial, final) jamo for one modern Hangul syllable."""
    if not isinstance(syllable, str) or len(syllable) != 1:
        raise ValueError("expected one syllable character: %r" % (syllable,))
    cp = ord(syllable)
    if not (0xAC00 <= cp <= 0xD7A3):
        raise ValueError("not a modern Hangul syllable: %r" % (syllable,))
    idx = cp - 0xAC00
    return INITIALS[idx // 588], MEDIALS[(idx % 588) // 28], FINALS[idx % 28]


def all_syllables():
    return [chr(cp) for cp in range(0xAC00, 0xD7A4)]


def syllables_in_confusion_group(group_name):
    """All syllables whose own jamo belongs to a named confusion group."""
    out = []
    if group_name in ONSET_FAMILIES:
        fam = ONSET_FAMILIES[group_name]
        lis = [INITIALS.index(x) for x in fam]
        for li in lis:
            for mi in range(21):
                base = 0xAC00 + (li * 21 + mi) * 28
                for fi in range(28):
                    out.append(chr(base + fi))
    elif group_name in VOWEL_CONFUSION:
        mis = [MEDIALS.index(x) for x in VOWEL_CONFUSION[group_name]]
        for li in range(19):
            for mi in mis:
                base = 0xAC00 + (li * 21 + mi) * 28
                for fi in range(28):
                    out.append(chr(base + fi))
    elif group_name in FINAL_REP_GROUP.values():
        fis = [i for i, f in enumerate(FINALS)
               if f and FINAL_REP_GROUP[FINAL_REP[f]] == group_name]
        for li in range(19):
            for mi in range(21):
                base = 0xAC00 + (li * 21 + mi) * 28
                for fi in fis:
                    out.append(chr(base + fi))
    else:
        raise ValueError("unknown confusion group: %r" % (group_name,))
    return out


def confusion_neighbors(syllable):
    """Minimal-pair confusion neighbours of a syllable (deterministic order)."""
    L, V, T = decompose(syllable)
    li, mi, fi = INITIALS.index(L), MEDIALS.index(V), FINALS.index(T)
    out = []
    for gname, fam in ONSET_FAMILIES.items():
        if L in fam:
            for alt in fam:
                if alt != L:
                    out.append({"group": gname, "kind": "onset",
                                "partner": compose_idx(INITIALS.index(alt), mi, fi)})
    for gname, pair in VOWEL_CONFUSION.items():
        if V in pair:
            alt = pair[1] if V == pair[0] else pair[0]
            out.append({"group": gname, "kind": "vowel",
                        "partner": compose_idx(li, MEDIALS.index(alt), fi)})
    if T:
        rep = FINAL_REP[T]
        gname = FINAL_REP_GROUP[rep]
        for alt in FINALS:
            if alt and alt != T and FINAL_REP[alt] == rep:
                out.append({"group": gname, "kind": "final",
                            "partner": compose_idx(li, mi, FINALS.index(alt))})
    return out


# --------------------------------------------------------------------------
# Popularity weights (repo priority.csv default, honest approximation fallback)
# --------------------------------------------------------------------------
# Default prior: experiments/pronunciation-tts/priority.csv (cp,frequency_rank,
# token_count; 1022 ranked from FLEURS Korean CC BY 4.0, 10,150 unranked).
# Fallback (if that file is absent): a built-in analytic structural prior, the
# product of rough jamo-level numbers.  That fallback is NOT a corpus syllable
# frequency list.  Any --freq-table JSON/CSV replaces either source.
# Weights are arbitrary positive numbers (relative only).

INITIAL_PRIOR = {
    "ㅇ": 18.0, "ㄱ": 11.0, "ㄴ": 8.0, "ㄷ": 7.0, "ㅁ": 7.0, "ㅅ": 7.0,
    "ㅈ": 6.0, "ㄹ": 5.0, "ㅎ": 5.0, "ㅂ": 4.0, "ㅌ": 3.0, "ㅋ": 2.0,
    "ㅊ": 2.0, "ㅍ": 2.0, "ㅆ": 2.0, "ㄲ": 1.0, "ㄸ": 1.0, "ㅃ": 0.5, "ㅉ": 0.5,
}
MEDIAL_PRIOR = {
    "ㅏ": 18.0, "ㅓ": 15.0, "ㅣ": 12.0, "ㅗ": 10.0, "ㅜ": 10.0, "ㅡ": 8.0,
    "ㅔ": 6.0, "ㅕ": 6.0, "ㅐ": 4.0, "ㅛ": 2.0, "ㅠ": 2.0, "ㅑ": 2.0,
    "ㅖ": 1.0, "ㅘ": 1.5, "ㅝ": 1.0, "ㅢ": 1.0, "ㅚ": 0.5, "ㅟ": 0.4,
    "ㅙ": 0.3, "ㅞ": 0.2, "ㅒ": 0.3,
}
FINAL_PRIOR = {
    "": 45.0, "ㄱ": 5.0, "ㄴ": 10.0, "ㄷ": 9.0, "ㄹ": 6.0, "ㅁ": 4.0, "ㅂ": 3.0,
    "ㅅ": 4.0, "ㅇ": 9.0, "ㅈ": 2.0, "ㅊ": 1.0, "ㅋ": 0.5, "ㅌ": 1.0, "ㅍ": 1.0,
    "ㅎ": 2.0, "ㄲ": 0.5, "ㅆ": 1.5, "ㄳ": 0.1, "ㄵ": 0.2, "ㄶ": 0.3, "ㄺ": 0.3,
    "ㄻ": 0.3, "ㄼ": 0.3, "ㄽ": 0.1, "ㄾ": 0.1, "ㄿ": 0.1, "ㅀ": 0.2, "ㅄ": 0.1,
}
WEIGHT_MODES = ("zipf", "log", "sqrt", "uniform", "factorized")
JAMO_SMOOTH = 1.0  # Laplace pseudo-token mass per jamo for factorized priors


def _scores_from_pairs(pairs):
    scores = [0.0] * N_SYLLABLES
    seen = set()
    for k, w in pairs:
        if not isinstance(k, str) or len(k) != 1 or not (0xAC00 <= ord(k) <= 0xD7A3):
            raise ValueError("freq key is not one modern Hangul syllable: %r" % (k,))
        w = float(w)
        if w < 0.0 or not math.isfinite(w):
            raise ValueError("freq weight must be finite and >= 0: %r" % (k,))
        cp = ord(k)
        if cp in seen:
            raise ValueError("duplicate syllable in freq table: %r" % (k,))
        seen.add(cp)
        scores[cp - 0xAC00] = w
    if sum(scores) <= 0.0:
        raise ValueError("freq table has no positive weight")
    return scores


def load_priority_csv(path=None):
    """Load the in-repo priority.csv (cp,frequency_rank,token_count)."""
    p = Path(path) if path is not None else REPO_PRIORITY_CSV
    with open(p, newline="", encoding="utf-8") as fh:
        rows = list(csv.DictReader(fh))
    if not rows:
        raise ValueError("priority csv is empty: %s" % p)
    need = {"cp", "frequency_rank", "token_count"}
    if not need.issubset(set(k.strip() for k in rows[0].keys())):
        raise ValueError("priority csv must have cp,frequency_rank,token_count columns")
    pairs = []
    ranks = []
    seen = set()
    for r in rows:
        cp = int(str(r["cp"]).strip())
        rank = int(str(r["frequency_rank"]).strip())
        tok = float(str(r["token_count"]).strip())
        if not (0xAC00 <= cp <= 0xD7A3):
            raise ValueError("priority cp out of Hangul range: %r" % cp)
        if cp in seen:
            raise ValueError("duplicate cp in priority csv: %r" % cp)
        seen.add(cp)
        ranks.append(rank)
        pairs.append((chr(cp), tok))
    if sorted(ranks) != list(range(1, len(rows) + 1)):
        raise ValueError("priority frequency_rank must be 1..N unique")
    return _scores_from_pairs(pairs)


def builtin_popularity_scores():
    scores = []
    for cp in range(0xAC00, 0xD7A4):
        idx = cp - 0xAC00
        L = INITIALS[idx // 588]
        V = MEDIALS[(idx % 588) // 28]
        T = FINALS[idx % 28]
        scores.append(INITIAL_PRIOR[L] * MEDIAL_PRIOR[V] * FINAL_PRIOR[T])
    return scores


def default_popularity_scores():
    """Repo priority.csv when present; built-in analytic fallback otherwise."""
    if REPO_PRIORITY_CSV.is_file():
        return load_priority_csv(REPO_PRIORITY_CSV)
    return builtin_popularity_scores()


def default_prior_name():
    return "priority_csv" if REPO_PRIORITY_CSV.is_file() else "builtin_approx"


def load_freq_table(path):
    """Load an external syllable frequency table (JSON or CSV).

    JSON: {"가": 123.4, ...} or {"syllables": {"가": 123.4, ...}}.
    CSV : priority-style (cp,frequency_rank,token_count) or two columns
          syllable,weight (optional header).  Missing syllables get 0.0 and
          still receive the min_samples floor.
    """
    p = Path(path)
    if p.suffix.lower() == ".csv":
        with open(p, newline="", encoding="utf-8") as fh:
            rows = [r for r in csv.reader(fh) if any(c.strip() for c in r)]
        if not rows:
            raise ValueError("freq csv is empty: %s" % p)
        header = [c.strip().lower() for c in rows[0]]
        if "cp" in header and "token_count" in header:
            return load_priority_csv(p)
        start = 0
        if not (len(rows[0][0].strip()) == 1 and 0xAC00 <= ord(rows[0][0].strip()) <= 0xD7A3):
            start = 1  # generic header row
        pairs = []
        for r in rows[start:]:
            if len(r) < 2:
                raise ValueError("freq csv row needs syllable,weight")
            pairs.append((r[0].strip(), r[1].strip()))
        return _scores_from_pairs(pairs)

    data = json.loads(p.read_text(encoding="utf-8"))
    if isinstance(data, dict) and isinstance(data.get("syllables"), dict):
        data = data["syllables"]
    if not isinstance(data, dict):
        raise ValueError("freq table must be a JSON object")
    return _scores_from_pairs(list(data.items()))


def popularity_ranks(scores):
    """1-based descending rank per syllable index; equal scores share a rank.

    The 10,150 unranked syllables of priority.csv all have score 0, so they
    share one lowest tier (rank 1023) instead of being ordered by codepoint.
    """
    n = len(scores)
    order = sorted(range(n), key=lambda i: (-scores[i], i))
    ranks = [0] * n
    prev = None
    cur_rank = 0
    for pos, i in enumerate(order, start=1):
        s = scores[i]
        if prev is None or s != prev:
            cur_rank = pos
            prev = s
        ranks[i] = cur_rank
    return ranks


def estimate_jamo_priors(scores):
    """Estimate initial/medial/final jamo marginals from the ranked rows.

    Only syllables with a positive frequency score contribute (priority.csv
    has 1,022 of them).  Laplace smoothing (JAMO_SMOOTH pseudo-tokens per
    jamo) keeps every one of the 19/21/28 jamo strictly positive, including
    finals/medials absent from the ranked table (e.g. final ㄿ, medial ㅒ).
    Returns (total_tokens, p_initial, p_medial, p_final).
    """
    total = 0.0
    init_c = dict((k, 0.0) for k in INITIALS)
    med_c = dict((k, 0.0) for k in MEDIALS)
    fin_c = dict((k, 0.0) for k in FINALS)
    for idx, s in enumerate(scores):
        if s <= 0.0:
            continue
        L, V, T = decompose(chr(0xAC00 + idx))
        init_c[L] += s
        med_c[V] += s
        fin_c[T] += s
        total += s
    if total <= 0.0:
        raise ValueError("cannot estimate jamo priors: no positive syllable scores")
    a = JAMO_SMOOTH
    p_init = dict((k, (init_c[k] + a) / (total + a * len(INITIALS))) for k in INITIALS)
    p_med = dict((k, (med_c[k] + a) / (total + a * len(MEDIALS))) for k in MEDIALS)
    p_fin = dict((k, (fin_c[k] + a) / (total + a * len(FINALS))) for k in FINALS)
    return total, p_init, p_med, p_fin


def factorized_scores(scores):
    """Ranked syllables keep their actual score; unranked syllables get the
    independence estimate total * P(initial) * P(medial) * P(final) from the
    ranked rows (a natural Korean pronunciation prior for the 10,150
    priority.csv-unranked syllables instead of one flat zero tier)."""
    total, p_init, p_med, p_fin = estimate_jamo_priors(scores)
    out = [0.0] * len(scores)
    for idx, s in enumerate(scores):
        if s > 0.0:
            out[idx] = s
            continue
        L, V, T = decompose(chr(0xAC00 + idx))
        out[idx] = total * p_init[L] * p_med[V] * p_fin[T]
    return out


def effective_scores(scores, weight_mode):
    """Scores used for ranking/reporting under a weight mode."""
    if scores is None:
        scores = default_popularity_scores()
    if weight_mode == "factorized":
        return factorized_scores(scores)
    return scores


def rank_weights(scores, mode):
    """Gentle monotone popularity weights from actual frequency scores.

    uniform    : 1 for every syllable (flat, no popularity effect)
    sqrt       : sqrt(score)         (default; compressed, gentle)
    log        : log(1 + score)      (gentlest non-uniform compression)
    zipf       : 1 / rank among positive scores (classic rank Zipf, steepest)
    factorized : sqrt of ranked actual score, or sqrt of the jamo-marginal
                 independence estimate total * P(L) * P(V) * P(T) for the
                 unranked syllables (fills the 10,150 flat-zero tier with a
                 natural Korean pronunciation prior; still floor >= 1).

    In zipf/sqrt/log, syllables with score 0 (e.g. the 10,150 unranked
    syllables of priority.csv) get weight 0: they still receive the
    min_samples >= 1 floor, but no extra popularity budget.
    """
    if mode not in WEIGHT_MODES:
        raise ValueError("unknown weight mode: %r" % (mode,))
    n = len(scores)
    if mode == "uniform":
        return [1.0] * n
    if mode == "sqrt":
        return [math.sqrt(s) if s > 0.0 else 0.0 for s in scores]
    if mode == "log":
        return [math.log1p(s) if s > 0.0 else 0.0 for s in scores]
    if mode == "factorized":
        eff = factorized_scores(scores)
        return [math.sqrt(s) if s > 0.0 else 0.0 for s in eff]
    # zipf: rank among positive-score syllables only
    pos = [i for i in range(n) if scores[i] > 0.0]
    pos.sort(key=lambda i: (-scores[i], i))
    w = [0.0] * n
    for r, i in enumerate(pos, start=1):
        w[i] = 1.0 / float(r)
    return w


def allocate_counts(total, weight_mode="sqrt", min_samples=1, scores=None):
    """Allocate `total` samples over 11,172 syllables.

    Every syllable receives at least max(min_samples, 0) samples (floor
    coverage), and the remaining budget is split proportionally to the rank
    weight using the largest-remainder method (deterministic tie-break by
    codepoint index).  The returned list has length 11,172 and sums to total.
    """
    if scores is None:
        scores = default_popularity_scores()
    if len(scores) != N_SYLLABLES:
        raise ValueError("scores must have 11172 entries")
    if not isinstance(total, int) or total < 0:
        raise ValueError("total must be a non-negative int")
    if not isinstance(min_samples, int) or min_samples < 0:
        raise ValueError("min_samples must be a non-negative int")
    base = N_SYLLABLES * min_samples
    if total < base:
        raise ValueError(
            "count %d is below the coverage floor %d (=11172 x %d); raise --count"
            % (total, base, min_samples))
    extra = total - base
    counts = [min_samples] * N_SYLLABLES
    if extra <= 0:
        return counts
    w = rank_weights(scores, weight_mode)
    wsum = sum(w)
    if wsum <= 0.0:
        # no positive score (should not happen for validated tables); flat split
        w = [1.0] * N_SYLLABLES
        wsum = float(N_SYLLABLES)
    quota = [extra * x / wsum for x in w]
    fl = [int(math.floor(q)) for q in quota]
    left = extra - sum(fl)
    order = sorted(range(N_SYLLABLES), key=lambda i: (-(quota[i] - fl[i]), i))
    for k in range(left):
        fl[order[k]] += 1
    return [min_samples + fl[i] for i in range(N_SYLLABLES)]


def allocation_report(counts, scores=None):
    n = len(counts)
    if scores is None:
        scores = default_popularity_scores()
    ranks = popularity_ranks(scores)
    total = sum(counts)
    by_rank = sorted(range(n), key=lambda i: ranks[i])

    def mean_of(sel):
        return sum(counts[i] for i in sel) / float(max(1, len(sel)))

    return {
        "total": total,
        "syllables_covered": sum(1 for c in counts if c > 0),
        "missing_syllables": sum(1 for c in counts if c == 0),
        "min_count": min(counts),
        "max_count": max(counts),
        "top1_share": round(counts[by_rank[0]] / float(total), 4),
        "top100_share": round(sum(counts[i] for i in by_rank[:100]) / float(total), 4),
        "mean_top300": round(mean_of(by_rank[:300]), 2),
        "mean_bottom3000": round(mean_of(by_rank[-3000:]), 2),
    }


# --------------------------------------------------------------------------
# Speaker-print profiles (deterministic per-sample perturbation)
# --------------------------------------------------------------------------

# Each value is a scalar (fixed) or (min, max) range sampled from the seed.
# f0_hz = 0 means pure voiceless whisper (f0_hz null, breathy_ratio 1.0).
SPEAKER_PROFILES = {
    "adult_male_low": {
        "vtln": (1.05, 1.15), "f0_hz": (85.0, 115.0), "breathy_ratio": (0.15, 0.40),
        "tempo": (0.90, 1.05), "spectral_tilt": (-0.5, -0.1), "snr_db": None},
    "adult_male_high": {
        "vtln": (0.98, 1.08), "f0_hz": (120.0, 165.0), "breathy_ratio": (0.20, 0.55),
        "tempo": (0.95, 1.10), "spectral_tilt": (-0.2, 0.2), "snr_db": None},
    "adult_female_low": {
        "vtln": (0.93, 1.02), "f0_hz": (165.0, 210.0), "breathy_ratio": (0.25, 0.65),
        "tempo": (1.00, 1.15), "spectral_tilt": (0.0, 0.4), "snr_db": None},
    "adult_female_high": {
        "vtln": (0.85, 0.94), "f0_hz": (210.0, 265.0), "breathy_ratio": (0.30, 0.75),
        "tempo": (1.05, 1.20), "spectral_tilt": (0.1, 0.5), "snr_db": None},
    "adult_male_cabin": {
        "vtln": (1.02, 1.14), "f0_hz": (90.0, 140.0), "breathy_ratio": (0.20, 0.50),
        "tempo": (0.95, 1.10), "spectral_tilt": (-0.3, 0.1), "snr_db": (8.0, 18.0)},
    "adult_female_cabin": {
        "vtln": (0.88, 1.00), "f0_hz": (160.0, 230.0), "breathy_ratio": (0.25, 0.65),
        "tempo": (1.00, 1.15), "spectral_tilt": (0.0, 0.4), "snr_db": (10.0, 20.0)},
    "whisper_voiceless": {
        "vtln": (0.85, 1.15), "f0_hz": 0.0, "breathy_ratio": 1.0,
        "tempo": (0.95, 1.15), "spectral_tilt": (-0.2, 0.3), "snr_db": None},
}
AUTO_PROFILE_IDS = tuple(sorted(SPEAKER_PROFILES))
DEFAULT_PERTURB = {"vtln": 1.0, "f0_hz": 120.0, "breathy_ratio": 0.30,
                   "tempo": 1.0, "spectral_tilt": 0.0, "snr_db": None}
PERTURB_KEYS = ("vtln", "f0_hz", "breathy_ratio", "tempo", "spectral_tilt", "snr_db")


def parse_scalar_or_range(text):
    """Parse a CLI value: '0.9' scalar, '0.85:1.15' uniform range, none/null."""
    if text is None:
        return None
    if isinstance(text, (int, float)):
        return float(text)
    if isinstance(text, (list, tuple)):
        if len(text) != 2:
            raise ValueError("range must have 2 values: %r" % (text,))
        lo, hi = float(text[0]), float(text[1])
        if hi < lo:
            raise ValueError("range max < min: %r" % (text,))
        return (lo, hi)
    s = str(text).strip()
    if s.lower() in ("", "none", "null"):
        return None
    if ":" in s:
        a, b = s.split(":", 1)
        lo, hi = float(a), float(b)
        if hi < lo:
            raise ValueError("range max < min: %r" % (text,))
        return (lo, hi)
    return float(s)


def load_speaker_profile(arg):
    """Resolve --speaker-profile: built-in id, JSON file path, or JSON string."""
    if arg is None:
        return None
    raw = None
    sid = None
    s = str(arg).strip()
    if s in SPEAKER_PROFILES:
        raw = dict(SPEAKER_PROFILES[s])
        sid = s
    elif os.path.isfile(s):
        raw = json.loads(Path(s).read_text(encoding="utf-8"))
        sid = raw.get("id") or Path(s).stem
    elif s.startswith("{"):
        raw = json.loads(s)
        sid = raw.get("id") or "inline_profile"
    else:
        raise ValueError("unknown speaker profile: %r" % (arg,))
    if not isinstance(raw, dict):
        raise ValueError("speaker profile must be a JSON object")
    prof = {"id": str(sid)}
    for k in PERTURB_KEYS:
        if k in raw:
            prof[k] = parse_scalar_or_range(raw[k])
    return prof


def _draw(spec, rng):
    if spec is None:
        return None
    if isinstance(spec, (list, tuple)):
        return rng.uniform(float(spec[0]), float(spec[1]))
    return float(spec)


def resolve_perturbation(profile_id, profile, seed, overrides=None):
    """Deterministically draw one speaker-print perturbation from a seed."""
    eff = dict(DEFAULT_PERTURB)
    for k, v in (profile or {}).items():
        if k != "id" and k in PERTURB_KEYS:
            eff[k] = v
    ov = overrides or {}
    for k, v in ov.items():
        if k in PERTURB_KEYS:
            eff[k] = v
    rng = random.Random(int(seed) ^ 0x7E27)
    vtln = round(_draw(eff["vtln"], rng), 4)
    f0raw = _draw(eff["f0_hz"], rng)
    br = round(_draw(eff["breathy_ratio"], rng), 3)
    tempo = round(_draw(eff["tempo"], rng), 4)
    tilt = round(_draw(eff["spectral_tilt"], rng), 3)
    snr = _draw(eff["snr_db"], rng)
    snr = round(snr, 2) if snr is not None else None

    if not (0.5 <= vtln <= 2.0):
        raise ValueError("vtln %.4f out of range (0.5..2.0)" % vtln)
    if not (0.25 <= tempo <= 4.0):
        raise ValueError("tempo %.4f out of range (0.25..4.0)" % tempo)
    if not (-3.0 <= tilt <= 3.0):
        raise ValueError("spectral_tilt %.3f out of range (-3..3)" % tilt)
    whisper = (f0raw is None or f0raw <= 0.0)
    if whisper:
        if "breathy_ratio" in ov and ov["breathy_ratio"] is not None:
            obr = _draw(ov["breathy_ratio"], random.Random(0))
            if abs(obr - 1.0) > 1e-9:
                raise ValueError(
                    "f0_hz=0 (pure whisper) requires breathy_ratio=1.0, got %s" % obr)
        br = 1.0
        f0 = None
    else:
        if br >= 1.0:
            raise ValueError(
                "voiced f0_hz=%.1f requires breathy_ratio<1.0 (set --f0-hz 0 for whisper)"
                % f0raw)
        f0 = round(f0raw, 1)
    return {
        "speaker_profile_id": profile_id,
        "vtln": vtln,
        "f0_hz": f0,
        "breathy_ratio": br,
        "tempo": tempo,
        "spectral_tilt": tilt,
        "snr_db": snr,
    }


def _profile_for_seed(seed, explicit_profile):
    if explicit_profile is not None:
        pid = explicit_profile.get("id") or "custom"
        prof = dict(explicit_profile)
        prof["id"] = pid
        return pid, prof
    ridx = random.Random(int(seed) ^ 0x5A17).randrange(len(AUTO_PROFILE_IDS))
    pid = AUTO_PROFILE_IDS[ridx]
    prof = dict(SPEAKER_PROFILES[pid])
    prof["id"] = pid
    return pid, prof


# --------------------------------------------------------------------------
# Hangul syllable spec builder + sample plan
# --------------------------------------------------------------------------

def build_syllable_spec(syllable, seed, profile_id, profile, overrides=None,
                        strength=None, ae_e_distinct=True, coda_detail=True):
    """Build one synth spec + extra labels + perturbation for a syllable."""
    pert = resolve_perturbation(profile_id, profile, seed, overrides=overrides)
    L, V, T = decompose(syllable)
    base_vowel, glide = medial_vowels(V, ae_e_distinct=ae_e_distinct)
    rng = random.Random(int(seed) ^ 0x3C0FFEE)
    if strength is None:
        strength = rng.choice(("normal", "normal", "weak", "ultra_weak"))
    vowel_ms = round(rng.uniform(170.0, 280.0), 1)
    spec = dict(
        preset="hangul_weighted", seed=int(seed), vowel=base_vowel, vowel2=glide,
        consonant=(None if L == "ㅇ" else L), coda=(T or None),
        strength=strength, f0_hz=pert["f0_hz"], breath_ratio=pert["breathy_ratio"],
        equal_rms=False, vowel_ms=vowel_ms, snr_db=pert["snr_db"],
        vtln=pert["vtln"], tempo=pert["tempo"], spectral_tilt=pert["spectral_tilt"],
        allow_glide=True, speaker_profile_id=profile_id, coda_detail=coda_detail)
    extra = {
        "target_syllable": syllable,
        "syllable_codepoint": ord(syllable),
        "jamo_initial": L, "jamo_medial": V, "jamo_final": T,
        "final_rep": FINAL_REP.get(T) if T else None,
        "ae_e_mode": "distinct" if ae_e_distinct else "merged",
        "confusion_group": None,
        "error_pair_of": None,
        "error_pair_syllable": None,
        "weight_mode": None,
        "popularity_rank": None,
        "popularity_score": None,
    }
    return spec, extra, pert


def parse_target_syllables(text):
    if text is None:
        return None
    if isinstance(text, (list, tuple)):
        parts = list(text)
    else:
        parts = [p.strip() for p in str(text).split(",")]
    out = []
    for p in parts:
        if not p:
            continue
        decompose(p)  # validation
        if p not in out:
            out.append(p)
    if not out:
        raise ValueError("--target-syllables is empty")
    return out


def plan_samples(count, base_seed=20261230, weight_mode="sqrt", min_samples=1,
                 scores=None, target_syllables=None, confusion_group=None,
                 start_index=0):
    """Return a deterministic list of sample plan dicts (no audio)."""
    if count < 0:
        raise ValueError("count must be >= 0")
    plan = []
    if target_syllables is None and confusion_group is None:
        if scores is None:
            scores = default_popularity_scores()
        counts = allocate_counts(count, weight_mode, min_samples, scores)
        rank_scores = effective_scores(scores, weight_mode)
        ranks = popularity_ranks(rank_scores)
        for idx in range(N_SYLLABLES):
            c = counts[idx]
            if c <= 0:
                continue
            s = chr(0xAC00 + idx)
            for _ in range(c):
                gi = start_index + len(plan)
                plan.append({
                    "sample_id": "hg-%06d" % gi,
                    "syllable": s,
                    "seed": pws.make_sample_seed(base_seed, gi),
                    "confusion_group": None, "error_pair_of": None,
                    "error_pair_syllable": None, "weight_mode": weight_mode,
                    "popularity_rank": ranks[idx],
                    "popularity_score": round(float(rank_scores[idx]), 4),
                })
        return plan

    if confusion_group is not None:
        if confusion_group not in CONFUSION_GROUP_NAMES:
            raise ValueError("unknown confusion group: %r" % (confusion_group,))
        group_pool = syllables_in_confusion_group(confusion_group)
        group_set = set(group_pool)
        if target_syllables is not None:
            pool = [s for s in target_syllables if s in group_set]
        else:
            pool = group_pool
        if not pool:
            raise ValueError("no target syllable belongs to confusion group %r"
                             % (confusion_group,))
        rng = random.Random(int(base_seed) ^ 0xC0FFEE)
        n_pairs = count // 2
        odd = count % 2
        gi = start_index
        pair_idx = 0
        for _ in range(n_pairs):
            s = pool[rng.randrange(len(pool))]
            nbs = [n for n in confusion_neighbors(s)
                   if n["group"] == confusion_group]
            nb = nbs[rng.randrange(len(nbs))]
            partner = nb["partner"]
            seed = pws.make_sample_seed(base_seed, start_index + pair_idx)
            id_a = "hg-%06d" % gi
            id_b = "hg-%06d" % (gi + 1)
            plan.append({
                "sample_id": id_a, "syllable": s, "seed": seed,
                "confusion_group": confusion_group,
                "error_pair_of": id_b, "error_pair_syllable": partner,
                "weight_mode": None, "popularity_rank": None,
                "popularity_score": None,
            })
            plan.append({
                "sample_id": id_b, "syllable": partner, "seed": seed,
                "confusion_group": confusion_group,
                "error_pair_of": id_a, "error_pair_syllable": s,
                "weight_mode": None, "popularity_rank": None,
                "popularity_score": None,
            })
            gi += 2
            pair_idx += 1
        if odd:
            s = pool[rng.randrange(len(pool))]
            seed = pws.make_sample_seed(base_seed, start_index + pair_idx)
            plan.append({
                "sample_id": "hg-%06d" % gi, "syllable": s, "seed": seed,
                "confusion_group": confusion_group,
                "error_pair_of": None, "error_pair_syllable": None,
                "weight_mode": None, "popularity_rank": None,
                "popularity_score": None,
            })
        return plan

    # target_syllables only: uniform cycle over the fixed target list
    targets = target_syllables
    for k in range(count):
        gi = start_index + k
        s = targets[k % len(targets)]
        plan.append({
            "sample_id": "hg-%06d" % gi, "syllable": s,
            "seed": pws.make_sample_seed(base_seed, gi),
            "confusion_group": None, "error_pair_of": None,
            "error_pair_syllable": None, "weight_mode": None,
            "popularity_rank": None, "popularity_score": None,
        })
    return plan


def generate_items(count, base_seed=20261230, weight_mode="sqrt", min_samples=1,
                   scores=None, target_syllables=None, confusion_group=None,
                   speaker_profile=None, overrides=None, strength=None,
                   start_index=0, ae_e_distinct=True, coda_detail=True):
    """Plan + synthesise samples.  Returns list of {"label", "pcm"} dicts."""
    plan = plan_samples(
        count, base_seed=base_seed, weight_mode=weight_mode,
        min_samples=min_samples, scores=scores,
        target_syllables=target_syllables, confusion_group=confusion_group,
        start_index=start_index)
    items = []
    for p in plan:
        pid, prof = _profile_for_seed(p["seed"], speaker_profile)
        spec, extra, _pert = build_syllable_spec(
            p["syllable"], p["seed"], pid, prof, overrides=overrides,
            strength=strength, ae_e_distinct=ae_e_distinct, coda_detail=coda_detail)
        extra["confusion_group"] = p["confusion_group"]
        extra["error_pair_of"] = p["error_pair_of"]
        extra["error_pair_syllable"] = p["error_pair_syllable"]
        extra["weight_mode"] = p["weight_mode"]
        extra["popularity_rank"] = p["popularity_rank"]
        extra["popularity_score"] = p["popularity_score"]
        pcm, label = pws.synthesize(spec, sample_id=p["sample_id"],
                                    extra_labels=extra)
        items.append({"label": label, "pcm": pcm})
    return items


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

TEMPO_NOTE = (
    "NOTE: --tempo is a duration multiplier, not a playback speed. Every segment "
    "length (closure/burst/aspiration/vowel/coda) is multiplied by it: "
    "0.7 = fast (30% shorter), 1.0 = original, 2.5 = slow (2.5x longer)."
)

USAGE = (
    "hangul_weighted: 11,172-syllable weighted / speaker-print / confusion-pair "
    "whisper synth (pure stdlib)\n"
    "usage: python hangul_weighted.py --count N "
    "[--weight-mode zipf|log|sqrt|uniform|factorized]\n"
    "         [--min-samples 1] [--freq-table FILE] [--seed S] [--out-dir DIR] [--wav]\n"
    "         [--target-syllables SYL1,SYL2] [--confusion-group onset_velar|vowel_a_eo|final_rep_D|...]\n"
    "         [--speaker-profile id|file.json] [--vtln 0.85:1.15] [--f0-hz 0|100|90:150]\n"
    "         [--breathy-ratio 0:0.7] [--tempo 0.9:1.1] [--spectral-tilt -1:1] [--snr-db 8:16]\n"
    "         [--ae-e-merged] [--legacy-coda]\n"
    "         [--plan-only] [--list-profiles] [--list-confusion-groups]\n"
    "tempo = duration multiplier (0.7 fast / 2.5 slow), NOT a speed multiplier\n"
    "see README.md / SPEC.md; tests: python test_hangul_weighted.py, "
    "python test_v3_gaps.py\n"
)


def build_parser():
    ap = argparse.ArgumentParser(
        description="11,172-syllable weighted Hangul whisper synthesiser (pure stdlib).",
        epilog=TEMPO_NOTE,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--count", type=int, default=N_SYLLABLES,
                    help="total samples (default 11172); weighted mode needs >= 11172*min-samples")
    ap.add_argument("--seed", type=int, default=20261230)
    ap.add_argument("--out-dir", default=None)
    ap.add_argument("--wav", action="store_true")
    ap.add_argument("--weight-mode", choices=list(WEIGHT_MODES), default="sqrt")
    ap.add_argument("--min-samples", type=int, default=1)
    ap.add_argument("--freq-table", default=None)
    ap.add_argument("--target-syllables", default=None,
                    help="comma-separated Hangul syllables, e.g.  A,B,C")
    ap.add_argument("--confusion-group", default=None)
    ap.add_argument("--speaker-profile", default=None,
                    help="built-in profile id, JSON file path, or inline JSON")
    ap.add_argument("--vtln", default=None, help="scalar or min:max, e.g. 1.1 or 0.85:1.15")
    ap.add_argument("--f0-hz", default=None, help="0=pure whisper, scalar, or min:max")
    ap.add_argument("--breathy-ratio", default=None)
    ap.add_argument("--tempo", default=None,
                    help="duration multiplier for every segment (closure/burst/aspiration/"
                         "vowel/coda): 0.7 = fast (shorter), 1.0 = original, 2.5 = slow "
                         "(longer); NOT a speed multiplier")
    ap.add_argument("--spectral-tilt", default=None)
    ap.add_argument("--snr-db", default=None)
    ap.add_argument("--ae-e-merged", action="store_true",
                    help="legacy v2: ㅐ and ㅔ share the 에 formants (default: distinct ㅐ/ㅔ)")
    ap.add_argument("--legacy-coda", action="store_true",
                    help="legacy v2 coda acoustics (default: v3 open/plosive/nasal/liquid)")
    ap.add_argument("--strength", choices=list(pws.STRENGTHS), default=None)
    ap.add_argument("--plan-only", action="store_true")
    ap.add_argument("--list-profiles", action="store_true")
    ap.add_argument("--list-confusion-groups", action="store_true")
    return ap


def main(argv=None):
    args = build_parser().parse_args(argv)
    if args.list_profiles:
        for pid in AUTO_PROFILE_IDS:
            print(pid)
        return 0
    if args.list_confusion_groups:
        for g in CONFUSION_GROUP_NAMES:
            print(g)
        return 0

    overrides = {}
    for key, val in (("vtln", args.vtln), ("f0_hz", args.f0_hz),
                     ("breathy_ratio", args.breathy_ratio), ("tempo", args.tempo),
                     ("spectral_tilt", args.spectral_tilt), ("snr_db", args.snr_db)):
        if val is not None:
            overrides[key] = parse_scalar_or_range(val)
    profile = load_speaker_profile(args.speaker_profile)
    scores = load_freq_table(args.freq_table) if args.freq_table else None
    targets = parse_target_syllables(args.target_syllables)

    targeted = (targets is not None or args.confusion_group is not None)
    plan_only = args.plan_only or (args.out_dir is None)

    if plan_only:
        if not targeted:
            counts = allocate_counts(args.count, args.weight_mode, args.min_samples,
                                     scores)
            rep = allocation_report(counts, effective_scores(scores, args.weight_mode))
            print("plan: prior=%s weight_mode=%s %s"
                  % (default_prior_name() if scores is None else "custom_freq_table",
                     args.weight_mode, json.dumps(rep, sort_keys=True)))
            return 0
        plan = plan_samples(args.count, base_seed=args.seed,
                            weight_mode=args.weight_mode,
                            min_samples=args.min_samples, scores=scores,
                            target_syllables=targets,
                            confusion_group=args.confusion_group)
        sylls = {}
        for p in plan:
            sylls[p["syllable"]] = sylls.get(p["syllable"], 0) + 1
        print("plan: targeted samples=%d distinct_syllables=%d confusion_group=%s"
              % (len(plan), len(sylls), args.confusion_group))
        return 0

    items = generate_items(
        args.count, base_seed=args.seed, weight_mode=args.weight_mode,
        min_samples=args.min_samples, scores=scores, target_syllables=targets,
        confusion_group=args.confusion_group, speaker_profile=profile,
        overrides=overrides, strength=args.strength,
        ae_e_distinct=not args.ae_e_merged, coda_detail=not args.legacy_coda)
    path = pws.write_dataset(items, args.out_dir, write_wav=args.wav)
    print("generated: %d samples" % len(items))
    print("labels: %s (%d lines)" % (path, len(items)))
    if args.wav:
        print("wav: %d files" % len(items))
    return 0


if __name__ == "__main__":
    if len(sys.argv) == 1:
        print(USAGE)
        sys.exit(0)
    sys.exit(main())
