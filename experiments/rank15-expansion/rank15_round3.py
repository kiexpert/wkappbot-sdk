#!/usr/bin/env python3
"""Rank15 round-3 evaluation (synthetic-only): fine DTW score ceiling.

Builds on round-2 (mode-separated rate-1 galleries, hamm32 top-96 cap-192
shortlist, 24-point +-4-band symmetric2 weighted Hamming DTW) and asks whether
the *fine* stage can be improved. Every variant runs over the identical
24,628 H1 queries (same shortlist, seed 20261228) so the numbers are
apples-to-apples with round 2.

Variant families (see VARIANTS):
  A  alignment constraints : Sakoe-Chiba band widths, Itakura parallelogram,
                             symmetric1 / asymmetric step weights, additive
                             duration penalty (step-count normalisation),
                             Sakoe-Chiba P=1 style slope constraint, WDTW
                             modified-logistic phase weights (Jeong et al. 2011),
                             Soft-DTW (Cuturi & Blondel 2017)
  B  frame cost / features : band-field mismatch, rank-weighted mismatch,
                             band-index distance, set overlap, set+rank cost,
                             onset/coda/edge/middle time weighting,
                             band-rank feature DTW + CMVN (Viikki & Laurila 1998),
                             CMVN + delta features, DDTW derivatives
                             (Keogh & Pazzani 2001), sample resolution 16/32/48
  C  multi-template scores : G{1,2} and G{1,2,4} galleries, per-label min vs
                             mean vs top-2 mean vs softmin/LSE over observations
                             vs per-template softmax "label-level LSE voting"
  D  normal vs whisper     : error decomposition (onset/vowel/coda jamo classes,
                             top confusion pairs, rank distribution, time profile,
                             template crowding, score margins)
  E  best-combination check: best A/B fine variant on G{1} and on G{1,2}

Subcommands: part-a, part-b, part-c, part-d, part-e, merge (numpy required for
evaluation only; no arguments -> usage exit 0).

The pinned WK15CAN2 bank is read-only and SHA-checked. Nothing here is wired
into the app. All numbers are synthetic-TTS (eSpeak-NG WASM) retrieval
diagnostics, not human whisper recognition accuracy.
"""
import argparse
import json
import math
import pathlib
import pickle
import sys
import time
from collections import Counter, defaultdict

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
try:
    import numpy as np
    import rank15_core as core
    import rank15_round2 as r2
    _IMPORT_ERROR = None
except ImportError as _e:  # numpy absent on a bare runner: no-arg usage still works
    np = None
    core = None
    r2 = None
    _IMPORT_ERROR = _e

SEED = 20261228
RATES = ('1', '1.5', '2', '3', '4')
MODES = ('normal', 'whisper_variant')
SCOPE = ('SYNTHETIC_EXPERIMENTAL_ONLY: eSpeak-NG WASM 1.52-dev ko / ko+whisper, atempo 1..4x. '
         'Retrieval diagnostics, not human whisper recognition accuracy.')
LATENCY_NOTE = ('host numpy/python port, 4-worker process pool, 4-core container; '
                'per-query CPU ms inside worker, not Android device timing')
K = 96
CAP = 192
INF_I = 30000
INF_F = 1e18
WEIGHTS = {'sym2': (2, 1, 1), 'sym1': (1, 1, 1), 'asym_query': (1, 1, 0)}


# --------------------------------------------------------------------------
# lookup tables over the 15-bit rank15 code (five 3-bit band digits, MSB first)
# --------------------------------------------------------------------------
def _build_tables():
    pc16 = np.array([i.bit_count() for i in range(32768)], dtype=np.uint8)
    field = np.zeros(32768, dtype=np.uint8)
    rankw = np.zeros(32768, dtype=np.uint8)
    dw = (5, 4, 3, 2, 1)
    for x in range(32768):
        n = 0
        w = 0
        for r in range(5):
            if ((x >> (12 - 3 * r)) & 7) != 0:
                n += 1
                w += dw[r]
        field[x] = n
        rankw[x] = w
    dg = np.empty((32768, 5), dtype=np.uint8)
    rp = np.full((32768, 8), 5, dtype=np.int8)
    mask = np.zeros(32768, dtype=np.uint8)
    for c in range(32768):
        for r in range(5):
            b = (c >> (12 - 3 * r)) & 7
            dg[c, r] = b
            rp[c, b] = r
            mask[c] |= np.uint8(1 << b)
    pc8 = np.array([i.bit_count() for i in range(256)], dtype=np.uint8)
    return {'pc16': pc16, 'field': field, 'rankw': rankw, 'dg': dg, 'rp': rp,
            'mask': mask, 'pc8': pc8}


TB = None


def _tables():
    global TB
    if TB is None:
        TB = _build_tables()
    return TB


# --------------------------------------------------------------------------
# fine-DTW variant registry
# --------------------------------------------------------------------------
def _V(cost='pc', band=4, weights='sym2', points=24, dur_pen=0, slope_p1=False,
       wdtw_g=None, soft_gamma=None, time_w=None, feat=None):
    return {'cost': cost, 'band': band, 'weights': weights, 'points': points,
            'dur_pen': dur_pen, 'slope_p1': slope_p1, 'wdtw_g': wdtw_g,
            'soft_gamma': soft_gamma, 'time_w': time_w, 'feat': feat}


def build_variants():
    v = {}
    # ---- A: alignment constraints (popcount cost, same shortlist) ----
    v['base_dtw24_b4'] = dict(_V(), family='A', paper='rank15 baseline (round-2 fine stage)')
    for b in (1, 2, 3, 6, 8, 12):
        v[f'band{b}_b'] = dict(_V(band=b), family='A', paper='Sakoe & Chiba 1978')
    v['band23_full'] = dict(_V(band=23), family='A', paper='Sakoe & Chiba 1978 (unconstrained)')
    v['itakura_b4'] = dict(_V(band='itakura'), family='A', paper='Itakura 1975 parallelogram')
    v['sym1_b4'] = dict(_V(weights='sym1'), family='A', paper='Sakoe & Chiba 1978 symmetric form')
    v['asym_query_b4'] = dict(_V(weights='asym_query'), family='A',
                              paper='Sakoe & Chiba 1978 asymmetric form')
    for lam in (1, 2, 4, 8):
        v[f'durpen{lam}_b4'] = dict(_V(dur_pen=lam), family='A',
                                    paper='Sakoe & Chiba 1978 slope penalty / step-count normalisation')
    v['slope_p1_b4'] = dict(_V(slope_p1=True), family='A', paper='Sakoe & Chiba 1978 P=1 slope constraint')
    for g in (0.05, 0.25, 0.5, 1.0):
        v[f'wdtw_g{g}_b4'] = dict(_V(wdtw_g=g), family='A', paper='Jeong et al. 2011 WDTW (MLWF)')
    for g in (0.5, 1.0, 2.0, 4.0):
        v[f'softdtw_g{g}_b4'] = dict(_V(soft_gamma=g), family='A', paper='Cuturi & Blondel 2017 Soft-DTW')
    # ---- B: frame cost, features, time weighting, resolution ----
    for c in ('field', 'rankw', 'banddiff', 'set', 'setrank'):
        v[f'cost_{c}_b4'] = dict(_V(cost=c), family='B', paper='rank15 code representation study')
    for tw in ('onset', 'coda', 'edge', 'middle'):
        v[f'tw_{tw}_b4'] = dict(_V(time_w=tw), family='B',
                                paper='syllable structure onset/vowel/coda weighting (Korean CVC)')
    v['feat_rankprof_b4'] = dict(_V(cost='feat', feat='rankprof'), family='B',
                                 paper='band-rank profile L2 DTW')
    v['feat_rankprof_cmvn_b4'] = dict(_V(cost='feat', feat='rankprof_cmvn'), family='B',
                                      paper='Viikki & Laurila 1998 CMVN')
    v['feat_cmvn_delta_b4'] = dict(_V(cost='feat', feat='cmvn_delta'), family='B',
                                   paper='Furui 1986 dynamic features + CMVN')
    v['feat_ddtw_b4'] = dict(_V(cost='feat', feat='ddtw'), family='B',
                             paper='Keogh & Pazzani 2001 DDTW')
    v['res16_b3'] = dict(_V(points=16, band=3), family='B', paper='sample resolution')
    v['res32_b5'] = dict(_V(points=32, band=5), family='B', paper='sample resolution')
    v['res48_b8'] = dict(_V(points=48, band=8), family='B', paper='sample resolution')
    # ---- C: combinations of the levers that won individually (selected on G1) ----
    v['cost_setrank1_b4'] = dict(_V(cost='setrank1'), family='B', paper='setrank alpha sweep')
    v['cost_setrank3_b4'] = dict(_V(cost='setrank3'), family='B', paper='setrank alpha sweep')
    v['combo_setrank_slope_b4'] = dict(_V(cost='setrank', slope_p1=True), family='C',
                                       paper='setrank + Sakoe-Chiba P=1 constraint')
    v['combo_setrank_slope_b3'] = dict(_V(cost='setrank', band=3, slope_p1=True), family='C',
                                       paper='setrank + slope P=1 + band 3')
    v['combo_setrank_durpen2_b3'] = dict(_V(cost='setrank', band=3, dur_pen=2), family='C',
                                         paper='setrank + additive duration penalty 2 + band 3')
    v['combo_setrank_tw_onset_b4'] = dict(_V(cost='setrank', time_w='onset'), family='C',
                                          paper='setrank + onset weighting')
    v['combo_setrank_slope_tw_onset_b4'] = dict(_V(cost='setrank', slope_p1=True, time_w='onset'), family='C',
                                                paper='setrank + slope P=1 + onset weighting')
    v['combo_featcmvn_slope_b4'] = dict(_V(cost='feat', feat='rankprof_cmvn', slope_p1=True), family='C',
                                        paper='CMVN rank profile + slope P=1')
    v['combo_featcmvn_durpen2_b3'] = dict(_V(cost='feat', feat='rankprof_cmvn', band=3, dur_pen=2), family='C',
                                          paper='CMVN rank profile + duration penalty 2 + band 3')
    v['combo_featcmvn_tw_onset_b4'] = dict(_V(cost='feat', feat='rankprof_cmvn', time_w='onset'), family='C',
                                           paper='CMVN rank profile + onset weighting')
    v['combo_featcmvn_slope_tw_onset_b4'] = dict(_V(cost='feat', feat='rankprof_cmvn', slope_p1=True, time_w='onset'),
                                                 family='C', paper='CMVN rank profile + slope P=1 + onset weighting')
    v['combo_res48_slope_b8'] = dict(_V(points=48, band=8, slope_p1=True), family='C',
                                     paper='48-point + slope P=1')
    v['combo_res48_tw_onset_b8'] = dict(_V(points=48, band=8, time_w='onset'), family='C',
                                        paper='48-point + onset weighting')
    v['combo_res48_field_b8'] = dict(_V(points=48, band=8, cost='field'), family='C',
                                     paper='48-point + band-field mismatch cost')
    v['combo_featcmvn_res48_b8'] = dict(_V(points=48, band=8, cost='feat', feat='rankprof_cmvn'), family='C',
                                        paper='48-point + CMVN rank profile')
    v['combo_featcmvn_res48_slope_b8'] = dict(_V(points=48, band=8, cost='feat', feat='rankprof_cmvn', slope_p1=True),
                                              family='C', paper='48-point + CMVN rank profile + slope P=1')
    v['combo_setrank_wdtw005_b4'] = dict(_V(cost='setrank', wdtw_g=0.05), family='C',
                                         paper='setrank + WDTW g=0.05')
    return v


VARIANTS = None


def variants():
    global VARIANTS
    if VARIANTS is None:
        VARIANTS = build_variants()
    return VARIANTS


FAMILY_A = ['base_dtw24_b4', 'band1_b', 'band2_b', 'band3_b', 'band6_b', 'band8_b', 'band12_b',
            'band23_full', 'itakura_b4', 'sym1_b4', 'asym_query_b4',
            'durpen1_b4', 'durpen2_b4', 'durpen4_b4', 'durpen8_b4', 'slope_p1_b4',
            'wdtw_g0.05_b4', 'wdtw_g0.25_b4', 'wdtw_g0.5_b4', 'wdtw_g1.0_b4',
            'softdtw_g0.5_b4', 'softdtw_g1.0_b4', 'softdtw_g2.0_b4', 'softdtw_g4.0_b4']
FAMILY_C = ['combo_setrank_slope_b4', 'combo_setrank_slope_b3', 'combo_setrank_durpen2_b3',
            'combo_setrank_tw_onset_b4', 'combo_setrank_slope_tw_onset_b4', 'combo_featcmvn_slope_b4',
            'combo_featcmvn_durpen2_b3', 'combo_featcmvn_tw_onset_b4', 'combo_featcmvn_slope_tw_onset_b4',
            'combo_res48_slope_b8', 'combo_res48_tw_onset_b8', 'combo_res48_field_b8',
            'combo_featcmvn_res48_b8', 'combo_featcmvn_res48_slope_b8', 'combo_setrank_wdtw005_b4']
FAMILY_B = ['cost_field_b4', 'cost_rankw_b4', 'cost_banddiff_b4', 'cost_set_b4', 'cost_setrank_b4',
            'cost_setrank1_b4', 'cost_setrank3_b4',
            'tw_onset_b4', 'tw_coda_b4', 'tw_edge_b4', 'tw_middle_b4',
            'feat_rankprof_b4', 'feat_rankprof_cmvn_b4', 'feat_cmvn_delta_b4', 'feat_ddtw_b4',
            'res16_b3', 'res32_b5', 'res48_b8']


# --------------------------------------------------------------------------
# state: mode-separated rate-1 gallery + queries + fixed shortlist cache
# --------------------------------------------------------------------------
ST = {}


def _resample(codes, P):
    return np.array(core.sampled(codes, P), dtype=np.uint16)


def _shortlist_hamm32(q_codes, g_codes, obs_label=None, n_labels=None, k=K, cap=CAP, block=256):
    """Round-2 shortlist rule computed in query blocks (keeps peak memory small).

    per-observation score = 32-point sampled Hamming sum; per-label score = min over
    that label's observations (obs_label None -> one observation per label). The
    k smallest labels, ties included, are selected; more than cap -> overflow.
    Returns (sel_list, contains_truth_count, overflow_count).
    """
    tr = _tables()
    g32 = np.array([_resample(c, 32) for c in g_codes], dtype=np.uint16)
    sel_list = []
    rec = 0
    ov = 0
    nq = len(q_codes)
    for a in range(0, nq, block):
        qb = q_codes[a:a + block]
        q32 = np.array([_resample(c, 32) for c in qb], dtype=np.uint16)
        x = np.bitwise_xor(g32[None, :, :], q32[:, None, :])
        d = tr['pc16'][x].sum(axis=2, dtype=np.int32)
        del x
        for i in range(len(qb)):
            if obs_label is None:
                per = d[i]
            else:
                per = np.full(n_labels, INF_I, dtype=np.int32)
                np.minimum.at(per, obs_label, d[i])
            cut = np.partition(per, k - 1)[k - 1]
            s = np.flatnonzero(per <= cut).astype(np.int32)
            if len(s) > cap:
                ov += 1
            sel_list.append(s)
        del d, q32
    return sel_list, rec, ov


def init_state(sdk, limit=None, workers=4):
    """Load combined rows, build per-mode G1 galleries, queries and shortlists."""
    _need_numpy()
    sdk = pathlib.Path(sdk)
    combined = r2.load_combined(sdk)
    st = {'sdk': str(sdk), 'limit': limit, 'workers': workers, 'modes': {}}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = [r for r in rows if r['rate_index'] == 0]
        gal.sort(key=lambda r: r['codepoint'])
        qry = [r for r in rows if r['rate_index'] != 0]
        if limit:
            qry = qry[:limit]
        labels = [r['codepoint'] for r in gal]
        lidx = {cp: i for i, cp in enumerate(labels)}
        g_codes = [r['codes'] for r in gal]
        q_codes = [r['codes'] for r in qry]
        q_truth = np.array([lidx[r['codepoint']] for r in qry], dtype=np.int32)
        q_rate = np.array([r['rate_index'] for r in qry], dtype=np.int8)
        # fixed shortlist (round-2 rule): hamm32 top-96 ties-included, cap 192
        sel, _, ov = _shortlist_hamm32(q_codes, g_codes, obs_label=None, n_labels=len(labels))
        rec = 0
        for i in range(len(qry)):
            s = sel[i]
            pos = int(np.searchsorted(s, int(q_truth[i])))
            if pos < len(s) and int(s[pos]) == int(q_truth[i]):
                rec += 1
        st['modes'][mode] = {
            'labels': labels, 'lidx': lidx, 'g_codes': g_codes, 'q_codes': q_codes,
            'q_truth': q_truth, 'q_rate': q_rate, 'sel': sel,
            'n_labels': len(labels), 'n_obs': len(g_codes),
            'shortlist_queries': len(qry), 'shortlist_contains_truth': rec,
            'shortlist_overflow': ov,
        }
        print(f'mode {MODES[mode]}: gallery obs {len(g_codes)}, queries {len(qry)}, '
              f'shortlist recall {rec}/{len(qry)} ({100.0 * rec / len(qry):.3f}%), overflow {ov}',
              flush=True)
    st['combined'] = combined
    # deterministic stratified split for crowd/diagnostic analysis
    st['rng_sample_labels'] = np.random.default_rng(SEED).choice(
        st['modes'][0]['n_labels'], size=300, replace=False)
    return st


def _attach_state(st):
    global ST
    ST = st


def _need_numpy():
    if np is None or core is None or r2 is None:
        raise SystemExit(f'numpy/rank15 modules unavailable ({_IMPORT_ERROR}); install numpy first (pip install numpy)')


# --------------------------------------------------------------------------
# fine DTW core (vectorised over the M shortlisted candidates of one query)
# --------------------------------------------------------------------------
def _band_cells(band, P):
    cells = []
    for i in range(1, P + 1):
        if band == 'itakura':
            lo_f = 1 + 0.5 * (i - 1)
            hi_f = 1 + 2.0 * (i - 1)
            lo_b = P - 2.0 * (P - i)
            hi_b = P - 0.5 * (P - i)
            j0 = int(math.ceil(max(lo_f, lo_b, 1) - 1e-9))
            j1 = int(math.floor(min(hi_f, hi_b, P) + 1e-9))
        else:
            j0 = max(1, i - band)
            j1 = min(P, i + band)
        cells.append((i, list(range(j0, j1 + 1))))
    return cells


def _wdtw_weights(g, P):
    mc = P / 2.0
    wb = 1.0 / (1.0 + np.exp(-g * (np.arange(P) - mc)))
    idx = np.abs(np.arange(P)[:, None] - np.arange(P)[None, :])
    return wb[idx].astype(np.float32)  # (P,P)


def _time_profile(name, P):
    i = np.arange(P, dtype=np.float32)
    if name == 'onset':
        w = 1.0 + 1.5 * np.exp(-i / 4.0)
    elif name == 'coda':
        w = 1.0 + 1.5 * np.exp(-(P - 1 - i) / 4.0)
    elif name == 'edge':
        w = 1.0 + 1.5 * np.exp(-i / 4.0) + 1.5 * np.exp(-(P - 1 - i) / 4.0)
    elif name == 'middle':
        w = 1.0 + 1.5 * np.sin(np.pi * (i + 0.5) / P) ** 2
    else:
        raise ValueError(name)
    return w.astype(np.float32)


def _profile_code(name):
    if name is None:
        return None
    return name


def _profile_numpy():
    a = _time_profile('onset', 24)
    return [round(float(x), 3) for x in a]


def dtw_scores(C, spec, P):
    """C: (M,P,P) cost matrix C[m,i,j] = frame cost(query i, ref j) -> (M,) scores."""
    wd, wv, wh = WEIGHTS[spec['weights']]
    lam = spec.get('dur_pen', 0) or 0
    slope = spec.get('slope_p1', False)
    gamma = spec.get('soft_gamma', None)
    band = spec.get('band', 4)
    is_float = (C.dtype.kind == 'f') or (gamma is not None)
    if gamma is not None:
        C = C.astype(np.float64)
        inf = INF_F
    elif is_float:
        C = C.astype(np.float32)
        inf = np.float32(1e12)
    else:
        C = C.astype(np.int32)
        inf = INF_I
    M = C.shape[0]
    cells = _band_cells(band, P)
    dt = C.dtype
    prev = np.full((M, P + 1), inf, dtype=dt)
    prev[:, 0] = 0
    if slope:
        dg = prev.copy()
        vv = np.full((M, P + 1), inf, dtype=dt)
        hh = np.full((M, P + 1), inf, dtype=dt)
        for i, js in cells:
            ndg = np.full((M, P + 1), inf, dtype=dt)
            nvv = np.full((M, P + 1), inf, dtype=dt)
            nhh = np.full((M, P + 1), inf, dtype=dt)
            for j in js:
                d = C[:, i - 1, j - 1]
                b0 = np.minimum(np.minimum(dg[:, j - 1], vv[:, j - 1]), hh[:, j - 1])
                ndg[:, j] = wd * d + b0
                nvv[:, j] = wv * d + lam + np.minimum(dg[:, j], hh[:, j])
                nhh[:, j] = wh * d + lam + np.minimum(ndg[:, j - 1], nvv[:, j - 1])
            dg, vv, hh = ndg, nvv, nhh
        return np.minimum(np.minimum(dg[:, P], vv[:, P]), hh[:, P])
    for i, js in cells:
        cur = np.full((M, P + 1), inf, dtype=dt)
        for j in js:
            d = C[:, i - 1, j - 1]
            a = prev[:, j - 1] + wd * d
            b = prev[:, j] + wv * d + lam
            c = cur[:, j - 1] + wh * d + lam
            if gamma is not None:
                m = np.minimum(np.minimum(a, b), c)
                with np.errstate(over='ignore', invalid='ignore', divide='ignore'):
                    val = m - gamma * np.log(np.exp((m - a) / gamma) + np.exp((m - b) / gamma)
                                             + np.exp((m - c) / gamma))
                cur[:, j] = np.where(m >= inf / 2, inf, val)
            else:
                cur[:, j] = np.minimum(np.minimum(a, b), c)
        prev = cur
    return prev[:, P]


# --------------------------------------------------------------------------
# gallery / query feature caches (per worker; built lazily and cheaply)
# --------------------------------------------------------------------------
_GAL_CACHE = {}
_QRY_CACHE = {}


def _resampled_gallery(mode, P):
    key = ('codes', mode, P)
    if key not in _GAL_CACHE:
        st = ST['modes'][mode]
        _GAL_CACHE[key] = np.array([_resample(c, P) for c in st['g_codes']], dtype=np.uint16)
    return _GAL_CACHE[key]


def _feat_from_codes(codes_res, feat):
    """codes_res: (..., P) uint16 resampled codes -> features."""
    tr = _tables()
    rp = tr['rp'][codes_res]  # (...,P,8) int8 rank 0..4 or 5=absent
    v = np.where(rp < 5, (5.0 - rp.astype(np.float32)) / 5.0, 0.0).astype(np.float32)
    if feat == 'rankprof':
        return v
    if feat in ('rankprof_cmvn', 'cmvn_delta'):
        m = v.mean(axis=-2, keepdims=True)
        s = v.std(axis=-2, keepdims=True)
        vn = (v - m) / (s + 1e-3)
        if feat == 'rankprof_cmvn':
            return vn
        d = np.zeros_like(vn)
        d[..., 1:-1, :] = (vn[..., 2:, :] - vn[..., :-2, :]) / 2.0
        d[..., 0, :] = d[..., 1, :]
        d[..., -1, :] = d[..., -2, :]
        return np.concatenate([vn, d], axis=-1)
    if feat == 'ddtw':
        P = v.shape[-2]
        d = np.empty_like(v)
        d[..., 1:-1, :] = ((v[..., 1:-1, :] - v[..., :-2, :])
                           + (v[..., 2:, :] - v[..., :-2, :]) / 2.0) / 2.0
        d[..., 0, :] = d[..., 1, :]
        d[..., -1, :] = d[..., -2, :]
        return d
    raise ValueError(feat)


def _gallery_refs(mode, P, feat):
    key = (mode, P, feat)
    if key not in _GAL_CACHE:
        codes = _resampled_gallery(mode, P)
        if feat is None:
            _GAL_CACHE[key] = codes
        else:
            _GAL_CACHE[key] = _feat_from_codes(codes, feat)
    return _GAL_CACHE[key]


def _query_repr(mode, i, P, feat):
    key = (mode, i, P, feat)
    if key in _QRY_CACHE:
        return _QRY_CACHE[key]
    q = _resample(ST['modes'][mode]['q_codes'][i], P)
    out = q if feat is None else _feat_from_codes(q, feat)
    _QRY_CACHE[key] = out
    return out


# --------------------------------------------------------------------------
# cost matrix from discrete codes / features
# --------------------------------------------------------------------------
def _discrete_cost(kind, q, refs_sel):
    tr = _tables()
    P = len(q)
    if kind == 'pc':
        x = np.bitwise_xor(q[None, :, None], refs_sel[:, None, :])
        return tr['pc16'][x].astype(np.int32)
    if kind == 'field':
        x = np.bitwise_xor(q[None, :, None], refs_sel[:, None, :])
        return tr['field'][x].astype(np.int32)
    if kind == 'rankw':
        x = np.bitwise_xor(q[None, :, None], refs_sel[:, None, :])
        return tr['rankw'][x].astype(np.int32)
    if kind == 'banddiff':
        qd = tr['dg'][q].astype(np.int16)                # (P,5)
        rd = tr['dg'][refs_sel].astype(np.int16)         # (M,P,5)
        return np.abs(qd[None, :, None, :] - rd[:, None, :, :]).sum(axis=-1).astype(np.int32)
    if kind == 'set':
        qm = tr['mask'][q]                               # (P,)
        rm = tr['mask'][refs_sel]                        # (M,P)
        ov = tr['pc8'][np.bitwise_and(qm[None, :, None], rm[:, None, :])].astype(np.int32)
        return 5 - ov
    if kind in ('setrank', 'setrank1', 'setrank3'):
        alpha = {'setrank': 2, 'setrank1': 1, 'setrank3': 3}[kind]
        qm = tr['mask'][q]
        rm = tr['mask'][refs_sel]
        ov = tr['pc8'][np.bitwise_and(qm[None, :, None], rm[:, None, :])].astype(np.int32)
        qrp = tr['rp'][q].astype(np.int8)                # (P,8)
        rrp = tr['rp'][refs_sel].astype(np.int8)         # (M,P,8)
        both = (qrp[None, :, None, :] < 5) & (rrp[:, None, :, :] < 5)
        diff = np.where(both, np.abs(qrp[None, :, None, :] - rrp[:, None, :, :]), 0).sum(axis=-1)
        return alpha * (5 - ov) + diff.astype(np.int32)
    raise ValueError(kind)


def _feature_cost(q, rsel):
    q = q.astype(np.float32)
    rsel = rsel.astype(np.float32)
    diff = q[None, :, None, :] - rsel[:, None, :, :]
    return (diff * diff).sum(axis=-1).astype(np.float32)


# --------------------------------------------------------------------------
# per-query evaluation in workers
# --------------------------------------------------------------------------
def _eval_chunk(task):
    spec, mode, idxs = task
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    refs = _gallery_refs(mode, P, feat)
    st = ST['modes'][mode]
    sel_list = st['sel']
    q_truth = st['q_truth']
    wdtw = _wdtw_weights(spec['wdtw_g'], P) if spec.get('wdtw_g') else None
    tw = _time_profile(spec['time_w'], P) if spec.get('time_w') else None
    out_rec = np.zeros(len(idxs), dtype=bool)
    out_le = np.zeros(len(idxs), dtype=np.int32)
    out_best = np.full(len(idxs), -1, dtype=np.int32)
    out_ts = np.zeros(len(idxs), dtype=np.float64)
    out_bs = np.zeros(len(idxs), dtype=np.float64)
    out_second = np.full(len(idxs), -1, dtype=np.int32)
    tsum = 0.0
    for n, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        t0 = time.perf_counter()
        if feat is None:
            q = _query_repr(mode, i, P, None)
            rsel = refs[sel]
            C = _discrete_cost(spec['cost'], q, rsel)
        else:
            q = _query_repr(mode, i, P, feat)
            rsel = refs[sel]
            C = _feature_cost(q, rsel)
        if wdtw is not None:
            C = C * wdtw[None, :, :]
        if tw is not None:
            C = C * tw[None, :, None]
        scores = dtw_scores(C, spec, P)
        tsum += time.perf_counter() - t0
        pos = int(np.searchsorted(sel, truth))
        rec = pos < len(sel) and int(sel[pos]) == truth
        out_rec[n] = rec
        if not rec:
            out_le[n] = INF_I
            continue
        ts = scores[pos]
        le = int((scores <= ts).sum())
        out_le[n] = le
        out_ts[n] = float(ts)
        best_pos = int(np.argmin(scores))
        out_best[n] = int(sel[best_pos])
        out_bs[n] = float(scores[best_pos])
        if le > 1:
            # best wrong label (may be tied)
            sc = scores.astype(np.float64)
            sc[pos] = np.inf
            wp = int(np.argmin(sc))
            out_second[n] = int(sel[wp])
    return {'mode': mode, 'idxs': idxs, 'rec': out_rec, 'le': out_le, 'best': out_best,
            'truth_score': out_ts, 'best_score': out_bs, 'second': out_second,
            'ms_sum': tsum * 1000.0, 'count': len(idxs)}


def _run_variant(pool, spec, modes=(0, 1), chunk=256):
    tasks = []
    for mode in modes:
        n = ST['modes'][mode]['shortlist_queries']
        for a in range(0, n, chunk):
            tasks.append((spec, mode, list(range(a, min(n, a + chunk)))))
    res = pool.map(_eval_chunk, tasks)
    agg = {}
    for mode in modes:
        n = ST['modes'][mode]['shortlist_queries']
        d = {'rec': np.zeros(n, bool), 'le': np.zeros(n, np.int32), 'best': np.full(n, -1, np.int32),
             'truth_score': np.zeros(n), 'best_score': np.zeros(n), 'second': np.full(n, -1, np.int32)}
        ms = 0.0
        cnt = 0
        for r in res:
            if r['mode'] != mode:
                continue
            idxs = r['idxs']
            for k in ('rec', 'le', 'best', 'truth_score', 'best_score', 'second'):
                d[k][idxs] = r[k]
            ms += r['ms_sum']
            cnt += r['count']
        d['ms_mean'] = ms / max(cnt, 1)
        agg[mode] = d
    return agg


def _summarize(agg, spec, name, extra=None):
    """Aggregate per-mode per-query arrays into a JSON summary."""
    tot = {'queries': 0, 'rec': 0, 't1': 0, 't5': 0, 'ties': 0}
    bym = {}
    byr = defaultdict(lambda: {'queries': 0, 'rec': 0, 't1': 0, 't5': 0})
    ms = []
    for mode, d in sorted(agg.items()):
        n = len(d['le'])
        rec = int(d['rec'].sum())
        valid = d['rec']
        le = d['le'][valid]
        t1 = int((le == 1).sum())
        t5 = int((le <= 5).sum())
        # ties: truth is among the minimum-score labels but le > 1
        ties = int(((d['le'] > 1) & valid & (d['truth_score'] <= d['best_score'] + 1e-9)).sum())
        tot['queries'] += n; tot['rec'] += rec; tot['t1'] += t1; tot['t5'] += t5; tot['ties'] += ties
        bym[MODES[mode]] = {'queries': n, 'recall': rec, 'recall_pct': r2._pct(rec, n),
                            'top1_strict': t1, 'top1_pct': r2._pct(t1, n),
                            'top5_strict': t5, 'top5_pct': r2._pct(t5, n), 'ties': ties}
        rates = ST['modes'][mode]['q_rate']
        for r_idx in sorted(set(int(x) for x in rates)):
            m = rates == r_idx
            rn = int(m.sum())
            rr = int(d['rec'][m].sum())
            rle = d['le'][m]
            rrec = d['rec'][m]
            rt1 = int(((rle == 1) & rrec).sum())
            rt5 = int(((rle <= 5) & rrec).sum())
            b = byr[RATES[r_idx]]
            b['queries'] += rn; b['rec'] += rr; b['t1'] += rt1; b['t5'] += rt5
        ms.append(d['ms_mean'])
    n = tot['queries']
    out = {
        'variant': name, 'family': spec.get('family'), 'paper': spec.get('paper'),
        'spec': {k: v for k, v in spec.items() if k not in ('family', 'paper')},
        'queries': n,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': r2._pct(tot['rec'], n),
        'top1_strict': tot['t1'], 'top1_pct': r2._pct(tot['t1'], n),
        'top5_strict': tot['t5'], 'top5_pct': r2._pct(tot['t5'], n),
        'top1_tie_errors': tot['ties'],
        'by_mode': bym,
        'by_rate': {r: {'queries': v['queries'], 'recall': v['rec'], 'recall_pct': r2._pct(v['rec'], v['queries']),
                        'top1': v['t1'], 'top1_pct': r2._pct(v['t1'], v['queries']),
                        'top5': v['t5'], 'top5_pct': r2._pct(v['t5'], v['queries'])}
                    for r, v in sorted(byr.items(), key=lambda kv: float(kv[0]))},
        'latency_ms_per_query_host': {'fine_mean': round(float(sum(ms) / len(ms)), 3),
                                      'note': LATENCY_NOTE},
    }
    if extra:
        out.update(extra)
    return out


# --------------------------------------------------------------------------
# parts A and B
# --------------------------------------------------------------------------
def _run_family(sdk, out_path, names, schema, family_tag):
    _need_numpy()
    import multiprocessing as mp
    st = init_state(sdk)
    _attach_state(st)
    res = {'schema': schema, 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'shortlist': {'rule': 'hamm32 top-96 labels, ties included, cap 192 (round-2 rule)',
                         'queries': 24628, 'shortlist_recall_pct': None},
           'variants': {}}
    nq = sum(st['modes'][m]['shortlist_queries'] for m in (0, 1))
    nr = sum(st['modes'][m]['shortlist_contains_truth'] for m in (0, 1))
    res['shortlist']['queries'] = nq
    res['shortlist']['shortlist_contains_truth'] = nr
    res['shortlist']['shortlist_recall_pct'] = r2._pct(nr, nq)
    if family_tag == 'B':
        res['time_profiles_P24'] = {
            'definition': 'w_i multiplies the frame cost at query index i (0-based); P=24',
            'onset': _time_profile('onset', 24).round(3).tolist(),
            'coda': _time_profile('coda', 24).round(3).tolist(),
            'edge': _time_profile('edge', 24).round(3).tolist(),
            'middle': _time_profile('middle', 24).round(3).tolist()}
        res['cost_notes'] = {
            'field': 'number of the five 3-bit band digits that differ (0..5)',
            'rankw': 'sum over rank positions r of w_r * [digit differs], w=(5,4,3,2,1)',
            'banddiff': 'sum over rank positions of |band index difference| (0..35)',
            'set': '5 - |top-5 band set intersection| (0..5)',
            'setrank': '2*(5 - |set intersection|) + sum over shared bands of |rank difference|',
            'feat': 'continuous features from the same 15-bit codes: rank profile v_b=(5-rank_b)/5 if band b in top-5 else 0; '
                    'cmvn = per-utterance (24 frames) zero mean unit variance per band; '
                    'delta = first difference of CMVN features (dim 16); '
                    'ddtw = Keogh & Pazzani derivative of the rank profile; cost = squared L2'}
    res['latency_note'] = LATENCY_NOTE
    pool = mp.Pool(processes=st['workers'])
    try:
        for nm in names:
            spec = variants()[nm]
            t0 = time.time()
            agg = _run_variant(pool, spec)
            summ = _summarize(agg, spec, nm)
            res['variants'][nm] = summ
            print(f'{nm}: recall {summ["shortlist_recall_pct"]}% top1 {summ["top1_pct"]}% '
                  f'top5 {summ["top5_pct"]}% ties {summ["top1_tie_errors"]} '
                  f'fine_ms {summ["latency_ms_per_query_host"]["fine_mean"]} wall {time.time() - t0:.1f}s',
                  flush=True)
    finally:
        pool.close()
        pool.join()
    r2._write(out_path, res)
    return res


def part_a(sdk, out_path, only=None):
    names = [n for n in FAMILY_A if not only or n in only]
    return _run_family(sdk, out_path, names, 'rank15-round3-partA-v1', 'A')


def part_b(sdk, out_path, only=None):
    names = [n for n in FAMILY_B if not only or n in only]
    return _run_family(sdk, out_path, names, 'rank15-round3-partB-v1', 'B')


def part_bc(sdk, out_path, only=None):
    names = [n for n in FAMILY_C if not only or n in only]
    return _run_family(sdk, out_path, names, 'rank15-round3-partC-combos-v1', 'C')


# --------------------------------------------------------------------------
# part C: multi-template aggregation (G{1,2}, G{1,2,4})
# --------------------------------------------------------------------------
AGGS = ['min', 'mean', 'top2mean', 'softmin_tau1', 'softmin_tau2', 'softmin_tau4', 'softmin_tau8',
        'softmin_tau12', 'softmin_tau16', 'softmin_tau24', 'softmin_tau32',
        'vote_T1', 'vote_T2', 'vote_T4', 'vote_T8']


def _build_template_state(combined, gallery_rates, query_rates, limit=None):
    """Per-mode galleries with several templates per label + queries."""
    st = {'modes': {}, 'gallery_rates': list(gallery_rates), 'query_rates': list(query_rates)}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = [r for r in rows if RATES[r['rate_index']] in gallery_rates]
        qry = [r for r in rows if RATES[r['rate_index']] in query_rates]
        if limit:
            qry = qry[:limit]
        labels = sorted({r['codepoint'] for r in gal})
        lidx = {cp: i for i, cp in enumerate(labels)}
        # template column = index into gallery_rates
        obs_label = np.array([lidx[r['codepoint']] for r in gal], dtype=np.int32)
        obs_col = np.array([gallery_rates.index(RATES[r['rate_index']]) for r in gal], dtype=np.int8)
        obs_codes = [r['codes'] for r in gal]
        q_codes = [r['codes'] for r in qry]
        q_truth = np.array([lidx[r['codepoint']] for r in qry], dtype=np.int32)
        q_rate = np.array([r['rate_index'] for r in qry], dtype=np.int8)
        sel_list, _, ov = _shortlist_hamm32(q_codes, obs_codes, obs_label=obs_label,
                                            n_labels=len(labels))
        rec = 0
        for i in range(len(qry)):
            s = sel_list[i]
            pos = int(np.searchsorted(s, int(q_truth[i])))
            if pos < len(s) and int(s[pos]) == int(q_truth[i]):
                rec += 1
        g24 = np.array([_resample(c, 24) for c in obs_codes], dtype=np.uint16)
        st['modes'][mode] = {
            'labels': labels, 'lidx': lidx, 'obs_label': obs_label, 'obs_col': obs_col,
            'g24': g24, 'obs_codes': obs_codes, 'q_codes': q_codes, 'q_truth': q_truth, 'q_rate': q_rate,
            'sel': sel_list, 'n_labels': len(labels), 'n_obs': len(obs_codes),
            'shortlist_queries': len(qry), 'shortlist_contains_truth': rec,
            'shortlist_overflow': ov,
        }
        print(f'templates {gallery_rates} mode {MODES[mode]}: obs {len(obs_codes)}, '
              f'queries {len(qry)}, recall {rec}/{len(qry)} ({100.0 * rec / len(qry):.3f}%), overflow {ov}',
              flush=True)
    return st


def _eval_chunk_c2(task):
    """One query -> scores for all shortlisted observations -> aggregated label scores."""
    mode, idxs, spec, agg_names = task
    st = ST['modes'][mode]
    g24 = st['g24']
    obs_label = st['obs_label']
    obs_col = st['obs_col']
    ncol = len(ST['gallery_rates'])
    sel_list = st['sel']
    q_truth = st['q_truth']
    base_spec = dict(_V()) if spec is None else spec
    P = base_spec.get('points', 24)
    feat = base_spec.get('feat') if base_spec['cost'] == 'feat' else None
    gref = g24
    if P != 24:
        gkey = ('tpl', mode, tuple(ST['gallery_rates']), P)
        if gkey not in _GAL_CACHE:
            _GAL_CACHE[gkey] = np.array([_resample(c, P) for c in st['obs_codes']], dtype=np.uint16)
        gref = _GAL_CACHE[gkey]
    refs_all = None
    if feat is not None:
        refs_all = _feat_from_codes(gref, feat)
    res = {a: {'le': np.full(len(idxs), INF_I, np.int32), 'best': np.full(len(idxs), -1, np.int32),
               'ts': np.zeros(len(idxs)), 'bs': np.zeros(len(idxs))} for a in agg_names}
    rec_arr = np.zeros(len(idxs), dtype=bool)
    tsum = 0.0
    for n, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        # observation indices of shortlisted labels (gallery is ordered by rate then label)
        obs_idx = np.flatnonzero(np.isin(obs_label, sel))
        if feat is None:
            q = _resample(st['q_codes'][i], P)
            rsel = gref[obs_idx]
            t0 = time.perf_counter()
            C = _discrete_cost(base_spec['cost'], q, rsel)
        else:
            q = _feat_from_codes(_resample(st['q_codes'][i], P), feat)
            rsel = refs_all[obs_idx]
            t0 = time.perf_counter()
            C = _feature_cost(q, rsel)
        scores = dtw_scores(C, base_spec, P)
        tsum += time.perf_counter() - t0
        pos = np.searchsorted(sel, obs_label[obs_idx])      # position in sel (0..len(sel)-1)
        col = obs_col[obs_idx]
        S = np.full((len(sel), ncol), np.inf, dtype=np.float64)
        S[pos, col] = scores
        pos_truth = int(np.searchsorted(sel, truth))
        rec = pos_truth < len(sel) and int(sel[pos_truth]) == truth
        rec_arr[n] = rec
        if not rec:
            continue
        for a in agg_names:
            if a == 'min':
                v = S.min(axis=1)
            elif a == 'mean':
                cnt = np.isfinite(S).sum(axis=1)
                v = np.where(cnt > 0, np.where(np.isfinite(S), S, 0).sum(axis=1) / np.maximum(cnt, 1), np.inf)
            elif a == 'top2mean':
                Ss = np.sort(S, axis=1)
                cnt = np.isfinite(S).sum(axis=1)
                v = np.where(cnt >= 2, (Ss[:, 0] + Ss[:, 1]) / 2.0, Ss[:, 0])
            elif a.startswith('softmin_tau'):
                tau = float(a.split('tau')[1])
                m = S.min(axis=1)
                with np.errstate(invalid='ignore'):
                    v = m - tau * np.log(np.exp((m[:, None] - S) / tau).sum(axis=1))
            elif a.startswith('vote_T'):
                T = float(a.split('T')[1])
                vote = np.zeros(len(sel), dtype=np.float64)
                for t in range(ncol):
                    colv = S[:, t]
                    valid = np.isfinite(colv)
                    if not valid.any():
                        continue
                    mn = colv[valid].min()
                    p = np.where(valid, np.exp((mn - np.where(valid, colv, mn)) / T), 0.0)
                    z = p.sum()
                    if z > 0:
                        vote += p / z
                v = -vote  # smaller is better, like a distance
            else:
                raise ValueError(a)
            tv = v[pos_truth]
            le = int((v <= tv + 1e-12).sum())
            res[a]['le'][n] = le
            res[a]['ts'][n] = float(tv)
            bp = int(np.argmin(v))
            res[a]['best'][n] = int(sel[bp])
            res[a]['bs'][n] = float(v[bp])
    out = {'mode': mode, 'idxs': idxs, 'rec': rec_arr, 'ms_sum': tsum * 1000.0, 'count': len(idxs)}
    for a in agg_names:
        out[a] = res[a]
    return out


def _run_template_config(combined, gallery_rates, query_rates, spec=None, aggs=None, limit=None,
                         chunk=256, workers=4):
    aggs = aggs or AGGS
    st = _build_template_state(combined, gallery_rates, query_rates, limit=limit)
    global ST
    ST = st
    tasks = []
    for mode in (0, 1):
        n = st['modes'][mode]['shortlist_queries']
        for a in range(0, n, chunk):
            tasks.append((mode, list(range(a, min(n, a + chunk))), spec, aggs))
    import multiprocessing as mp
    pool = mp.Pool(processes=workers)   # fork after ST is set so workers inherit the template state
    try:
        res = pool.map(_eval_chunk_c2, tasks)
    finally:
        pool.close()
        pool.join()
    ST = st
    agg_out = {}
    for a in aggs:
        per_mode = {}
        ms = []
        for mode in (0, 1):
            n = st['modes'][mode]['shortlist_queries']
            d = {'rec': np.zeros(n, bool), 'le': np.full(n, INF_I, np.int32),
                 'best': np.full(n, -1, np.int32), 'ts': np.zeros(n), 'bs': np.zeros(n)}
            msum = 0.0
            cnt = 0
            for r in res:
                if r['mode'] != mode:
                    continue
                idxs = r['idxs']
                d['rec'][idxs] = r['rec']
                d['le'][idxs] = r[a]['le']
                d['best'][idxs] = r[a]['best']
                d['ts'][idxs] = r[a]['ts']
                d['bs'][idxs] = r[a]['bs']
                msum += r['ms_sum']
                cnt += r['count']
            d['ms_mean'] = msum / max(cnt, 1)
            per_mode[mode] = d
            ms.append(d['ms_mean'])
        agg_out[a] = (per_mode, sum(ms) / len(ms))
    return st, agg_out


def _summarize_template(per_mode, ms_mean, name, gallery_rates, query_rates, st, spec_desc):
    tot = {'queries': 0, 'rec': 0, 't1': 0, 't5': 0}
    bym = {}
    byr = defaultdict(lambda: {'queries': 0, 'rec': 0, 't1': 0, 't5': 0})
    for mode, d in sorted(per_mode.items()):
        n = len(d['le'])
        rec = int(d['rec'].sum())
        le = d['le'][d['rec']]
        t1 = int((le == 1).sum())
        t5 = int((le <= 5).sum())
        tot['queries'] += n; tot['rec'] += rec; tot['t1'] += t1; tot['t5'] += t5
        bym[MODES[mode]] = {'queries': n, 'recall': rec, 'recall_pct': r2._pct(rec, n),
                            'top1_strict': t1, 'top1_pct': r2._pct(t1, n),
                            'top5_strict': t5, 'top5_pct': r2._pct(t5, n)}
        rates = st['modes'][mode]['q_rate']
        for r_idx in sorted(set(int(x) for x in rates)):
            m = rates == r_idx
            rn = int(m.sum())
            rr = int(d['rec'][m].sum())
            rle = d['le'][m]
            rrec = d['rec'][m]
            b = byr[RATES[r_idx]]
            b['queries'] += rn; b['rec'] += rr
            b['t1'] += int(((rle == 1) & rrec).sum())
            b['t5'] += int(((rle <= 5) & rrec).sum())
    n = tot['queries']
    return {
        'config': name, 'gallery_rates': list(gallery_rates), 'query_rates': list(query_rates),
        'fine_spec': spec_desc, 'queries': n,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': r2._pct(tot['rec'], n),
        'top1_strict': tot['t1'], 'top1_pct': r2._pct(tot['t1'], n),
        'top5_strict': tot['t5'], 'top5_pct': r2._pct(tot['t5'], n),
        'by_mode': bym,
        'by_rate': {r: {'queries': v['queries'], 'recall': v['rec'], 'recall_pct': r2._pct(v['rec'], v['queries']),
                        'top1': v['t1'], 'top1_pct': r2._pct(v['t1'], v['queries']),
                        'top5': v['t5'], 'top5_pct': r2._pct(v['t5'], v['queries'])}
                    for r, v in sorted(byr.items(), key=lambda kv: float(kv[0]))},
        'latency_ms_per_query_host': {'fine_mean': round(float(ms_mean), 3), 'note': LATENCY_NOTE},
    }


def part_c(sdk, out_path, limit=None):
    _need_numpy()
    import multiprocessing as mp
    combine = r2.load_combined(sdk)
    res = {'schema': 'rank15-round3-partC-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'definition': ('Multi-template galleries G{1,2} (rates 1,2; queries 1.5/3/4) and G{1,2,4} '
                          '(rates 1,2,4; queries 1.5/3). Same mode-separated hamm32 top-96 cap-192 rule over '
                          'per-label min coarse score; fine = round-2 dtw24 (+-4 band, sym2 popcount) over the '
                          'shortlisted labels\' observations, aggregated per label as named. '
                          'Top-1/top-5 strict over all queries.'),
           'aggregation_notes': {
               'min': 'per-label minimum observation score (round-2 rule)',
               'mean': 'mean over available observations (template score averaging, Matton 2008 / Demuynck 2011)',
               'top2mean': 'mean of the two smallest observation scores (single obs -> that obs)',
               'softmin_tauN': '-tau*log(sum_o exp(-s_o/tau)) over observations (Cuturi & Blondel 2017 softmin)',
               'vote_TN': 'per template column t: softmax over labels of -s(l,t)/T, summed over t (label-level LSE voting)',
           },
           'configs': {}}
    for gid, gr, qr in (('G12', ('1', '2'), ('1.5', '3', '4')),
                        ('G124', ('1', '2', '4'), ('1.5', '3'))):
        st, agg_out = _run_template_config(combine, gr, qr, spec=None, limit=limit)
        for a in AGGS:
            per_mode, ms = agg_out[a]
            summ = _summarize_template(per_mode, ms, f'{gid}_{a}', gr, qr, st,
                                       'baseline dtw24 (popcount, band 4, sym2)')
            res['configs'][f'{gid}_{a}'] = summ
            print(f'{gid}_{a}: q {summ["queries"]} recall {summ["shortlist_recall_pct"]}% '
                  f'top1 {summ["top1_pct"]}% top5 {summ["top5_pct"]}% fine_ms {summ["latency_ms_per_query_host"]["fine_mean"]}',
                  flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# part D: normal vs whisper error decomposition (baseline fine on G1)
# --------------------------------------------------------------------------
def _jamo_cat(a, b):
    ia, va, ca = core.syllable_parts(a)
    ib, vb, cb = core.syllable_parts(b)
    di, dv, dc = ia != ib, va != vb, ca != cb
    key = ('i' if di else '') + ('v' if dv else '') + ('c' if dc else '')
    return key or 'none'


def part_d(sdk, out_path, variant='base_dtw24_b4', sample_labels=300):
    _need_numpy()
    import multiprocessing as mp
    st = init_state(sdk)
    _attach_state(st)
    spec = variants()[variant]
    pool = mp.Pool(processes=st['workers'])
    try:
        agg = _run_variant(pool, spec)
    finally:
        pool.close()
        pool.join()
    res = {'schema': 'rank15-round3-partD-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED, 'fine_variant': variant,
           'definition': ('H1 mode-separated G{1} galleries, fixed hamm32 top-96 shortlist, '
                          'baseline dtw24 fine score. Errors = queries whose strict top-1 is not the truth. '
                          'Jamo decomposition compares the true syllable with the best wrong shortlisted label.'),
           'modes': {}}
    tr = _tables()
    all_labels = st['modes'][0]['labels']
    cat_tot = {}
    for mode in (0, 1):
        d = agg[mode]
        md = st['modes'][mode]
        labels = md['labels']
        q_truth = md['q_truth']
        q_rate = md['q_rate']
        sel = md['sel']
        n = len(d['le'])
        rec = d['rec']
        le = d['le']
        err_mask = ~((rec) & (le == 1))
        err_in_sel = rec & (le > 1)
        # ties: truth is a minimum score label but le>1
        tie_mask = err_in_sel & (d['truth_score'] <= d['best_score'] + 1e-9)
        cat_counter = Counter()
        cat_by_rate = {RATES[r]: Counter() for r in (1, 2, 3, 4)}
        pair_counter = Counter()
        pair_examples = {}
        prof_sum = np.zeros(24, dtype=np.float64)
        prof_cnt = 0
        prof_win = np.zeros(24, dtype=np.int64)
        gaps = []
        ts_correct, ts_error, bs_correct, bs_error = [], [], [], []
        for i in np.flatnonzero(rec):
            truth = int(q_truth[i])
            seli = sel[i]
            if le[i] == 1:
                ts_correct.append(d['truth_score'][i])
                bs_correct.append(d['best_score'][i])
                continue
            ts_error.append(d['truth_score'][i])
            sec = int(d['second'][i])          # best wrong label
            best = int(d['best'][i])
            if d['truth_score'][i] <= d['best_score'][i] + 1e-9 and best == truth:
                # tie with truth as argmin: best wrong is 'second'
                pass
            tc = chr(int(labels[truth]))
            pc = chr(int(labels[sec]))
            cat = _jamo_cat(tc, pc)
            cat_counter[cat] += 1
            cat_by_rate[RATES[int(q_rate[i])]][cat] += 1
            pair_counter[(tc, pc)] += 1
            gaps.append(float(d['truth_score'][i] - d['best_score'][i]))
            # linear-alignment frame profile: query 24 pts vs truth / predicted templates
            q = _resample(md['q_codes'][i], 24)
            tpl_t = tr['pc16'][np.bitwise_xor(q, _resample(md['g_codes'][truth], 24))].astype(np.float64)
            tpl_p = tr['pc16'][np.bitwise_xor(q, _resample(md['g_codes'][sec], 24))].astype(np.float64)
            delta = tpl_p - tpl_t          # >0: truth closer at this frame
            prof_sum += delta
            prof_cnt += 1
            prof_win += (delta > 0).astype(np.int64)
        # predicted best for ALL top1 errors (truth in shortlist): best label from argmin
        # (if truth is argmin by tie, use second)
        # score distribution stats
        def _q(a, qs=(5, 25, 50, 75, 95)):
            if not a:
                return None
            arr = np.array(a)
            return {'n': len(a), 'mean': round(float(arr.mean()), 2),
                    'p': {str(q): round(float(np.percentile(arr, q)), 2) for q in qs}}
        # per-rate error rate
        per_rate = {}
        for r_idx in (1, 2, 3, 4):
            m = q_rate == r_idx
            rn = int(m.sum())
            rerr = int((err_mask & m).sum())
            per_rate[RATES[r_idx]] = {'queries': rn, 'errors': rerr,
                                      'top1_error_pct': r2._pct(rerr, rn)}
        # confusion pairs top 15
        pairs = []
        for (a, b), c in pair_counter.most_common(15):
            pairs.append({'truth': a, 'predicted_best_other': b, 'count': c,
                          'jamo': _jamo_cat(a, b)})
        # error rank distribution (le)
        le_hist = Counter(int(x) for x in le[err_in_sel])
        le_hist = {str(k): v for k, v in sorted(le_hist.items())}
        md_out = {
            'queries': n,
            'shortlist_recall_pct': r2._pct(int(rec.sum()), n),
            'top1_pct': r2._pct(int((rec & (le == 1)).sum()), n),
            'top5_pct': r2._pct(int((rec & (le <= 5)).sum()), n),
            'errors_total': int(err_mask.sum()),
            'errors_shortlist_miss': int((~rec).sum()),
            'errors_truth_in_shortlist': int(err_in_sel.sum()),
            'error_ties_truth_is_min': int(tie_mask.sum()),
            'jamo_category_counts': dict(cat_counter.most_common()),
            'jamo_category_share_pct': {k: r2._pct(v, int(err_in_sel.sum())) for k, v in cat_counter.most_common()},
            'jamo_category_by_rate': {r: dict(c) for r, c in cat_by_rate.items()},
            'error_rank_le_histogram': le_hist,
            'error_truth_is_second': int((le[err_in_sel] == 2).sum()),
            'top_confusion_pairs': pairs,
            'time_profile_linear': {
                'delta_mean_by_frame': [round(float(x), 3) for x in (prof_sum / max(prof_cnt, 1))],
                'truth_closer_fraction_by_frame': [round(float(x), 3) for x in (prof_win / max(prof_cnt, 1))],
                'bins6_delta_mean': [round(float(x), 3) for x in
                                     (prof_sum / max(prof_cnt, 1)).reshape(4, 6).mean(axis=1)],
                'bins6_truth_closer_frac': [round(float(x), 3) for x in
                                            (prof_win / max(prof_cnt, 1)).reshape(4, 6).mean(axis=1)],
                'note': 'delta_i = popcount(q_i xor pred_template_i) - popcount(q_i xor truth_template_i) at linear '
                        'alignment of the 24-point resampled codes; >0 means truth template is closer at frame i. '
                        'bins: frames 0-5 (onset), 6-11, 12-17, 18-23 (coda)'},
            'score_gap_true_minus_best_error': _q(gaps),
            'truth_score_correct': _q(ts_correct),
            'best_score_correct': _q(bs_correct),
            'truth_score_error': _q(ts_error),
            'best_score_error': _q(bs_error),
            'per_rate': per_rate,
        }
        res['modes'][MODES[mode]] = md_out
        cat_tot[MODES[mode]] = cat_counter
        print(f'{MODES[mode]}: top1 {md_out["top1_pct"]}% errors {md_out["errors_total"]} '
              f'(miss {md_out["errors_shortlist_miss"]}, in-sel {md_out["errors_truth_in_shortlist"]}) '
              f'cats {dict(cat_counter.most_common(4))}', flush=True)

    # template crowding + nearest-other distance per mode (sampled labels)
    rng = np.random.default_rng(SEED)
    sampled = rng.choice(st['modes'][0]['n_labels'], size=sample_labels, replace=False)
    crowd = {}
    for mode in (0, 1):
        md = st['modes'][mode]
        g24 = np.array([_resample(c, 24) for c in md['g_codes']], dtype=np.uint16)
        nnd = []
        near5 = []
        near10 = []
        near20 = []
        mean_d = []
        tr = _tables()
        for s in sampled:
            q = g24[s]
            C = tr['pc16'][np.bitwise_xor(q[None, :, None], g24[:, None, :])].astype(np.int32)
            sc = dtw_scores(C, dict(_V()), 24)
            sc[s] = 10 ** 6
            nnd.append(int(sc.min()))
            near5.append(int((sc <= 5).sum()))
            near10.append(int((sc <= 10).sum()))
            near20.append(int((sc <= 20).sum()))
            mean_d.append(float(sc.mean()))
        arr = np.array(nnd)
        hist = {'0': int((arr == 0).sum()),
                '1-5': int(((arr > 0) & (arr <= 5)).sum()),
                '6-10': int(((arr > 5) & (arr <= 10)).sum()),
                '11-20': int(((arr > 10) & (arr <= 20)).sum()),
                '21-40': int(((arr > 20) & (arr <= 40)).sum()),
                '41-80': int(((arr > 40) & (arr <= 80)).sum()),
                '>80': int((arr > 80).sum())}
        # per-label top-1 error rate (all queries of that label) vs crowding of the sampled labels
        d = agg[mode]
        q_truth = md['q_truth']
        correct = d['rec'] & (d['le'] == 1)
        n_lab = md['n_labels']
        cnt = np.bincount(q_truth, minlength=n_lab)
        errc = np.bincount(q_truth[~correct], minlength=n_lab)
        err_rate = errc[sampled] / np.maximum(cnt[sampled], 1)
        def _rank(a):
            return np.argsort(np.argsort(a)).astype(np.float64)
        sp = float(np.corrcoef(_rank(err_rate), _rank(np.array(nnd, dtype=np.float64)))[0, 1])
        pe = float(np.corrcoef(err_rate, np.array(nnd, dtype=np.float64))[0, 1])
        crowd[MODES[mode]] = {
            'sampled_labels': int(sample_labels),
            'nearest_other_template_dtw24': {'mean': round(float(arr.mean()), 2),
                                              'p10': int(np.percentile(arr, 10)),
                                              'p50': int(np.percentile(arr, 50)),
                                              'p90': int(np.percentile(arr, 90)),
                                              'min': int(arr.min()), 'max': int(arr.max())},
            'nearest_other_histogram': hist,
            'duplicate_template_labels_in_sample': int((arr == 0).sum()),
            'labels_within_distance_5': round(float(np.mean(near5)), 2),
            'labels_within_distance_10': round(float(np.mean(near10)), 2),
            'labels_within_distance_20': round(float(np.mean(near20)), 2),
            'mean_distance_to_all_other_labels': round(float(np.mean(mean_d)), 2),
            'spearman_nearest_other_vs_label_top1_error_rate': round(sp, 3),
            'pearson_nearest_other_vs_label_top1_error_rate': round(pe, 3),
            'note': 'rate-1 templates of the same mode, baseline dtw24 distance to all other labels (not itself). '
                    'Correlation over the 300 sampled labels: tighter nearest-other template <-> higher label top-1 error rate.',
        }
        print(f'crowding {MODES[mode]}: nearest-other median {np.percentile(arr, 50)} mean {arr.mean():.2f} '
              f'within10 {np.mean(near10):.1f} dup {int((arr == 0).sum())} spearman {sp:.2f}', flush=True)
    res['template_crowding'] = crowd
    # exact sampled-code duplicates: labels whose 24-point resampled rate-1 code sequence is identical
    dup_info = {}
    for mode in (0, 1):
        md = st['modes'][mode]
        labels = md['labels']
        g24 = [_resample(c, 24).tobytes() for c in md['g_codes']]
        groups = defaultdict(list)
        for l, key in enumerate(g24):
            groups[key].append(l)
        dup_groups = [v for v in groups.values() if len(v) > 1]
        dup_labels = set(l for g in dup_groups for l in g)
        d = agg[mode]
        q_truth = md['q_truth']
        correct = d['rec'] & (d['le'] == 1)
        in_dup = np.isin(q_truth, np.array(sorted(dup_labels), dtype=np.int32))
        dup_info[MODES[mode]] = {
            'labels_with_identical_24pt_template': len(dup_labels),
            'duplicate_groups': len(dup_groups),
            'largest_groups': [''.join(chr(int(labels[l])) for l in g) for g in
                               sorted(dup_groups, key=len, reverse=True)[:10]],
            'queries_on_duplicate_labels': int(in_dup.sum()),
            'top1_pct_on_duplicate_labels': r2._pct(int((correct & in_dup).sum()), int(in_dup.sum())),
            'top1_pct_other_labels': r2._pct(int((correct & ~in_dup).sum()), int((~in_dup).sum())),
            'note': 'identical 24-point resampled code sequence among rate-1 templates of the same mode',
        }
        print(f'duplicates {MODES[mode]}: {len(dup_labels)} labels in {len(dup_groups)} groups '
              f'({100.0 * len(dup_labels) / len(labels):.1f}%); top1 on those labels '
              f'{dup_info[MODES[mode]]["top1_pct_on_duplicate_labels"]}% vs other '
              f'{dup_info[MODES[mode]]["top1_pct_other_labels"]}%', flush=True)
    res['template_duplicates'] = dup_info
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# part F: SimHash (random-hyperplane LSH) shortlist — Charikar 2002 / Indyk & Motwani 1998
# --------------------------------------------------------------------------
def part_f(sdk, out_path, bits=64, block=128):
    _need_numpy()
    import multiprocessing as mp
    st = init_state(sdk)
    rng = np.random.default_rng(SEED)
    R = rng.standard_normal((24 * 8, bits)).astype(np.float32)
    res = {'schema': 'rank15-round3-partF-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'definition': ('Random-hyperplane SimHash (Charikar 2002) of the 24x8 band-rank profile '
                          '(192-dim) with %d bits, seed %d; shortlist = top-96 labels by smallest hash Hamming '
                          'distance (ties included, cap 192), same rule as hamm32; fine = baseline dtw24.' % (bits, SEED)),
           'per_mode': {}}
    tr = _tables()
    for mode in (0, 1):
        md = st['modes'][mode]
        g24 = np.array([_resample(c, 24) for c in md['g_codes']], dtype=np.uint16)
        gfeat = _feat_from_codes(g24, 'rankprof').reshape(len(g24), -1)
        gbits = (gfeat @ R >= 0).astype(np.uint8)                       # (nobs, bits)
        nq = len(md['q_codes'])
        sel_list = []
        cand_counts = []
        rec = 0
        ov = 0
        truth = md['q_truth']
        for a in range(0, nq, block):
            qb = md['q_codes'][a:a + block]
            q24 = np.array([_resample(c, 24) for c in qb], dtype=np.uint16)
            qfeat = _feat_from_codes(q24, 'rankprof').reshape(len(qb), -1)
            qbits = (qfeat @ R >= 0).astype(np.uint8)                   # (b, bits)
            for i in range(len(qb)):
                d = np.bitwise_xor(gbits, qbits[i][None, :]).sum(axis=1, dtype=np.int32)
                cut = np.partition(d, K - 1)[K - 1]
                s = np.flatnonzero(d <= cut).astype(np.int32)
                cand_counts.append(len(s))
                if len(s) > CAP:
                    ov += 1
                if d[int(truth[a + i])] <= cut:
                    rec += 1
                sel_list.append(s)
        res['per_mode'][MODES[mode]] = {
            'queries': nq, 'shortlist_contains_truth': rec, 'shortlist_recall_pct': r2._pct(rec, nq),
            'overflow': ov, 'avg_candidates': round(float(np.mean(cand_counts)), 1),
            'p95_candidates': int(np.percentile(cand_counts, 95)),
            'hash_hamming_shortlist_sel': sel_list,
        }
        print(f'SimHash {MODES[mode]}: recall {rec}/{nq} ({100.0 * rec / nq:.3f}%), '
              f'avg cand {np.mean(cand_counts):.1f}, overflow {ov}', flush=True)
    # evaluate baseline fine score on the SimHash shortlists
    spec = variants()['base_dtw24_b4']
    for mode in (0, 1):
        st['modes'][mode]['sel'] = res['per_mode'][MODES[mode]].pop('hash_hamming_shortlist_sel')
    _attach_state(st)
    pool = mp.Pool(processes=st['workers'])
    try:
        agg = _run_variant(pool, spec)
    finally:
        pool.close()
        pool.join()
    summ = _summarize(agg, spec, 'simhash64_top96_dtw24_b4')
    for mode in (0, 1):
        pm = res['per_mode'][MODES[mode]]
        bm = summ['by_mode'][MODES[mode]]
        pm.update({'top1_pct': bm['top1_pct'], 'top5_pct': bm['top5_pct'],
                   'top1_strict': bm['top1_strict'], 'top5_strict': bm['top5_strict']})
    res['summary'] = {k: summ[k] for k in ('queries', 'shortlist_contains_truth', 'shortlist_recall_pct',
                                           'top1_strict', 'top1_pct', 'top5_strict', 'top5_pct',
                                           'by_mode', 'by_rate', 'latency_ms_per_query_host')}
    res['latency'] = summ['latency_ms_per_query_host']
    res['reference_hamm32_k96'] = {'recall_pct': 93.991, 'top1_pct': 47.596, 'top5_pct': 79.860,
                                   'avg_candidates': 99.9, 'source': 'round3-partA base_dtw24_b4'}
    print('simhash64_top96_dtw24_b4: recall', summ['shortlist_recall_pct'], 'top1', summ['top1_pct'],
          'top5', summ['top5_pct'], flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# part E: best combination validation (G{1} and G{1,2})
# --------------------------------------------------------------------------
def part_e(sdk, out_path, variant='base_dtw24_b4', agg='min', limit=None, which='both', aggs=None):
    _need_numpy()
    import multiprocessing as mp
    st = init_state(sdk)
    _attach_state(st)
    spec = variants()[variant]
    res = {'schema': 'rank15-round3-partE-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED, 'variant': variant, 'aggregation': agg,
           'configs': {}}
    pool = None
    try:
        if which in ('both', 'g1'):
            # G1
            pool = mp.Pool(processes=st['workers'])
            agg1 = _run_variant(pool, spec)
            summ1 = _summarize(agg1, spec, f'G1_{variant}')
            res['configs']['G1_best'] = summ1
            print('G1_best', summ1['queries'], 'recall', summ1['shortlist_recall_pct'],
                  'top1', summ1['top1_pct'], 'top5', summ1['top5_pct'],
                  'fine_ms', summ1['latency_ms_per_query_host']['fine_mean'], flush=True)
            pool.close(); pool.join(); pool = None
        if which in ('both', 'g12'):
            # G{1,2} held-out (own pool: forked after the template state is installed)
            combine = st['combined']
            agg_list = aggs or [agg]
            st2, agg_out = _run_template_config(combine, ('1', '2'), ('1.5', '3', '4'),
                                                spec=spec, aggs=agg_list, limit=limit, workers=st['workers'])
            for an in agg_list:
                per_mode, ms = agg_out[an]
                summ2 = _summarize_template(per_mode, ms, f'G12_{variant}_{an}', ('1', '2'), ('1.5', '3', '4'),
                                            st2, f'{variant} + {an}')
                key = 'G12_best' if an == agg else f'G12_best_{an}'
                res['configs'][key] = summ2
                print(key, summ2['queries'], 'recall', summ2['shortlist_recall_pct'],
                      'top1', summ2['top1_pct'], 'top5', summ2['top5_pct'],
                      'fine_ms', summ2['latency_ms_per_query_host']['fine_mean'], flush=True)
    finally:
        if pool is not None:
            pool.close()
            pool.join()
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
def merge(part_paths, out_path):
    merged = {'schema': 'rank15-round3-metrics-v1',
              'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
              'scope': SCOPE, 'seed': SEED,
              'note': ('Round-3 fine-DTW experiments over the pinned WK15CAN2 bank + experimental WK15OBS2 DB '
                       '(same 24,628 H1 queries, same hamm32 top-96 shortlist as round 2). Synthetic-TTS '
                       'retrieval diagnostics only; not human whisper accuracy. Latencies are host numpy/python '
                       'per-query CPU measurements in a 4-worker pool, not Android device timing.'),
              'parts': {}}
    for p in part_paths:
        merged['parts'][p.name] = json.loads(p.read_text())
    r2._write(out_path, merged)


def _build_parser():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd')
    s = sub.add_parser('part-a'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partA.json')); s.add_argument('--only', default=None); s.set_defaults(func=lambda a: part_a(a.sdk, pathlib.Path(a.out), only=(a.only.split(',') if a.only else None)))
    s = sub.add_parser('part-b'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partB.json')); s.add_argument('--only', default=None); s.set_defaults(func=lambda a: part_b(a.sdk, pathlib.Path(a.out), only=(a.only.split(',') if a.only else None)))
    s = sub.add_parser('part-cb'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partCB.json')); s.add_argument('--only', default=None); s.set_defaults(func=lambda a: part_bc(a.sdk, pathlib.Path(a.out), only=(a.only.split(',') if a.only else None)))
    s = sub.add_parser('part-c'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partC.json')); s.add_argument('--limit', type=int, default=None); s.set_defaults(func=lambda a: part_c(a.sdk, pathlib.Path(a.out), limit=a.limit))
    s = sub.add_parser('part-d'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partD.json')); s.add_argument('--variant', default='base_dtw24_b4'); s.add_argument('--sample-labels', type=int, default=300); s.set_defaults(func=lambda a: part_d(a.sdk, pathlib.Path(a.out), variant=a.variant, sample_labels=a.sample_labels))
    s = sub.add_parser('part-f'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partF.json')); s.set_defaults(func=lambda a: part_f(a.sdk, pathlib.Path(a.out)))
    s = sub.add_parser('part-e'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round3-partE.json')); s.add_argument('--variant', default='base_dtw24_b4'); s.add_argument('--agg', default='min'); s.add_argument('--limit', type=int, default=None); s.add_argument('--which', default='both', choices=['both', 'g1', 'g12']); s.add_argument('--aggs', default=None); s.set_defaults(func=lambda a: part_e(a.sdk, pathlib.Path(a.out), variant=a.variant, agg=a.agg, limit=a.limit, which=a.which, aggs=(a.aggs.split(',') if a.aggs else None)))
    s = sub.add_parser('merge'); s.add_argument('--parts', nargs='+', required=True); s.add_argument('--out', default=str(HERE / 'round3-metrics.json')); s.set_defaults(func=lambda a: merge([pathlib.Path(x) for x in a.parts], pathlib.Path(a.out)))
    return p


def main():
    p = _build_parser()
    if len(sys.argv) == 1:
        p.print_usage()
        print('\nExample (run from the repository root):\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py part-a --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py part-b --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py part-c --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py part-d --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py part-e --sdk . --variant <name> --agg <agg>\n'
              '  python3 experiments/rank15-expansion/rank15_round3.py merge --parts round3-part*.json')
        return
    a = p.parse_args()
    if not hasattr(a, 'func'):
        p.print_usage(); return
    a.func(a)


if __name__ == '__main__':
    main()
