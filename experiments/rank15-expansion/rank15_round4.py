#!/usr/bin/env python3
"""Rank15 round-4 evaluation (synthetic-only): equivalence-class metric, precision
tuning sweep, two-stage cascade Pareto, and a device-local + public join prototype.

Builds on round-3 (`rank15_round3.py`, PR #1451) with the identical pinned
WK15CAN2 bank / experimental WK15OBS2 observation DB, identical 24,628 H1
queries and identical hamm32 top-96 shortlist (seed 20261228).  Round 4 adds:

  * strict AND equivalence-class (rate-1 code-identical label group) top-1/top-5
    on every summary;
  * a vectorised numpy port of the fine DTW (matmul L2 cost + anti-diagonal DP)
    that is bit-identical to round-3 for integer costs and ~6x faster for the
    8-D float rank-profile costs (same arithmetic order verified on samples;
    float matmul rounding differences are tracked as parity notes);
  * resolution / distance / band / constraint / time-weight / feature-combination
    sweeps on G{1} (selected on G{1}, validated on held-out G{1,2});
  * two-stage cascade (cheap DTW / coarse pass top-M -> best fine rerank) with
    accuracy vs latency Pareto for M in {8,12,16,24,32};
  * Ratanamahatana-Keogh style learned per-(mode,rate) warping band;
  * a public + local-collected observation join simulation with zero leakage
    (rate 1.5/2 observations simulated as local; rate 3/4 queries held out),
    Bayesian-shrinkage / local-priority weighted softmin / union-min rules and
    a local frequency/correction tie-break for homophone equivalence classes.

Subcommands: part-a, part-b, part-cascade, part-cascade-g12, part-rk,
part-local, merge (numpy required for evaluation only; no arguments -> usage
exit 0).

The pinned WK15CAN2 bank is read-only and SHA-checked.  Nothing here is wired
into the app; the local-join schema prototype uses an in-memory SQLite database
and no real user data.  All numbers are synthetic-TTS (eSpeak-NG WASM) retrieval
diagnostics, not human whisper recognition accuracy.
"""
import argparse
import json
import math
import os
import pathlib
import sys
import time
from collections import defaultdict

# multiprocessing pool + BLAS: keep each worker single-threaded (avoids 4x4 oversubscription)
for _v in ('OMP_NUM_THREADS', 'OPENBLAS_NUM_THREADS', 'MKL_NUM_THREADS', 'NUMEXPR_NUM_THREADS'):
    os.environ.setdefault(_v, '1')

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
try:
    import numpy as np
    import rank15_core as core
    import rank15_round2 as r2
    import rank15_round3 as r3
    _IMPORT_ERROR = None
except ImportError as _e:  # numpy absent on a bare runner: no-arg usage still works
    np = None
    core = None
    r2 = None
    r3 = None
    _IMPORT_ERROR = _e

SEED = 20261228
RATES = ('1', '1.5', '2', '3', '4')
MODES = ('normal', 'whisper_variant')
SCOPE = ('SYNTHETIC_EXPERIMENTAL_ONLY: eSpeak-NG WASM 1.52-dev ko / ko+whisper, atempo 1..4x. '
         'Retrieval diagnostics, not human whisper recognition accuracy.')
LATENCY_NOTE = ('host numpy/python port (round-4 vectorised matmul cost + anti-diagonal DP), '
                '4-worker process pool, 4-core container; per-query CPU ms inside worker, '
                'not Android device timing')
K = 96
CAP = 192
INF_I = 30000
TAUS_TEMPLATE = (0.5, 1, 2, 4, 8, 12, 16, 24, 32, 64, 128, 256)


def _need_numpy():
    if np is None or core is None or r2 is None or r3 is None:
        raise SystemExit(f'numpy/rank15 modules unavailable ({_IMPORT_ERROR}); '
                         'install numpy first (pip install numpy)')


def _pct(a, b):
    return round(100.0 * a / b, 3) if b else 0.0


# --------------------------------------------------------------------------
# round-4 fine variant registry
# --------------------------------------------------------------------------
def _V(**kw):
    d = {'cost': 'feat', 'feat': 'rankprof_cmvn', 'aux': None, 'aux_w': 0.0,
         'dist': 'l2', 'band': 8, 'points': 48, 'weights': 'sym2', 'dur_pen': 0,
         'slope_p1': False, 'wdtw_g': None, 'soft_gamma': None, 'time_w': None,
         'hyb_setrank': 0.0, 'huber_delta': 1.0, 'family': 'A', 'paper': '', 'desc': ''}
    d.update(kw)
    return d


def build_variants():
    v = {}
    v['base_dtw24_b4'] = _V(cost='pc', feat=None, points=24, band=4, family='REF',
                            paper='round-2 fine baseline (popcount, band 4, sym2)',
                            desc='strict baseline reproduction check')
    v['r3_best_cmvn48_b8'] = _V(feat='rankprof_cmvn', points=48, band=8, family='REF',
                                paper='round-3 best (Viikki & Laurila 1998 CMVN rank profile, L2, band 8)',
                                desc='round-3 ceiling reproduction check')
    # resolution
    v['res32_cmvn_b6'] = _V(points=32, band=6, family='RES', paper='sample resolution',
                            desc='32-point CMVN rank profile, band 6, L2')
    v['res64_cmvn_b10'] = _V(points=64, band=10, family='RES', paper='sample resolution',
                             desc='64-point CMVN rank profile, band 10, L2')
    v['res96_cmvn_b12'] = _V(points=96, band=12, family='RES', paper='sample resolution',
                             desc='96-point CMVN rank profile, band 12, L2')
    v['res64_cmvn_b8'] = _V(points=64, band=8, family='RES', paper='sample resolution',
                            desc='64-point CMVN rank profile, band 8, L2')
    # band at 48
    v['cmvn48_b6'] = _V(points=48, band=6, family='BAND', paper='Sakoe & Chiba 1978 band',
                        desc='48-point CMVN, band 6')
    v['cmvn48_b10'] = _V(points=48, band=10, family='BAND', paper='Sakoe & Chiba 1978 band',
                         desc='48-point CMVN, band 10')
    v['cmvn48_b12'] = _V(points=48, band=12, family='BAND', paper='Sakoe & Chiba 1978 band',
                         desc='48-point CMVN, band 12')
    # distance
    v['cmvn48_l1_b8'] = _V(dist='l1', family='DIST', paper='L1 distance on CMVN rank profile',
                          desc='48-point CMVN, L1, band 8')
    v['cmvn48_huber_b8'] = _V(dist='huber', huber_delta=1.0, family='DIST',
                              paper='Huber loss (delta 1.0) on CMVN rank profile',
                              desc='48-point CMVN, Huber(delta=1), band 8')
    v['cmvn48_cosine_b8'] = _V(dist='cosine', family='DIST',
                               paper='cosine distance on CMVN rank profile',
                               desc='48-point CMVN, 1-cos, band 8')
    # constraints
    v['cmvn48_slope_b8'] = _V(slope_p1=True, family='CON', paper='Sakoe & Chiba 1978 P=1 slope constraint',
                              desc='48-point CMVN + P=1 slope constraint, band 8')
    for lam in (2, 4, 8, 16):
        v[f'cmvn48_durpen{lam}_b8'] = _V(dur_pen=lam, family='CON',
                                         paper='Sakoe & Chiba 1978 additive duration penalty',
                                         desc=f'48-point CMVN + duration penalty lambda={lam}')
    for g in (0.0125, 0.025, 0.05):
        v[f'cmvn48_wdtw_g{g}_b8'] = _V(wdtw_g=g, family='CON',
                                       paper='Jeong et al. 2011 WDTW modified logistic weights',
                                       desc=f'48-point CMVN + WDTW g={g}')
    # time weighting
    for tw in ('onset', 'coda', 'u', 'u_strong', 'u_wide'):
        v[f'cmvn48_tw_{tw}_b8'] = _V(time_w=tw, family='TW',
                                     paper='Korean syllable onset/vowel/coda interval weighting (CVC)',
                                     desc=f'48-point CMVN + time profile {tw}')
    # feature combinations
    for w in (0.25, 0.5, 1.0):
        v[f'cmvn48_delta_w{w}_b8'] = _V(aux='delta', aux_w=w, family='FEAT',
                                        paper='Furui 1986 delta weighted into CMVN rank profile',
                                        desc=f'CMVN + {w}*delta (16-D)')
    for w in (0.25, 0.5):
        v[f'cmvn48_ordpair_w{w}_b8'] = _V(aux='ordpair', aux_w=w, family='FEAT',
                                          paper='rank-order pairwise feature (lightweight)',
                                          desc=f'CMVN + {w}*rank-order pair signs (28-D)')
    v['cmvn48_rankonehot_w0.25_b8'] = _V(aux='rankonehot', aux_w=0.25, family='FEAT',
                                         paper='rank-order one-hot profile (lightweight)',
                                         desc='CMVN + 0.25*rank-position one-hot (40-D)')
    for w in (0.5, 1.0):
        v[f'cmvn48_hyb_setrank{w}_b8'] = _V(hyb_setrank=w, family='FEAT',
                                            paper='feature + discrete set+rank cost hybrid',
                                            desc=f'CMVN L2 + {w}*setrank cost')
    v['res48_rankprof_b8'] = _V(feat='rankprof', points=48, band=8, family='FEAT',
                                 paper='CMVN ablation at 48 points',
                                 desc='48-point rank profile without CMVN')
    # round-4 second-stage combinations of the levers that won on G{1}
    v['cmvn48_cosine_hyb_setrank0.25_b8'] = _V(dist='cosine', hyb_setrank=0.25, family='COMBO',
                                               paper='cosine + setrank hybrid',
                                               desc='48-point CMVN cosine + 0.25*setrank')
    v['cmvn48_cosine_hyb_setrank0.5_b8'] = _V(dist='cosine', hyb_setrank=0.5, family='COMBO',
                                              paper='cosine + setrank hybrid',
                                              desc='48-point CMVN cosine + 0.5*setrank')
    v['cmvn48_huber_hyb_setrank0.5_b8'] = _V(dist='huber', huber_delta=1.0, hyb_setrank=0.5,
                                             family='COMBO', paper='Huber + setrank hybrid',
                                             desc='48-point CMVN Huber(1) + 0.5*setrank')
    v['cmvn48_l1_hyb_setrank0.5_b8'] = _V(dist='l1', hyb_setrank=0.5, family='COMBO',
                                          paper='L1 + setrank hybrid',
                                          desc='48-point CMVN L1 + 0.5*setrank')
    v['cmvn48_ordpair0.5_hyb_setrank1.0_b8'] = _V(aux='ordpair', aux_w=0.5, hyb_setrank=1.0,
                                                 family='COMBO', paper='rank-order + setrank hybrid',
                                                 desc='CMVN + 0.5*ordpair + 1.0*setrank')
    v['res64_cmvn_hyb_setrank1.0_b10'] = _V(points=64, band=10, hyb_setrank=1.0, family='COMBO',
                                            paper='64-point + setrank hybrid',
                                            desc='64-point CMVN + 1.0*setrank, band 10')
    v['res64_cosine_b10'] = _V(points=64, band=10, dist='cosine', family='COMBO',
                               paper='64-point cosine', desc='64-point CMVN cosine, band 10')
    v['cmvn48_huber_delta0.5_b8'] = _V(dist='huber', huber_delta=0.5, family='COMBO',
                                       paper='Huber delta sweep', desc='48-point CMVN Huber(0.5)')
    v['cmvn48_huber_hyb_setrank0.5_b12'] = _V(dist='huber', huber_delta=1.0, hyb_setrank=0.5,
                                              band=12, family='VAR_COMBO',
                                              paper='variable-rate combo: wide band 12 + Huber/setrank hybrid',
                                              desc='48-point CMVN Huber(1)+0.5*setrank, band 12 (variable-rate stress combo)')
    return v


VARIANTS = None


def variants():
    global VARIANTS
    if VARIANTS is None:
        VARIANTS = build_variants()
    return VARIANTS


FAMILY_A4 = ['base_dtw24_b4', 'r3_best_cmvn48_b8', 'res32_cmvn_b6', 'res64_cmvn_b10',
             'res96_cmvn_b12', 'res64_cmvn_b8', 'cmvn48_b6', 'cmvn48_b10', 'cmvn48_b12',
             'cmvn48_l1_b8', 'cmvn48_huber_b8', 'cmvn48_cosine_b8', 'cmvn48_slope_b8',
             'cmvn48_durpen2_b8', 'cmvn48_durpen4_b8', 'cmvn48_durpen8_b8', 'cmvn48_durpen16_b8',
             'cmvn48_wdtw_g0.0125_b8', 'cmvn48_wdtw_g0.025_b8', 'cmvn48_wdtw_g0.05_b8',
             'cmvn48_tw_onset_b8', 'cmvn48_tw_coda_b8', 'cmvn48_tw_u_b8',
             'cmvn48_tw_u_strong_b8', 'cmvn48_tw_u_wide_b8',
             'cmvn48_delta_w0.25_b8', 'cmvn48_delta_w0.5_b8', 'cmvn48_delta_w1.0_b8',
             'cmvn48_ordpair_w0.25_b8', 'cmvn48_ordpair_w0.5_b8',
             'cmvn48_rankonehot_w0.25_b8', 'cmvn48_hyb_setrank0.5_b8',
             'cmvn48_hyb_setrank1.0_b8', 'res48_rankprof_b8',
             'cmvn48_cosine_hyb_setrank0.25_b8', 'cmvn48_cosine_hyb_setrank0.5_b8',
             'cmvn48_huber_hyb_setrank0.5_b8', 'cmvn48_l1_hyb_setrank0.5_b8',
             'cmvn48_ordpair0.5_hyb_setrank1.0_b8', 'res64_cmvn_hyb_setrank1.0_b10',
             'res64_cosine_b10', 'cmvn48_huber_delta0.5_b8']


# --------------------------------------------------------------------------
# feature transforms
# --------------------------------------------------------------------------
_ORDPAIR_IDX = None


def _ordpair_idx():
    global _ORDPAIR_IDX
    if _ORDPAIR_IDX is None:
        ii, jj = [], []
        for a in range(8):
            for b in range(a + 1, 8):
                ii.append(a)
                jj.append(b)
        _ORDPAIR_IDX = (np.array(ii, dtype=np.int64), np.array(jj, dtype=np.int64))
    return _ORDPAIR_IDX


def _delta(v):
    d = np.zeros_like(v)
    d[..., 1:-1, :] = (v[..., 2:, :] - v[..., :-2, :]) / 2.0
    d[..., 0, :] = d[..., 1, :]
    d[..., -1, :] = d[..., -2, :]
    return d


def feat_from_codes(codes_res, feat, aux=None, aux_w=0.0):
    """codes_res (...,P) uint16 -> float32 (...,P,D) feature."""
    tr = r3._tables()
    rp = tr['rp'][codes_res]                         # (...,P,8) int8 rank 0..4 or 5=absent
    v = np.where(rp < 5, (5.0 - rp.astype(np.float32)) / 5.0, 0.0).astype(np.float32)
    vn = None
    if feat == 'rankprof':
        base = v
    elif feat == 'rankprof_cmvn':
        m = v.mean(axis=-2, keepdims=True)
        s = v.std(axis=-2, keepdims=True)
        vn = ((v - m) / (s + 1e-3)).astype(np.float32)
        base = vn
    elif feat == 'cmvn_delta':
        m = v.mean(axis=-2, keepdims=True)
        s = v.std(axis=-2, keepdims=True)
        vn = ((v - m) / (s + 1e-3)).astype(np.float32)
        base = np.concatenate([vn, _delta(vn)], axis=-1).astype(np.float32)
    else:
        raise ValueError(feat)
    if aux:
        if aux == 'delta':
            if vn is None:
                m = v.mean(axis=-2, keepdims=True)
                s = v.std(axis=-2, keepdims=True)
                vn = ((v - m) / (s + 1e-3)).astype(np.float32)
            a = _delta(vn)
        elif aux == 'ordpair':
            ii, jj = _ordpair_idx()
            ri = rp[..., ii].astype(np.float32)
            rj = rp[..., jj].astype(np.float32)
            a = np.sign(rj - ri).astype(np.float32)
        elif aux == 'rankonehot':
            oh = np.zeros(rp.shape + (5,), dtype=np.float32)
            for rr in range(5):
                oh[..., rr] = (rp == rr).astype(np.float32)
            a = oh.reshape(rp.shape[:-1] + (40,)).astype(np.float32)
        else:
            raise ValueError(aux)
        base = np.concatenate([base, (aux_w * a).astype(np.float32)], axis=-1).astype(np.float32)
    return base


# --------------------------------------------------------------------------
# resampling modes (linear / adaptive 3-segment normalization / log-time)
# --------------------------------------------------------------------------
def resample_codes(codes, P, mode='linear'):
    if mode in (None, '', 'linear'):
        return r3._resample(codes, P)
    L = len(codes)
    if L < 2:
        return np.full(P, codes[0], dtype=np.uint16)
    if mode.startswith('log'):
        a = float(mode[3:])
        if abs(a) < 1e-9:
            return r3._resample(codes, P)
        t = (np.exp(a * np.arange(P) / (P - 1)) - 1.0) / (np.exp(a) - 1.0)
        idx = np.clip(np.rint(t * (L - 1)).astype(int), 0, L - 1)
        return np.array([codes[j] for j in idx], dtype=np.uint16)
    if mode.startswith('seg3_'):
        shares = [float(x) / 100.0 for x in mode.split('_')[1:]]
        if len(shares) != 3 or L < 8:
            return r3._resample(codes, P)
        arr = np.array(codes, dtype=np.int32)
        tr = r3._tables()
        ch = tr['pc16'][np.bitwise_xor(arr[1:], arr[:-1])].astype(np.float32)

        def peak(lo, hi):
            a = max(1, int(lo * (L - 1)))
            b = min(L - 2, int(hi * (L - 1)))
            if b <= a:
                return max(1, int(0.5 * (L - 1)))
            return a + int(np.argmax(ch[a:b + 1]))

        b1 = peak(0.15, 0.42)
        b2 = peak(0.58, 0.85)
        if b2 <= b1 + 1:
            b2 = min(L - 2, b1 + 2)
        bounds_idx = [0, b1 + 1, b2 + 1, L - 1]
        ns = [max(1, int(round(s * P))) for s in shares]
        guard = 0
        while sum(ns) != P and guard < P:
            guard += 1
            if sum(ns) < P:
                ns[int(np.argmax(shares))] += 1
            else:
                j = int(np.argmax(ns))
                if ns[j] > 1:
                    ns[j] -= 1
                else:
                    break
        out = []
        for k, n_k in enumerate(ns):
            a = bounds_idx[k]
            b = bounds_idx[k + 1]
            if b <= a:
                b = min(L - 1, a + 1)
            idx = np.rint(np.linspace(a, b, n_k)).astype(int)
            out.extend(int(codes[j]) for j in idx)
        if len(out) != P:
            return r3._resample(codes, P)
        return np.array(out, dtype=np.uint16)
    raise ValueError(mode)


# --------------------------------------------------------------------------
# fast cost + anti-diagonal DTW (non-slope); slope/soft fall back to round-3
# --------------------------------------------------------------------------
_DIAG_CACHE = {}


def _diags(P, band):
    key = (P, band)
    if key not in _DIAG_CACHE:
        stride = P + 1
        out = []
        for s in range(2, 2 * P + 1):
            ii = []
            jj = []
            for i in range(1, P + 1):
                j = s - i
                if 1 <= j <= P and abs(i - j) <= band:
                    ii.append(i)
                    jj.append(j)
            if ii:
                ii = np.array(ii)
                jj = np.array(jj)
                out.append((ii * stride + jj, (ii - 1) * stride + (jj - 1),
                            (ii - 1) * stride + jj, ii * stride + (jj - 1),
                            (ii - 1) * P + (jj - 1)))
        _DIAG_CACHE[key] = out
    return _DIAG_CACHE[key]


def _fast_dtw_slope(C, spec, P, p05):
    wd, wv, wh = r3.WEIGHTS[spec['weights']]
    lam = spec.get('dur_pen', 0) or 0
    band = spec.get('band', 4)
    M = C.shape[0]
    stride = P + 1
    DG = np.full((M, stride * stride), inf_dtype(C), dtype=C.dtype)
    V = DG.copy()
    H = DG.copy()
    DG[:, 0] = 0
    V[:, 0] = 0
    H[:, 0] = 0
    Cflat = C.reshape(M, P * P)
    for cell, a_src, b_src, c_src, cidx in _diags(P, band):
        d = Cflat[:, cidx]
        dg = wd * d + np.minimum(np.minimum(DG[:, a_src], V[:, a_src]), H[:, a_src])
        if p05:
            vv = wv * d + lam + DG[:, b_src]
            hh = wh * d + lam + DG[:, c_src]
        else:
            vv = wv * d + lam + np.minimum(DG[:, b_src], H[:, b_src])
            hh = wh * d + lam + np.minimum(DG[:, c_src], V[:, c_src])
        DG[:, cell] = dg
        V[:, cell] = vv
        H[:, cell] = hh
    end = P * stride + P
    return np.minimum(np.minimum(DG[:, end], V[:, end]), H[:, end])


def inf_dtype(C):
    return np.float32(1e12) if C.dtype.kind == 'f' else np.int32(INF_I)


def fast_dtw(C, spec, P):
    if spec.get('soft_gamma') is not None or spec.get('band') == 'itakura':
        return r3.dtw_scores(C, spec, P)
    slope = spec.get('slope_p1')
    esc = int(spec.get('endpoint_slack', 0) or 0)
    if C.dtype.kind == 'f' or esc > 0:
        C = C.astype(np.float32)
        inf = np.float32(1e12)
    else:
        C = C.astype(np.int32)
        inf = np.int32(INF_I)
    if slope:
        return _fast_dtw_slope(C, spec, P, p05=(slope == 'p05' or slope == 0.5))
    wd, wv, wh = r3.WEIGHTS[spec['weights']]
    lam = spec.get('dur_pen', 0) or 0
    band = spec.get('band', 4)
    M = C.shape[0]
    stride = P + 1
    D = np.full((M, stride * stride), inf, dtype=C.dtype)
    D[:, 0] = 0
    pen = spec.get('endpoint_pen', 0.0) or 0.0
    if esc > 0:
        for i in range(1, min(esc, P) + 1):
            D[:, i * stride] = pen * i
    Cflat = C.reshape(M, P * P)
    for cell, a_src, b_src, c_src, cidx in _diags(P, band):
        d = Cflat[:, cidx]
        a = D[:, a_src] + wd * d
        b = D[:, b_src] + wv * d + lam
        c = D[:, c_src] + wh * d + lam
        D[:, cell] = np.minimum(np.minimum(a, b), c)
    res = D[:, P * stride + P].copy()
    if esc > 0:
        for i in range(max(1, P - esc), P):
            cand = D[:, i * stride + P] + pen * (P - i)
            np.minimum(res, cand, out=res)
    return res


def feat_cost(q, refs, dist='l2', huber_delta=1.0, qnorm=None, rnorm=None):
    """q (P,D) float32, refs (M,P,D) float32 -> (M,P,P) float32 cost."""
    q = q.astype(np.float32, copy=False)
    refs = refs.astype(np.float32, copy=False)
    M, P, D = refs.shape
    Pq = q.shape[0]
    if dist == 'l2':
        qn = qnorm if qnorm is not None else np.einsum('ik,ik->i', q, q)
        rn = rnorm if rnorm is not None else np.einsum('mjk,mjk->mj', refs, refs)
        dot = np.matmul(refs.reshape(-1, D), q.T).reshape(M, P, Pq).transpose(0, 2, 1)
        C = qn[None, :, None] + rn[:, None, :] - 2.0 * dot
        np.maximum(C, 0.0, out=C)
        return C.astype(np.float32)
    if dist == 'cosine':
        qn = np.sqrt(np.einsum('ik,ik->i', q, q)) + 1e-8
        rn = np.sqrt(np.einsum('mjk,mjk->mj', refs, refs)) + 1e-8
        qq = q / qn[:, None]
        rr = refs / rn[:, :, None]
        dot = np.matmul(rr.reshape(-1, D), qq.T).reshape(M, P, Pq).transpose(0, 2, 1)
        C = (1.0 - dot).astype(np.float32)
        np.clip(C, 0.0, 2.0, out=C)
        return C
    if dist in ('l1', 'huber'):
        C = np.zeros((M, Pq, P), dtype=np.float32)
        delta = float(huber_delta)
        for d in range(D):
            diff = np.abs(q[:, d][None, :, None] - refs[:, :, d][:, None, :])
            if dist == 'l1':
                C += diff
            else:
                small = 0.5 * diff * diff
                large = delta * (diff - 0.5 * delta)
                C += np.where(diff <= delta, small, large).astype(np.float32)
        return C.astype(np.float32)
    raise ValueError(dist)


def discrete_cost(kind, q_codes, ref_codes_sel):
    return r3._discrete_cost(kind, q_codes, ref_codes_sel)


def add_hybrid(C, spec, q_codes, ref_codes):
    beta = spec.get('hyb_setrank', 0.0) or 0.0
    if beta > 0:
        return C + np.float32(beta) * _setrank_fast(q_codes, ref_codes, 2.0)
    return C


_SETRANK_B = {}


def _setrank_fast(q_codes, rsel_codes, alpha=2.0):
    """Vectorised exact round-3 setrank frame cost: alpha*(5-overlap)+sum shared |rank diff|.

    Frame feature = [one-hot rank per band (8*5=40), band presence (8)]; the quadratic
    form uses block-diag(kron(I8, |a-c|), -alpha*I8) + constant 5*alpha."""
    tr = r3._tables()
    rp_q = tr['rp'][q_codes]
    rp_r = tr['rp'][rsel_codes]
    levels = np.arange(5, dtype=np.int8)
    q_oh = (rp_q[..., None] == levels).astype(np.float32).reshape(-1, 40)
    r_oh = (rp_r[..., None] == levels).astype(np.float32).reshape(-1, 40)
    q_pr = (rp_q < 5).astype(np.float32)
    r_pr = (rp_r < 5).astype(np.float32).reshape(-1, 8)
    q = np.concatenate([q_oh, q_pr], axis=1)                     # (P,48)
    r = np.concatenate([r_oh, r_pr], axis=1)                     # (M*P,48)
    key = float(alpha)
    if key not in _SETRANK_B:
        W = np.abs(np.arange(5)[:, None] - np.arange(5)[None, :]).astype(np.float32)
        B = np.zeros((48, 48), dtype=np.float32)
        B[:40, :40] = np.kron(np.eye(8, dtype=np.float32), W)
        B[40:, 40:] = -np.float32(alpha) * np.eye(8, dtype=np.float32)
        _SETRANK_B[key] = B
    B = _SETRANK_B[key]
    qB = q @ B
    M = rp_r.shape[0]
    P = len(q_codes)
    dot = np.matmul(qB, r.T).reshape(P, M, P).transpose(1, 0, 2)
    return (np.float32(5.0 * alpha) + dot).astype(np.float32)


def build_cost(spec, q_codes, q_feat, ref_codes_sel, ref_feat_sel, ref_norm_sel=None, q_norm=None):
    if spec['cost'] == 'feat':
        C = feat_cost(q_feat, ref_feat_sel, spec.get('dist', 'l2'),
                      spec.get('huber_delta', 1.0), q_norm, ref_norm_sel)
        beta = spec.get('hyb_setrank', 0.0) or 0.0
        if beta > 0:
            dc = _setrank_fast(q_codes, ref_codes_sel, 2.0)
            C = C + np.float32(beta) * dc
        return C
    return r3._discrete_cost(spec['cost'], q_codes, ref_codes_sel)


def _time_profile(name, P):
    i = np.arange(P, dtype=np.float32)
    tau = P / 6.0
    if name == 'onset':
        w = 1.0 + 1.5 * np.exp(-i / tau)
    elif name == 'coda':
        w = 1.0 + 1.5 * np.exp(-(P - 1 - i) / tau)
    elif name in ('u', 'edge'):
        w = 1.0 + 1.5 * (np.exp(-i / tau) + np.exp(-(P - 1 - i) / tau))
    elif name == 'u_strong':
        w = 1.0 + 2.5 * (np.exp(-i / tau) + np.exp(-(P - 1 - i) / tau))
    elif name == 'u_wide':
        tw = P / 4.0
        w = 1.0 + 1.5 * (np.exp(-i / tw) + np.exp(-(P - 1 - i) / tw))
    elif name == 'middle':
        w = 1.0 + 1.5 * np.sin(np.pi * (i + 0.5) / P) ** 2
    else:
        raise ValueError(name)
    return w.astype(np.float32)


# --------------------------------------------------------------------------
# G1 state (round-3 state + equivalence classes + shortlist class inverse)
# --------------------------------------------------------------------------
ST = None


def _attach_g1(st):
    global ST
    ST = st


def init_g1(sdk, limit=None, workers=4):
    st = r3.init_state(sdk, limit=limit, workers=workers)
    for mode in (0, 1):
        m = st['modes'][mode]
        groups = {}
        label_class = np.empty(m['n_labels'], dtype=np.int32)
        sizes = []
        pref = []
        for idx, codes in enumerate(m['g_codes']):
            key = tuple(codes)
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
                pref.append(idx)
            label_class[idx] = cid
            sizes[cid] += 1
        m['label_class'] = label_class
        m['class_sizes'] = np.array(sizes, dtype=np.int32)
        m['class_pref'] = np.array(pref, dtype=np.int32)
        m['n_classes'] = len(sizes)
        invs = []
        for s in m['sel']:
            _, inv = np.unique(label_class[s], return_inverse=True)
            invs.append(inv.astype(np.int16))
        m['sel_cls_inv'] = invs
    return st


def _g1_gallery_refs(mode, spec):
    """Per-worker single-entry gallery cache for G1 state."""
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    rmode = spec.get('resample', 'linear') if spec.get('resample_apply', 'both') == 'both' else 'linear'
    key = (mode, P, feat, aux, aux_w, dist, rmode)
    cache = _G1_CACHE
    if cache.get('key') != key:
        if rmode == 'linear':
            codes = np.array([r3._resample(c, P) for c in ST['modes'][mode]['g_codes']], dtype=np.uint16)
        else:
            codes = np.array([resample_codes(c, P, rmode) for c in ST['modes'][mode]['g_codes']],
                             dtype=np.uint16)
        if feat is None:
            refs = codes
            norms = None
        else:
            refs = feat_from_codes(codes, feat, aux, aux_w)
            if dist == 'l2':
                norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32)
            else:
                norms = None
        cache.clear()
        cache.update({'key': key, 'codes': codes, 'refs': refs, 'norms': norms})
    return cache


_G1_CACHE = {}


def _eval_g1_chunk(task):
    spec, mode, idxs = task
    P = spec.get('points', 24)
    st = ST['modes'][mode]
    sel_list = st['sel']
    q_truth = st['q_truth']
    q_rate = st['q_rate']
    label_class = st['label_class']
    sel_inv_list = st['sel_cls_inv']
    gal = _g1_gallery_refs(mode, spec)
    refs = gal['refs']
    norms = gal['norms']
    codes_gal = gal['codes']
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    wdtw = r3._wdtw_weights(spec['wdtw_g'], P) if spec.get('wdtw_g') else None
    tw = _time_profile(spec['time_w'], P) if spec.get('time_w') else None
    bmr = spec.get('band_by_mode_rate')
    n = len(idxs)
    rec_o = np.zeros(n, dtype=bool)
    le_s_o = np.full(n, INF_I, dtype=np.int32)
    le_e_o = np.full(n, INF_I, dtype=np.int32)
    ts_o = np.zeros(n, dtype=np.float64)
    bs_o = np.zeros(n, dtype=np.float64)
    best_o = np.full(n, -1, dtype=np.int32)
    tsum = 0.0
    for k, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        t0 = time.perf_counter()
        q_codes = resample_codes(st['q_codes'][i], P, spec.get('resample', 'linear') or 'linear')
        if feat is None:
            q_feat = q_norm = None
            ref_feat_sel = ref_norm_sel = None
        else:
            q_feat = feat_from_codes(q_codes, feat, aux, aux_w)
            q_norm = np.einsum('ik,ik->i', q_feat, q_feat).astype(np.float32) if dist == 'l2' else None
            ref_feat_sel = refs[sel]
            ref_norm_sel = norms[sel] if norms is not None else None
        C = build_cost(spec, q_codes, q_feat, codes_gal[sel], ref_feat_sel, ref_norm_sel, q_norm)
        if wdtw is not None:
            C = (C.astype(np.float32) * wdtw[None, :, :]).astype(np.float32)
        if tw is not None:
            C = (C.astype(np.float32) * tw[None, :, None]).astype(np.float32)
        sp = spec
        if bmr is not None:
            sp = dict(spec)
            sp['band'] = bmr[str(mode)][str(int(q_rate[i]))]
        scores = fast_dtw(C, sp, P)
        tsum += time.perf_counter() - t0
        pos = int(np.searchsorted(sel, truth))
        rec = pos < len(sel) and int(sel[pos]) == truth
        rec_o[k] = rec
        if not rec:
            continue
        sc64 = scores.astype(np.float64)
        ts = float(sc64[pos])
        ts_o[k] = ts
        le_s = int((sc64 <= ts).sum())
        le_s_o[k] = le_s
        inv = sel_inv_list[i]
        ncl = int(inv.max()) + 1 if len(inv) else 0
        cmin = np.full(ncl, np.inf, dtype=np.float64)
        np.minimum.at(cmin, inv, sc64)
        tcl = int(inv[pos])
        le_e_o[k] = int((cmin <= cmin[tcl]).sum())
        bp = int(np.argmin(sc64))
        best_o[k] = int(sel[bp])
        bs_o[k] = float(sc64[bp])
    return {'mode': mode, 'idxs': idxs, 'rec': rec_o, 'le_s': le_s_o, 'le_e': le_e_o,
            'ts': ts_o, 'bs': bs_o, 'best': best_o, 'ms_sum': tsum * 1000.0, 'count': n}


def _run_g1_variant(spec, modes=(0, 1), workers=4, chunk=256):
    import multiprocessing as mp
    tasks = []
    for mode in modes:
        n = ST['modes'][mode]['shortlist_queries']
        for a in range(0, n, chunk):
            tasks.append((spec, mode, list(range(a, min(n, a + chunk)))))
    pool = mp.Pool(processes=workers)
    try:
        res = pool.map(_eval_g1_chunk, tasks)
    finally:
        pool.close()
        pool.join()
    agg = {}
    for mode in modes:
        n = ST['modes'][mode]['shortlist_queries']
        d = {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
             'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n), 'bs': np.zeros(n),
             'best': np.full(n, -1, np.int32)}
        ms = 0.0
        cnt = 0
        for r in res:
            if r['mode'] != mode:
                continue
            ix = r['idxs']
            for k in ('rec', 'le_s', 'le_e', 'ts', 'bs', 'best'):
                d[k][ix] = r[k]
            ms += r['ms_sum']
            cnt += r['count']
        d['ms_mean'] = ms / max(cnt, 1)
        agg[mode] = d
    return agg


def _summarize_g1(agg, spec, name, query_mask=None):
    tot = defaultdict(int)
    bym = {}
    byr = {}
    ms = []
    for mode, d in sorted(agg.items()):
        n = len(d['le_s'])
        mask = np.ones(n, bool) if query_mask is None else query_mask[mode]
        rec = d['rec']
        le_s = d['le_s']
        le_e = d['le_e']
        rn = int(mask.sum())
        rrec = int((rec & mask).sum())
        t1s = int(((le_s == 1) & rec & mask).sum())
        t5s = int(((le_s <= 5) & rec & mask).sum())
        t1e = int(((le_e == 1) & rec & mask).sum())
        t5e = int(((le_e <= 5) & rec & mask).sum())
        ties = int(((le_s > 1) & rec & mask & (d['ts'] <= d['bs'] + 1e-9)).sum())
        for k, v in (('queries', rn), ('rec', rrec), ('t1s', t1s), ('t5s', t5s),
                     ('t1e', t1e), ('t5e', t5e), ('ties', ties)):
            tot[k] += v
        bym[MODES[mode]] = {
            'queries': rn, 'recall': rrec, 'recall_pct': _pct(rrec, rn),
            'top1_strict': t1s, 'top1_strict_pct': _pct(t1s, rn),
            'top5_strict': t5s, 'top5_strict_pct': _pct(t5s, rn),
            'top1_equiv': t1e, 'top1_equiv_pct': _pct(t1e, rn),
            'top5_equiv': t5e, 'top5_equiv_pct': _pct(t5e, rn), 'ties': ties}
        rates = ST['modes'][mode]['q_rate']
        for r_idx in sorted(set(int(x) for x in rates)):
            m2 = (rates == r_idx) & mask
            rn2 = int(m2.sum())
            if rn2 == 0:
                continue
            b = byr.setdefault(RATES[r_idx], defaultdict(int))
            b['queries'] += rn2
            b['rec'] += int((rec & m2).sum())
            b['t1s'] += int(((le_s == 1) & rec & m2).sum())
            b['t5s'] += int(((le_s <= 5) & rec & m2).sum())
            b['t1e'] += int(((le_e == 1) & rec & m2).sum())
            b['t5e'] += int(((le_e <= 5) & rec & m2).sum())
        ms.append(d['ms_mean'])
    q = tot['queries']
    out = {
        'variant': name, 'family': spec.get('family'), 'paper': spec.get('paper'),
        'desc': spec.get('desc'),
        'spec': {k: v for k, v in spec.items() if k not in ('family', 'paper', 'desc')},
        'queries': q,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': _pct(tot['rec'], q),
        'top1_strict': tot['t1s'], 'top1_strict_pct': _pct(tot['t1s'], q),
        'top5_strict': tot['t5s'], 'top5_strict_pct': _pct(tot['t5s'], q),
        'top1_equiv': tot['t1e'], 'top1_equiv_pct': _pct(tot['t1e'], q),
        'top5_equiv': tot['t5e'], 'top5_equiv_pct': _pct(tot['t5e'], q),
        'top1_tie_errors': tot['ties'],
        'by_mode': bym,
        'by_rate': {r: {'queries': v['queries'], 'recall': v['rec'],
                        'recall_pct': _pct(v['rec'], v['queries']),
                        'top1_strict_pct': _pct(v['t1s'], v['queries']),
                        'top5_strict_pct': _pct(v['t5s'], v['queries']),
                        'top1_equiv_pct': _pct(v['t1e'], v['queries']),
                        'top5_equiv_pct': _pct(v['t5e'], v['queries'])}
                    for r, v in sorted(byr.items(), key=lambda kv: float(kv[0]))},
        'latency_ms_per_query_host': {'fine_mean': round(float(sum(ms) / len(ms)), 3),
                                      'note': LATENCY_NOTE},
    }
    return out


def _eq_class_stats(modes=(0, 1)):
    out = {}
    for mode in modes:
        m = ST['modes'][mode]
        sizes = m['class_sizes']
        multi = sizes[sizes > 1]
        n_labels_multi = int(multi.sum())
        m_sel = m['sel']
        # queries whose truth class size > 1
        qc = m['label_class'][m['q_truth']]
        qsz = sizes[qc]
        out[MODES[mode]] = {
            'labels': int(m['n_labels']), 'classes': int(m['n_classes']),
            'multi_groups': int(len(multi)),
            'labels_in_multi': n_labels_multi,
            'labels_in_multi_pct': _pct(n_labels_multi, int(m['n_labels'])),
            'max_class_size': int(sizes.max()),
            'queries_in_multi_class': int((qsz > 1).sum()),
            'queries_in_multi_class_pct': _pct(int((qsz > 1).sum()), int(len(qsz))),
        }
    return out


def part_a(sdk, out_path, only=None, limit=None, workers=4, append=False):
    _need_numpy()
    st = init_g1(sdk, limit=limit, workers=workers)
    _attach_g1(st)
    names = [n for n in FAMILY_A4 if not only or n in only]
    res = {'schema': 'rank15-round4-partA-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'shortlist': {'rule': 'hamm32 top-96 labels, ties included, cap 192 (round-2 rule)'},
           'equivalence_classes': _eq_class_stats(),
           'definition': ('equiv classes = labels whose rate-1 gallery code sequence is bit-identical, per mode; '
                          'equiv top-1/top-5 count distinct classes at or below the truth class score '
                          '(class score = min member score).'),
           'variants': {}}
    if append and out_path.exists():
        prev = json.loads(out_path.read_text())
        res['variants'].update(prev.get('variants', {}))
    nq = sum(st['modes'][m]['shortlist_queries'] for m in (0, 1))
    nr = sum(st['modes'][m]['shortlist_contains_truth'] for m in (0, 1))
    res['shortlist'].update({'queries': nq, 'shortlist_contains_truth': nr,
                             'shortlist_recall_pct': _pct(nr, nq)})
    for nm in names:
        spec = variants()[nm]
        t0 = time.time()
        agg = _run_g1_variant(spec, workers=workers)
        summ = _summarize_g1(agg, spec, nm)
        res['variants'][nm] = summ
        print(f'{nm}: recall {summ["shortlist_recall_pct"]}% '
              f'strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
              f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
              f'ms {summ["latency_ms_per_query_host"]["fine_mean"]} wall {time.time() - t0:.1f}s', flush=True)
        r2._write(out_path, res)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# template state (G{1,2}, G{1,2,4}) + template evaluator with strict & equiv
# --------------------------------------------------------------------------
TST = None


def _attach_template(st):
    global TST
    TST = st


def _augment_template(st):
    for mode in (0, 1):
        m = st['modes'][mode]
        obs_label = m['obs_label']
        obs_col = m['obs_col']
        labels = m['labels']
        n_labels = m['n_labels']
        gr = st['gallery_rates']
        col1 = gr.index('1')
        # rate-1 code of each label
        rate1 = {}
        for oi in range(len(obs_label)):
            if int(obs_col[oi]) == col1:
                rate1[int(obs_label[oi])] = tuple(m['obs_codes'][oi])
        groups = {}
        label_class = np.empty(n_labels, dtype=np.int32)
        sizes = []
        pref = []
        for idx in range(n_labels):
            key = rate1[idx]
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
                pref.append(idx)
            label_class[idx] = cid
            sizes[cid] += 1
        m['label_class'] = label_class
        m['class_sizes'] = np.array(sizes, dtype=np.int32)
        m['class_pref'] = np.array(pref, dtype=np.int32)
        # precompute observation lists per query
        obs_by_label = [[] for _ in range(n_labels)]
        for oi, lab in enumerate(obs_label):
            obs_by_label[int(lab)].append(oi)
        q_obs_idx = []
        q_obs_pos = []
        q_obs_col = []
        sel_inv = []
        for i in range(m['shortlist_queries']):
            sel = m['sel'][i]
            idxs = []
            pos = []
            for p, lab in enumerate(sel):
                lst = obs_by_label[int(lab)]
                idxs.extend(lst)
                pos.extend([p] * len(lst))
            idxs = np.array(idxs, dtype=np.int32)
            q_obs_idx.append(idxs)
            q_obs_pos.append(np.array(pos, dtype=np.int32))
            q_obs_col.append(obs_col[idxs].astype(np.int16))
            _, inv = np.unique(label_class[sel], return_inverse=True)
            sel_inv.append(inv.astype(np.int16))
        m['q_obs_idx'] = q_obs_idx
        m['q_obs_pos'] = q_obs_pos
        m['q_obs_col'] = q_obs_col
        m['sel_cls_inv'] = sel_inv
    return st


_TPL_CACHE = {}


def _tpl_refs(mode, spec):
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    rmode = spec.get('resample', 'linear') if spec.get('resample_apply', 'both') == 'both' else 'linear'
    key = (mode, P, feat, aux, aux_w, dist, rmode)
    if _TPL_CACHE.get('key') != key:
        st = TST['modes'][mode]
        if rmode == 'linear':
            codes = np.array([r3._resample(c, P) for c in st['obs_codes']], dtype=np.uint16)
        else:
            codes = np.array([resample_codes(c, P, rmode) for c in st['obs_codes']], dtype=np.uint16)
        if feat is None:
            refs, norms = codes, None
        else:
            refs = feat_from_codes(codes, feat, aux, aux_w)
            norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32) if dist == 'l2' else None
        _TPL_CACHE.clear()
        _TPL_CACHE.update({'key': key, 'codes': codes, 'refs': refs, 'norms': norms})
    return _TPL_CACHE


def _parse_agg_name(a):
    if a.startswith('softmin_tau'):
        return ('softmin', float(a.split('tau')[1]))
    if a.startswith('vote_T'):
        return ('vote', float(a.split('T')[1]))
    return (a, None)


def _agg_values(S, agg_names):
    out = {}
    for a in agg_names:
        kind, par = _parse_agg_name(a)
        if kind == 'min':
            out[a] = S.min(axis=1)
        elif kind == 'mean':
            fin = np.isfinite(S)
            cnt = fin.sum(axis=1)
            out[a] = np.where(cnt > 0, np.where(fin, S, 0.0).sum(axis=1) / np.maximum(cnt, 1), np.inf)
        elif kind == 'top2mean':
            Ss = np.sort(S, axis=1)
            cnt = np.isfinite(S).sum(axis=1)
            out[a] = np.where(cnt >= 2, (Ss[:, 0] + Ss[:, 1]) / 2.0, Ss[:, 0])
        elif kind == 'softmin':
            tau = par
            m = S.min(axis=1)
            with np.errstate(invalid='ignore'):
                out[a] = m - tau * np.log(np.exp((m[:, None] - S) / tau).sum(axis=1))
        elif kind == 'vote':
            T = par
            ns, ncol = S.shape
            vote = np.zeros(ns, dtype=np.float64)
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
            out[a] = -vote
        else:
            raise ValueError(a)
    return out


def _eval_tpl_chunk(task):
    spec, mode, idxs, agg_names = task
    P = spec.get('points', 24)
    st = TST['modes'][mode]
    rec = _tpl_refs(mode, spec)
    refs = rec['refs']
    norms = rec['norms']
    codes_all = rec['codes']
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    wdtw = r3._wdtw_weights(spec['wdtw_g'], P) if spec.get('wdtw_g') else None
    tw = _time_profile(spec['time_w'], P) if spec.get('time_w') else None
    ncol = len(TST['gallery_rates'])
    label_class = st['label_class']
    sel_inv_list = st['sel_cls_inv']
    q_truth = st['q_truth']
    sel_list = st['sel']
    q_obs_idx = st['q_obs_idx']
    q_obs_pos = st['q_obs_pos']
    q_obs_col = st['q_obs_col']
    n = len(idxs)
    out = {a: {'le_s': np.full(n, INF_I, np.int32), 'le_e': np.full(n, INF_I, np.int32),
               'ts': np.zeros(n), 'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)}
           for a in agg_names}
    rec_o = np.zeros(n, dtype=bool)
    tsum = 0.0
    for k, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        obs_idx = q_obs_idx[i]
        obs_pos = q_obs_pos[i]
        obs_col = q_obs_col[i]
        ns = len(sel)
        t0 = time.perf_counter()
        q_codes = resample_codes(st['q_codes'][i], P, spec.get('resample', 'linear') or 'linear')
        if feat is None:
            q_feat = q_norm = None
            rfeat = rnrm = None
        else:
            q_feat = feat_from_codes(q_codes, feat, aux, aux_w)
            q_norm = np.einsum('ik,ik->i', q_feat, q_feat).astype(np.float32) if dist == 'l2' else None
            rfeat = refs[obs_idx]
            rnrm = norms[obs_idx] if norms is not None else None
        C = build_cost(spec, q_codes, q_feat, codes_all[obs_idx], rfeat, rnrm, q_norm)
        if wdtw is not None:
            C = (C.astype(np.float32) * wdtw[None, :, :]).astype(np.float32)
        if tw is not None:
            C = (C.astype(np.float32) * tw[None, :, None]).astype(np.float32)
        scores = fast_dtw(C, spec, P)
        tsum += time.perf_counter() - t0
        pos_t = int(np.searchsorted(sel, truth))
        r = pos_t < len(sel) and int(sel[pos_t]) == truth
        rec_o[k] = r
        if not r:
            continue
        S = np.full((ns, ncol), np.inf, dtype=np.float64)
        S[obs_pos, obs_col] = scores.astype(np.float64)
        vals = _agg_values(S, agg_names)
        inv = sel_inv_list[i]
        ncl = int(inv.max()) + 1 if len(inv) else 0
        tcl = int(inv[pos_t])
        for a in agg_names:
            v = vals[a]
            tv = float(v[pos_t])
            o = out[a]
            o['ts'][k] = tv
            o['le_s'][k] = int((v <= tv).sum())
            cmin = np.full(ncl, np.inf, dtype=np.float64)
            np.minimum.at(cmin, inv, v)
            o['le_e'][k] = int((cmin <= cmin[tcl]).sum())
            bp = int(np.argmin(v))
            o['best'][k] = int(sel[bp])
            o['bs'][k] = float(v[bp])
    chunk = {'mode': mode, 'idxs': idxs, 'rec': rec_o, 'ms_sum': tsum * 1000.0, 'count': n}
    for a in agg_names:
        chunk[a] = out[a]
    return chunk


def _run_template_spec(st, spec, agg_names, workers=4, chunk=256):
    import multiprocessing as mp
    _attach_template(st)
    tasks = []
    for mode in (0, 1):
        n = st['modes'][mode]['shortlist_queries']
        for a in range(0, n, chunk):
            tasks.append((spec, mode, list(range(a, min(n, a + chunk))), list(agg_names)))
    pool = mp.Pool(processes=workers)
    try:
        res = pool.map(_eval_tpl_chunk, tasks)
    finally:
        pool.close()
        pool.join()
    agg_out = {}
    for a in agg_names:
        per_mode = {}
        ms = []
        for mode in (0, 1):
            n = st['modes'][mode]['shortlist_queries']
            d = {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
                 'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n),
                 'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)}
            msum = 0.0
            cnt = 0
            for r in res:
                if r['mode'] != mode:
                    continue
                ix = r['idxs']
                d['rec'][ix] = r['rec']
                for kk in ('le_s', 'le_e', 'ts', 'bs', 'best'):
                    d[kk][ix] = r[a][kk]
                msum += r['ms_sum']
                cnt += r['count']
            d['ms_mean'] = msum / max(cnt, 1)
            per_mode[mode] = d
            ms.append(d['ms_mean'])
        agg_out[a] = (per_mode, sum(ms) / len(ms))
    return agg_out


def _summarize_template(per_mode, ms_mean, name, gallery_rates, query_rates, spec_desc):
    tot = defaultdict(int)
    bym = {}
    byr = {}
    for mode, d in sorted(per_mode.items()):
        n = len(d['le_s'])
        rec = d['rec']
        le_s = d['le_s']
        le_e = d['le_e']
        rrec = int(rec.sum())
        t1s = int(((le_s == 1) & rec).sum())
        t5s = int(((le_s <= 5) & rec).sum())
        t1e = int(((le_e == 1) & rec).sum())
        t5e = int(((le_e <= 5) & rec).sum())
        for k, v in (('queries', n), ('rec', rrec), ('t1s', t1s), ('t5s', t5s),
                     ('t1e', t1e), ('t5e', t5e)):
            tot[k] += v
        bym[MODES[mode]] = {
            'queries': n, 'recall': rrec, 'recall_pct': _pct(rrec, n),
            'top1_strict': t1s, 'top1_strict_pct': _pct(t1s, n),
            'top5_strict': t5s, 'top5_strict_pct': _pct(t5s, n),
            'top1_equiv': t1e, 'top1_equiv_pct': _pct(t1e, n),
            'top5_equiv': t5e, 'top5_equiv_pct': _pct(t5e, n)}
        rates = TST['modes'][mode]['q_rate']
        for r_idx in sorted(set(int(x) for x in rates)):
            m2 = rates == r_idx
            rn2 = int(m2.sum())
            if rn2 == 0:
                continue
            b = byr.setdefault(RATES[r_idx], defaultdict(int))
            b['queries'] += rn2
            b['rec'] += int((rec & m2).sum())
            b['t1s'] += int(((le_s == 1) & rec & m2).sum())
            b['t5s'] += int(((le_s <= 5) & rec & m2).sum())
            b['t1e'] += int(((le_e == 1) & rec & m2).sum())
            b['t5e'] += int(((le_e <= 5) & rec & m2).sum())
    q = tot['queries']
    return {
        'config': name, 'gallery_rates': list(gallery_rates), 'query_rates': list(query_rates),
        'fine_spec': spec_desc, 'queries': q,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': _pct(tot['rec'], q),
        'top1_strict': tot['t1s'], 'top1_strict_pct': _pct(tot['t1s'], q),
        'top5_strict': tot['t5s'], 'top5_strict_pct': _pct(tot['t5s'], q),
        'top1_equiv': tot['t1e'], 'top1_equiv_pct': _pct(tot['t1e'], q),
        'top5_equiv': tot['t5e'], 'top5_equiv_pct': _pct(tot['t5e'], q),
        'by_mode': bym,
        'by_rate': {r: {'queries': v['queries'], 'recall': v['rec'],
                        'recall_pct': _pct(v['rec'], v['queries']),
                        'top1_strict_pct': _pct(v['t1s'], v['queries']),
                        'top5_strict_pct': _pct(v['t5s'], v['queries']),
                        'top1_equiv_pct': _pct(v['t1e'], v['queries']),
                        'top5_equiv_pct': _pct(v['t5e'], v['queries'])}
                    for r, v in sorted(byr.items(), key=lambda kv: float(kv[0]))},
        'latency_ms_per_query_host': {'fine_mean': round(float(ms_mean), 3), 'note': LATENCY_NOTE},
    }


def part_b(sdk, out_path, variant=None, aggs=None, limit=None, workers=4, include_ref=True):
    _need_numpy()
    combine = r2.load_combined(sdk)
    aggs = aggs or ['min', 'mean', 'top2mean'] + [f'softmin_tau{t}' for t in TAUS_TEMPLATE]
    res = {'schema': 'rank15-round4-partB-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'definition': ('template galleries G{1,2} (rates 1,2; queries 1.5/3/4) and G{1,2,4} '
                          '(rates 1,2,4; queries 1.5/3); same round-2 shortlist; strict AND '
                          'equiv-class top-1/top-5 for multi-template aggregations.'),
           'configs': {}}
    specs = []
    if include_ref:
        specs.append(('base_dtw24_b4', variants()['base_dtw24_b4']))
    if variant and variant not in [s[0] for s in specs]:
        specs.append((variant, variants()[variant]))
    elif variant is None:
        specs.append(('r3_best_cmvn48_b8', variants()['r3_best_cmvn48_b8']))
    for gid, gr, qr in (('G12', ('1', '2'), ('1.5', '3', '4')),
                        ('G124', ('1', '2', '4'), ('1.5', '3'))):
        st = r3._build_template_state(combine, gr, qr, limit=limit)
        _augment_template(st)
        for nm, spec in specs:
            t0 = time.time()
            agg_out = _run_template_spec(st, spec, aggs, workers=workers)
            for a in aggs:
                per_mode, ms = agg_out[a]
                key = f'{gid}_{nm}_{a}'
                summ = _summarize_template(per_mode, ms, key, gr, qr,
                                           f'{nm} + {a}')
                summ['variant'] = nm
                summ['aggregation'] = a
                res['configs'][key] = summ
                print(f'{key}: q {summ["queries"]} recall {summ["shortlist_recall_pct"]} '
                      f'strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
                      f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
                      f'ms {summ["latency_ms_per_query_host"]["fine_mean"]}', flush=True)
            r2._write(out_path, res)
            print(f'  ({gid} {nm} wall {time.time() - t0:.1f}s)', flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# two-stage cascade (cheap stage-1 top-M -> best fine stage-2)
# --------------------------------------------------------------------------
def _stage1_spec(kind):
    if kind == 'coarse32':
        return {'kind': 'coarse32'}
    if kind == 'dtw24_b3':
        return _V(cost='pc', feat=None, points=24, band=3, family='CASC1',
                  desc='stage-1 popcount DTW 24pt band3')
    if kind == 'dtw24_b4':
        return _V(cost='pc', feat=None, points=24, band=4, family='CASC1',
                  desc='stage-1 popcount DTW 24pt band4')
    if kind == 'res24_cmvn_b4':
        return _V(feat='rankprof_cmvn', points=24, band=4, family='CASC1',
                  desc='stage-1 CMVN rank profile 24pt band4 L2')
    if kind == 'field24_b4':
        return _V(cost='field', feat=None, points=24, band=4, family='CASC1',
                  desc='stage-1 band-field mismatch 24pt band4')
    raise ValueError(kind)


_CASC_CACHE = {}


def _casc_refs(mode, spec):
    if spec.get('kind') == 'coarse32':
        key = (mode, 'coarse32')
        if key not in _CASC_CACHE:
            g = ST['modes'][mode]['g_codes']
            g32 = np.array([r3._resample(c, 32) for c in g], dtype=np.uint16)
            _CASC_CACHE[key] = g32
        return _CASC_CACHE[key]
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    key = (mode, 'spec', P, feat, aux, aux_w, dist)
    if key not in _CASC_CACHE:
        codes = np.array([r3._resample(c, P) for c in ST['modes'][mode]['g_codes']], dtype=np.uint16)
        if feat is None:
            refs, norms = codes, None
        else:
            refs = feat_from_codes(codes, feat, aux, aux_w)
            norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32) if dist == 'l2' else None
        _CASC_CACHE[key] = (codes, refs, norms)
    return _CASC_CACHE[key]


def _score_with_spec(q_codes_raw, sel, spec, mode, gal=None):
    """Return scores for labels sel under spec (coarse32 or normal spec)."""
    if spec.get('kind') == 'coarse32':
        g32 = _casc_refs(mode, spec)
        q32 = r3._resample(q_codes_raw, 32)
        tr = r3._tables()
        x = np.bitwise_xor(g32[sel], q32[None, :])
        return tr['pc16'][x].sum(axis=1, dtype=np.int32)
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    if gal is None:
        gal = _casc_refs(mode, spec)
    codes, refs, norms = gal
    q_codes = r3._resample(q_codes_raw, P)
    if feat is None:
        C = r3._discrete_cost(spec['cost'], q_codes, codes[sel])
    else:
        q_feat = feat_from_codes(q_codes, feat, aux, aux_w)
        q_norm = np.einsum('ik,ik->i', q_feat, q_feat).astype(np.float32) if dist == 'l2' else None
        C = feat_cost(q_feat, refs[sel], dist, spec.get('huber_delta', 1.0), q_norm,
                      norms[sel] if norms is not None else None)
        C = add_hybrid(C, spec, q_codes, codes[sel])
    tw = _time_profile(spec['time_w'], P) if spec.get('time_w') else None
    if tw is not None:
        C = (C.astype(np.float32) * tw[None, :, None]).astype(np.float32)
    return fast_dtw(C, spec, P)


def _eval_cascade_chunk(task):
    s1kind, s2spec, mode, idxs, Ms = task
    s1spec = _stage1_spec(s1kind)
    st = ST['modes'][mode]
    sel_list = st['sel']
    q_truth = st['q_truth']
    label_class = st['label_class']
    n = len(idxs)
    out = {M: {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
               'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n),
               'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)}
           for M in Ms}
    ms1 = np.zeros(n, dtype=np.float64)
    ms2 = {M: np.zeros(n, dtype=np.float64) for M in Ms}
    for k, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        pos_t = int(np.searchsorted(sel, truth))
        rec_sel = pos_t < len(sel) and int(sel[pos_t]) == truth
        t0 = time.perf_counter()
        s1 = _score_with_spec(st['q_codes'][i], sel, s1spec, mode)
        ms1[k] = (time.perf_counter() - t0) * 1000.0
        order = np.argsort(s1, kind='stable')
        for M in Ms:
            ch = np.sort(order[:M])
            subs = sel[ch]
            t0 = time.perf_counter()
            sc = _score_with_spec(st['q_codes'][i], subs, s2spec, mode)
            ms2[M][k] = (time.perf_counter() - t0) * 1000.0
            o = out[M]
            pos = int(np.searchsorted(subs, truth))
            rec = rec_sel and pos < len(subs) and int(subs[pos]) == truth
            o['rec'][k] = rec
            if not rec:
                continue
            sc64 = sc.astype(np.float64)
            ts = float(sc64[pos])
            o['ts'][k] = ts
            o['le_s'][k] = int((sc64 <= ts).sum())
            inv = np.unique(label_class[subs], return_inverse=True)[1]
            cmin = np.full(int(inv.max()) + 1, np.inf, dtype=np.float64)
            np.minimum.at(cmin, inv, sc64)
            tcl = int(inv[pos])
            o['le_e'][k] = int((cmin <= cmin[tcl]).sum())
            bp = int(np.argmin(sc64))
            o['best'][k] = int(subs[bp])
            o['bs'][k] = float(sc64[bp])
    chunk = {'mode': mode, 'idxs': idxs, 'ms1': ms1, 'count': n,
             'Ms': Ms, 'res': out, 'ms2': ms2}
    return chunk


def part_cascade(sdk, out_path, variant, stage1_kinds=None, Ms=(8, 12, 16, 24, 32),
                 limit=None, workers=4, full_ref_pct=None):
    _need_numpy()
    import multiprocessing as mp
    st = init_g1(sdk, limit=limit, workers=workers)
    _attach_g1(st)
    s2 = variants()[variant]
    stage1_kinds = stage1_kinds or ['coarse32', 'dtw24_b3', 'res24_cmvn_b4', 'dtw24_b4']
    res = {'schema': 'rank15-round4-partC-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'stage2_variant': variant, 'stage2_spec': s2,
           'Ms': list(Ms),
           'definition': ('stage-1 cheap score over the fixed hamm32 top-96 shortlist labels selects the '
                          'M best labels (score ascending, ties by global label index), stage-2 '
                          f'{variant} DTW reranks those M labels. Latency = measured stage-1 + stage-2 '
                          'CPU ms/query (vectorised round-4 engine); hamm32 shortlist cost excluded '
                          'as in rounds 2-3. Strict & equiv top-1/top-5 over all queries.'),
           'configs': {}}
    for sk in stage1_kinds:
        t0 = time.time()
        tasks = []
        for mode in (0, 1):
            n = st['modes'][mode]['shortlist_queries']
            for a in range(0, n, 256):
                tasks.append((sk, s2, mode, list(range(a, min(n, a + 256))), list(Ms)))
        pool = mp.Pool(processes=workers)
        try:
            chunks = pool.map(_eval_cascade_chunk, tasks)
        finally:
            pool.close()
            pool.join()
        for M in Ms:
            per_mode = {}
            ms_tot = []
            for mode in (0, 1):
                n = st['modes'][mode]['shortlist_queries']
                d = {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
                     'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n),
                     'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)}
                m1 = 0.0
                m2 = 0.0
                cnt = 0
                for ch in chunks:
                    if ch['mode'] != mode:
                        continue
                    ix = ch['idxs']
                    r = ch['res'][M]
                    d['rec'][ix] = r['rec']
                    for kk in ('le_s', 'le_e', 'ts', 'bs', 'best'):
                        d[kk][ix] = r[kk]
                    m1 += float(ch['ms1'].sum())
                    m2 += float(ch['ms2'][M].sum())
                    cnt += ch['count']
                d['ms_mean'] = (m1 + m2) / max(cnt, 1)
                d['ms1_mean'] = m1 / max(cnt, 1)
                d['ms2_mean'] = m2 / max(cnt, 1)
                per_mode[mode] = d
                ms_tot.append(d['ms_mean'])
            # summarize with existing g1 summarizer (needs latency fields)
            spec_dummy = {'family': 'CASCADE', 'paper': f'stage1={sk}; stage2={variant}',
                          'desc': f'M={M}', **{k: v for k, v in s2.items() if k not in ('family', 'paper', 'desc')}}
            summ = _summarize_g1(per_mode, spec_dummy, f'{sk}+{variant}+M{M}')
            summ['stage1'] = sk
            summ['M'] = M
            summ['stage1_ms_mean'] = round(float(sum(d['ms1_mean'] for d in per_mode.values()) / 2), 3)
            summ['stage2_ms_mean'] = round(float(sum(d['ms2_mean'] for d in per_mode.values()) / 2), 3)
            summ['total_ms_mean'] = round(float(sum(ms_tot) / len(ms_tot)), 3)
            key = f'{sk}__M{M}'
            res['configs'][key] = summ
            print(f'{key}: strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
                  f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
                  f'ms1 {summ["stage1_ms_mean"]} ms2 {summ["stage2_ms_mean"]} total {summ["total_ms_mean"]}',
                  flush=True)
        r2._write(out_path, res)
        print(f'stage1 {sk} wall {time.time() - t0:.1f}s', flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# Ratanamahatana-Keogh learned per-(mode,rate) warping band
# --------------------------------------------------------------------------
def _dtw_pair_maxdev(Crow, spec, P):
    """Traceback one pair (P,P cost) with band full; return max |i-j| on path."""
    wd, wv, wh = r3.WEIGHTS[spec['weights']]
    lam = spec.get('dur_pen', 0) or 0
    if Crow.dtype.kind == 'f':
        C = Crow.astype(np.float32)
        inf = np.float32(1e12)
    else:
        C = Crow.astype(np.int32)
        inf = np.int32(INF_I)
    prev = np.full(P + 1, inf, dtype=C.dtype)
    prev[0] = 0
    ptr = np.zeros((P + 1, P + 1), dtype=np.int8)  # 0 diag,1 vertical(prev[j]),2 horizontal(cur[j-1])
    for i in range(1, P + 1):
        cur = np.full(P + 1, inf, dtype=C.dtype)
        for j in range(1, P + 1):
            d = C[i - 1, j - 1]
            a = prev[j - 1] + wd * d
            b = prev[j] + wv * d + lam
            c = cur[j - 1] + wh * d + lam
            if a <= b and a <= c:
                cur[j] = a
                ptr[i, j] = 0
            elif b <= c:
                cur[j] = b
                ptr[i, j] = 1
            else:
                cur[j] = c
                ptr[i, j] = 2
        prev = cur
    i, j = P, P
    md = 0
    while i > 0 or j > 0:
        md = max(md, abs(i - j))
        p = ptr[i, j]
        if p == 0:
            i -= 1
            j -= 1
        elif p == 1:
            i -= 1
        else:
            j -= 1
    return md


def _rk_chunk(task):
    mode, idxs, spec = task
    P = spec.get('points', 48)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    st = ST['modes'][mode]
    gal = _g1_gallery_refs(mode, spec)
    refs = gal['refs']
    norms = gal['norms']
    codes_gal = gal['codes']
    out = []
    for i in idxs:
        truth = int(st['q_truth'][i])
        q_codes = r3._resample(st['q_codes'][i], P)
        if feat is None:
            C = r3._discrete_cost(spec['cost'], q_codes, codes_gal[truth:truth + 1])
        else:
            qf = feat_from_codes(q_codes, feat, aux, aux_w)
            qn = np.einsum('ik,ik->i', qf, qf).astype(np.float32) if dist == 'l2' else None
            C = feat_cost(qf, refs[truth:truth + 1], dist, spec.get('huber_delta', 1.0), qn,
                          norms[truth:truth + 1] if norms is not None else None)
            C = add_hybrid(C, spec, q_codes, codes_gal[truth:truth + 1])
        md = _dtw_pair_maxdev(C[0], spec, P)
        out.append((int(i), int(md), int(st['q_rate'][i])))
    return {'mode': mode, 'rows': out}


def part_rk(sdk, out_path, variant, sample_per=120, limit=None, workers=4):
    _need_numpy()
    import multiprocessing as mp
    st = init_g1(sdk, limit=limit, workers=workers)
    _attach_g1(st)
    spec = variants()[variant]
    # deterministic training sample per (mode, rate): evenly spaced query indices of that rate
    train = {}
    tasks = []
    for mode in (0, 1):
        qr = st['modes'][mode]['q_rate']
        for r in (1, 2, 3, 4):
            ids = np.flatnonzero(qr == r)
            if len(ids) > sample_per:
                pos = np.linspace(0, len(ids) - 1, sample_per).round().astype(int)
                ids = ids[pos]
            train[(mode, r)] = set(int(x) for x in ids)
            tasks.append((mode, [int(x) for x in ids], spec))
    pool = mp.Pool(processes=workers)
    try:
        chunks = pool.map(_rk_chunk, tasks)
    finally:
        pool.close()
        pool.join()
    devs = defaultdict(list)
    for ch in chunks:
        mode = ch['mode']
        for i, md, r in ch['rows']:
            devs[(mode, r)].append(md)
    bands = {}
    dist_stats = {}
    for mode in (0, 1):
        bands[str(mode)] = {}
        for r in (1, 2, 3, 4):
            v = np.array(devs[(mode, r)])
            dist_stats[f'{MODES[mode]}_rate{RATES[r]}'] = {
                'n': int(len(v)), 'maxdev_mean': round(float(v.mean()), 2),
                'p50': int(np.percentile(v, 50)), 'p90': int(np.percentile(v, 90)),
                'p95': int(np.percentile(v, 95)), 'p99': int(np.percentile(v, 99)),
                'max': int(v.max())}
            bands[str(mode)][str(r)] = max(2, int(math.ceil(np.percentile(v, 95))))
    rk_spec = dict(spec)
    rk_spec['band_by_mode_rate'] = bands
    rk_spec['family'] = 'RK'
    rk_spec['paper'] = 'Ratanamahatana & Keogh 2004 learned warping band (per mode x rate, p95 envelope)'
    rk_spec['desc'] = (f'variant {variant} + R-K learned per-(mode,rate) band '
                       f'(p95, train sample {sample_per}/cell)')
    agg = _run_g1_variant(rk_spec, workers=workers)
    mask = {}
    for mode in (0, 1):
        qr = st['modes'][mode]['q_rate']
        m = np.ones(len(qr), dtype=bool)
        for r in (1, 2, 3, 4):
            for i in train[(mode, r)]:
                m[i] = False
        mask[mode] = m
    full_summ = _summarize_g1(agg, rk_spec, f'rk95_{variant}_all')
    held_summ = _summarize_g1(agg, rk_spec, f'rk95_{variant}_heldout', query_mask=mask)
    base_spec = dict(spec)
    base_spec['family'] = 'RK_BASE'
    base_spec['paper'] = 'fixed band baseline on same held-out mask'
    base_spec['desc'] = f'variant {variant} fixed band {spec.get("band")} on held-out mask'
    agg_base = _run_g1_variant(base_spec, workers=workers)
    held_base = _summarize_g1(agg_base, base_spec, f'fixedband_{variant}_heldout', query_mask=mask)
    full_base = _summarize_g1(agg_base, base_spec, f'fixedband_{variant}_all')
    res = {'schema': 'rank15-round4-partRK-v1',
           'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED, 'variant': variant,
           'sample_per_cell': sample_per,
           'band_by_mode_rate': bands, 'maxdev_distribution': dist_stats,
           'rk95_all': full_summ, 'rk95_heldout': held_summ,
           'fixedband_all': full_base, 'fixedband_heldout': held_base,
           'latency_note': LATENCY_NOTE}
    r2._write(out_path, res)
    print('RK bands', bands, flush=True)
    print('RK heldout strict', held_summ['top1_strict_pct'], 'equiv', held_summ['top1_equiv_pct'],
          'base', held_base['top1_strict_pct'], held_base['top1_equiv_pct'], flush=True)
    return res


# --------------------------------------------------------------------------
# public + local observation join prototype (zero-leakage simulation)
# --------------------------------------------------------------------------
LST = None
LOCAL_CACHE = {}


def _init_local_state(sdk, limit=None):
    """Public gallery rate1; simulated local templates from rate1.5 (L1) and
    rate2 (L2); held-out test queries rate3 + rate4 (zero overlap)."""
    _need_numpy()
    combined = r2.load_combined(sdk)
    st = {'modes': {}, 'limit': limit}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = sorted([r for r in rows if r['rate_index'] == 0], key=lambda r: r['codepoint'])
        labels = [r['codepoint'] for r in gal]
        lidx = {cp: i for i, cp in enumerate(labels)}
        g_codes = [r['codes'] for r in gal]
        l1_map = {r['codepoint']: r['codes'] for r in rows if r['rate_index'] == 1}
        l2_map = {r['codepoint']: r['codes'] for r in rows if r['rate_index'] == 2}
        loc1_codes = [l1_map[cp] for cp in labels]
        has2 = np.array([cp in l2_map for cp in labels], dtype=bool)
        loc2_codes = [l2_map[cp] if cp in l2_map else [] for cp in labels]
        qry = [r for r in rows if r['rate_index'] in (3, 4)]
        if limit:
            qry = qry[:limit]
        q_codes = [r['codes'] for r in qry]
        q_truth = np.array([lidx[r['codepoint']] for r in qry], dtype=np.int32)
        q_rate = np.array([r['rate_index'] for r in qry], dtype=np.int8)
        sel, _, ov = r3._shortlist_hamm32(q_codes, g_codes, n_labels=len(labels))
        rec = 0
        for i in range(len(qry)):
            s = sel[i]
            p = int(np.searchsorted(s, int(q_truth[i])))
            if p < len(s) and int(s[p]) == int(q_truth[i]):
                rec += 1
        groups = {}
        label_class = np.empty(len(labels), dtype=np.int32)
        sizes = []
        pref = []
        for idx, codes in enumerate(g_codes):
            key = tuple(codes)
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
                pref.append(idx)
            label_class[idx] = cid
            sizes[cid] += 1
        class_sizes = np.array(sizes, dtype=np.int32)
        class_pref = np.array(pref, dtype=np.int32)
        prior = np.zeros(len(labels), dtype=np.float32)
        for idx in range(len(labels)):
            cid = int(label_class[idx])
            if int(class_sizes[cid]) > 1 and idx == int(class_pref[cid]):
                prior[idx] = 1.0
        sel_inv = []
        for s in sel:
            _, inv = np.unique(label_class[s], return_inverse=True)
            sel_inv.append(inv.astype(np.int16))
        st['modes'][mode] = {
            'labels': labels, 'lidx': lidx, 'g_codes': g_codes,
            'loc1_codes': loc1_codes, 'loc2_codes': loc2_codes, 'has2': has2,
            'q_codes': q_codes, 'q_truth': q_truth, 'q_rate': q_rate, 'sel': sel,
            'label_class': label_class, 'class_sizes': class_sizes,
            'class_pref': class_pref, 'prior': prior,
            'sel_cls_inv': sel_inv, 'n_labels': len(labels),
            'shortlist_queries': len(qry), 'shortlist_contains_truth': rec,
            'shortlist_overflow': ov}
        print(f'local-join mode {MODES[mode]}: labels {len(labels)} queries {len(qry)} '
              f'recall {rec}/{len(qry)} ({100.0 * rec / len(qry):.3f}%) overflow {ov}', flush=True)
    return st


def _attach_local(st):
    global LST
    LST = st


def _codes_resample(codes_list, P):
    arr = np.zeros((len(codes_list), P), dtype=np.uint16)
    for i, c in enumerate(codes_list):
        if c:
            arr[i] = r3._resample(c, P)
    return arr


def _local_refs(mode, spec):
    P = spec.get('points', 48)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    key = (mode, P, feat, aux, aux_w, dist)
    if LOCAL_CACHE.get('key') != key:
        m = LST['modes'][mode]
        pub_codes = np.array([r3._resample(c, P) for c in m['g_codes']], dtype=np.uint16)
        l1_codes = _codes_resample(m['loc1_codes'], P)
        l2_codes = _codes_resample(m['loc2_codes'], P)

        def make(codes):
            if feat is None:
                return codes, None
            f = feat_from_codes(codes, feat, aux, aux_w)
            nr = np.einsum('mjk,mjk->mj', f, f).astype(np.float32) if dist == 'l2' else None
            return f, nr

        pf, pn = make(pub_codes)
        f1, n1 = make(l1_codes)
        f2, n2 = make(l2_codes)
        LOCAL_CACHE.clear()
        LOCAL_CACHE.update({'key': key, 'pub_codes': pub_codes, 'pub': (pf, pn),
                            'loc1_codes': l1_codes, 'loc2_codes': l2_codes,
                            'loc1': (f1, n1), 'loc2': (f2, n2)})
    return LOCAL_CACHE


def _eval_local_chunk(task):
    spec, mode, rate_idx, idxs, rules_taus, k0s = task
    P = spec.get('points', 48)
    st = LST['modes'][mode]
    rc = _local_refs(mode, spec)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    sel_list = st['sel']
    q_truth = st['q_truth']
    label_class = st['label_class']
    class_sizes = st['class_sizes']
    sel_inv_list = st['sel_cls_inv']
    prior = st['prior']
    has2 = st['has2']
    rules = ['L0_public']
    for cond in ('L1', 'L2'):
        rules.append(f'{cond}_min')
        for k0 in k0s:
            rules.append(f'{cond}_bayes_k{k0}')
        for k0 in k0s:
            for tau in rules_taus:
                rules.append(f'{cond}_wsoft_k{k0}_tau{tau}')
    acc = defaultdict(lambda: [0] * 8)
    t_pub = t_loc1 = t_loc2 = 0.0
    n = len(idxs)
    for kk, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        pos_t = int(np.searchsorted(sel, truth))
        rec = pos_t < len(sel) and int(sel[pos_t]) == truth
        tclass = int(label_class[truth])
        is_multi = int(class_sizes[tclass]) > 1
        is_pref = is_multi and int(st['class_pref'][tclass]) == truth
        subsets = ['all']
        if is_multi:
            subsets.append('multi')
        if is_pref:
            subsets.append('pref')
        for rule in rules:
            for sub in subsets:
                acc[(rule, sub)][0] += 1
        t0 = time.perf_counter()
        q_codes = r3._resample(st['q_codes'][i], P)
        if feat is None:
            qf = qn = None
        else:
            qf = feat_from_codes(q_codes, feat, aux, aux_w)
            qn = np.einsum('ik,ik->i', qf, qf).astype(np.float32) if dist == 'l2' else None
        if feat is None:
            C = r3._discrete_cost(spec['cost'], q_codes, rc['pub_codes'][sel])
        else:
            pf, pn = rc['pub']
            C = feat_cost(qf, pf[sel], dist, spec.get('huber_delta', 1.0), qn,
                          pn[sel] if pn is not None else None)
        C = add_hybrid(C, spec, q_codes, rc['pub_codes'][sel])
        spub = fast_dtw(C, spec, P).astype(np.float64)
        t_pub += time.perf_counter() - t0
        t0 = time.perf_counter()
        if feat is None:
            C = r3._discrete_cost(spec['cost'], q_codes, rc['loc1_codes'][sel])
        else:
            lf1, ln1 = rc['loc1']
            C = feat_cost(qf, lf1[sel], dist, spec.get('huber_delta', 1.0), qn,
                          ln1[sel] if ln1 is not None else None)
        C = add_hybrid(C, spec, q_codes, rc['loc1_codes'][sel])
        sl1 = fast_dtw(C, spec, P).astype(np.float64)
        t_loc1 += time.perf_counter() - t0
        t0 = time.perf_counter()
        m2 = has2[sel]
        sl2 = None
        if m2.any():
            sel2 = sel[m2]
            if feat is None:
                C = r3._discrete_cost(spec['cost'], q_codes, rc['loc2_codes'][sel2])
            else:
                lf2, ln2 = rc['loc2']
                C = feat_cost(qf, lf2[sel2], dist, spec.get('huber_delta', 1.0), qn,
                              ln2[sel2] if ln2 is not None else None)
            C = add_hybrid(C, spec, q_codes, rc['loc2_codes'][sel2])
            sc2 = fast_dtw(C, spec, P).astype(np.float64)
            sl2 = np.full(len(sel), np.inf, dtype=np.float64)
            sl2[m2] = sc2
        t_loc2 += time.perf_counter() - t0
        if not rec:
            continue
        inv = sel_inv_list[i]
        tcl = int(inv[pos_t])
        psel = prior[sel]
        inv_n = int(inv.max()) + 1
        cmin = np.full(inv_n, np.inf, dtype=np.float64)

        def evaluate(v):
            tv = float(v[pos_t])
            le_s = int((v <= tv).sum())
            cmin[:] = np.inf
            np.minimum.at(cmin, inv, v)
            le_e = int((cmin <= cmin[tcl]).sum())
            order = np.lexsort((sel, -psel.astype(np.float64), v))
            rank_t = int(np.where(order == pos_t)[0][0])
            return (int(le_s == 1), int(le_s <= 5), int(le_e == 1), int(le_e <= 5),
                    int(rank_t == 0), int(rank_t < 5))

        def add(rule, m):
            for sub in subsets:
                a = acc[(rule, sub)]
                a[1] += 1
                for j in range(6):
                    a[2 + j] += m[j]

        add('L0_public', evaluate(spub))
        n1 = np.ones(len(sel), dtype=np.float64)
        n2 = 1.0 + has2[sel].astype(np.float64)
        locmin1 = sl1
        locmin2 = np.where(np.isfinite(sl2), np.minimum(sl1, sl2), sl1) if sl2 is not None else sl1
        for cond, locmin, nloc in (('L1', locmin1, n1), ('L2', locmin2, n2)):
            add(f'{cond}_min', evaluate(np.minimum(spub, locmin)))
            for k0 in k0s:
                add(f'{cond}_bayes_k{k0}', evaluate((k0 * spub + nloc * locmin) / (k0 + nloc)))
            for k0 in k0s:
                for tau in rules_taus:
                    logsum = k0 * np.exp(-spub / tau) + np.exp(-sl1 / tau)
                    if cond == 'L2' and sl2 is not None:
                        logsum = logsum + np.where(np.isfinite(sl2), np.exp(-sl2 / tau), 0.0)
                    den = k0 + (1.0 if cond == 'L1' else nloc)
                    with np.errstate(divide='ignore', invalid='ignore'):
                        v = -tau * np.log(logsum / den)
                    add(f'{cond}_wsoft_k{k0}_tau{tau}', evaluate(v))
    out = defaultdict(dict)
    for (rule, sub), a in acc.items():
        out[rule][sub] = a
    return {'mode': mode, 'rate_idx': rate_idx, 'idxs': idxs, 'acc': dict(out),
            't_pub': t_pub, 't_loc1': t_loc1, 't_loc2': t_loc2, 'count': n}


def _sqlite_schema_prototype(sample_labels=40):
    """Create the proposed device-local overlay schema in an in-memory SQLite DB
    and verify join view / mode separation / rollback / reset / privacy columns."""
    import hashlib
    import sqlite3
    import struct
    db = sqlite3.connect(':memory:')
    db.execute(
        "CREATE TABLE public_rank15_gallery(label_cp INTEGER NOT NULL, mode INTEGER NOT NULL, "
        "rate_bucket TEXT NOT NULL, codes_hash BLOB NOT NULL, codes BLOB NOT NULL, "
        "source TEXT NOT NULL DEFAULT 'public' CHECK(source='public'), "
        "PRIMARY KEY(label_cp, mode, rate_bucket, codes_hash))")
    db.execute(
        "CREATE TABLE local_rank15_observation("
        "obs_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        "label_cp INTEGER NOT NULL CHECK(label_cp BETWEEN 44032 AND 55203),"
        "mode INTEGER NOT NULL CHECK(mode IN (0,1)),"
        "rate_bucket TEXT NOT NULL CHECK(rate_bucket IN ('1','1.5','2','3','4')),"
        "codes_hash BLOB NOT NULL CHECK(length(codes_hash)=32),"
        "codes BLOB NOT NULL CHECK(length(codes) BETWEEN 2 AND 256 AND length(codes)%2=0),"
        "source TEXT NOT NULL DEFAULT 'local' CHECK(source='local'),"
        "confidence REAL NOT NULL DEFAULT 1.0 CHECK(confidence BETWEEN 0 AND 1),"
        "obs_count INTEGER NOT NULL DEFAULT 1 CHECK(obs_count>=1),"
        "session_key TEXT,"
        "confirmed INTEGER NOT NULL DEFAULT 0 CHECK(confirmed IN (0,1)),"
        "created_at INTEGER NOT NULL,"
        "updated_at INTEGER NOT NULL,"
        "UNIQUE(label_cp, mode, rate_bucket, codes_hash))")
    db.execute(
        "CREATE TABLE local_label_stats(label_cp INTEGER NOT NULL, mode INTEGER NOT NULL,"
        "confirmed_count INTEGER NOT NULL DEFAULT 0 CHECK(confirmed_count>=0),"
        "seen_count INTEGER NOT NULL DEFAULT 0 CHECK(seen_count>=0),"
        "last_confirmed_at INTEGER, updated_at INTEGER NOT NULL,"
        "PRIMARY KEY(label_cp, mode))")
    db.execute("CREATE INDEX idx_local_obs_lookup ON local_rank15_observation(mode,label_cp,rate_bucket)")
    db.execute(
        "CREATE VIEW v_rank15_gallery_join AS "
        "SELECT source, label_cp, mode, rate_bucket, codes_hash, codes, 1.0 AS confidence, "
        "1 AS obs_count, 0 AS updated_at FROM public_rank15_gallery "
        "UNION ALL SELECT source, label_cp, mode, rate_bucket, codes_hash, codes, confidence, "
        "obs_count, updated_at FROM local_rank15_observation")
    db.execute("PRAGMA user_version=1")
    st = LST['modes'][0] if LST is not None else None
    if st is None:
        return {'ok': False, 'reason': 'no state'}
    n = min(sample_labels, st['n_labels'])
    for i in range(n):
        cp = st['labels'][i]
        for mode in (0, 1):
            codes = st['g_codes'][i]
            blob = struct.pack('<' + 'H' * len(codes), *codes)
            db.execute("INSERT INTO public_rank15_gallery VALUES(?,?,?,?,?, 'public')",
                       (cp, mode, '1', hashlib.sha256(blob).digest(), blob))
    local_ins = 0
    for i in range(min(sample_labels, 10)):
        cp = st['labels'][i]
        codes = st['loc1_codes'][i]
        blob = struct.pack('<' + 'H' * len(codes), *codes)
        db.execute("INSERT INTO local_rank15_observation"
                   "(label_cp,mode,rate_bucket,codes_hash,codes,session_key,confirmed,created_at,updated_at) "
                   "VALUES(?,?,?,?,?,?,?,?,?)",
                   (cp, 0, '1.5', hashlib.sha256(blob).digest(), blob, 'sim-session-1', 1, 1000, 1000))
        local_ins += 1
    db.execute("INSERT INTO local_label_stats VALUES(?,?,?,?,?,?)", (st['labels'][0], 0, 1, 1, 1000, 1000))
    db.commit()
    uv = db.execute("PRAGMA user_version").fetchone()[0]
    pub_cnt = db.execute("SELECT count(*) FROM public_rank15_gallery").fetchone()[0]
    loc_cnt = db.execute("SELECT count(*) FROM local_rank15_observation").fetchone()[0]
    join_cnt = db.execute("SELECT count(*) FROM v_rank15_gallery_join").fetchone()[0]
    mode0_join = db.execute("SELECT count(*) FROM v_rank15_gallery_join WHERE mode=0").fetchone()[0]
    mode1_loc = db.execute("SELECT count(*) FROM v_rank15_gallery_join WHERE mode=1 AND source='local'").fetchone()[0]
    cross = db.execute("SELECT count(*) FROM v_rank15_gallery_join a JOIN public_rank15_gallery b "
                       "ON a.label_cp=b.label_cp AND a.mode<>b.mode AND a.source='local' "
                       "WHERE a.codes_hash=b.codes_hash").fetchone()[0]
    cols_local = [r[1] for r in db.execute("PRAGMA table_info(local_rank15_observation)")]
    cols_pub = [r[1] for r in db.execute("PRAGMA table_info(public_rank15_gallery)")]
    forbidden = [c for c in cols_local + cols_pub if any(k in c.lower() for k in ('text', 'pcm', 'audio', 'raw'))]
    before = db.execute("SELECT count(*) FROM local_rank15_observation").fetchone()[0]
    db.execute("BEGIN")
    db.execute("INSERT INTO local_rank15_observation(label_cp,mode,rate_bucket,codes_hash,codes,created_at,updated_at) "
               "VALUES(?,?,?,?,?,?,?)", (st['labels'][min(10, n - 1)], 0, '2', bytes(32), b'\x00\x00', 1, 1))
    db.execute("ROLLBACK")
    after_rb = db.execute("SELECT count(*) FROM local_rank15_observation").fetchone()[0]
    db.execute("DELETE FROM local_rank15_observation")
    db.execute("DELETE FROM local_label_stats")
    db.commit()
    after_reset_join = db.execute("SELECT count(*) FROM v_rank15_gallery_join").fetchone()[0]
    db.close()
    ok = (uv == 1 and loc_cnt == local_ins and join_cnt == pub_cnt + loc_cnt
          and mode1_loc == 0 and cross == 0 and not forbidden
          and before == after_rb and after_reset_join == pub_cnt)
    return {'ok': bool(ok), 'user_version': uv, 'public_rows': pub_cnt, 'local_rows': loc_cnt,
            'join_rows': join_cnt, 'mode0_join_rows': mode0_join,
            'mode1_local_rows_query': mode1_loc, 'cross_mode_matches': cross,
            'local_columns': cols_local, 'public_columns': cols_pub,
            'forbidden_columns': forbidden, 'rollback_preserved_count': before == after_rb,
            'reset_returns_public_only': after_reset_join == pub_cnt}


def _counts_metrics(a):
    q, rec, t1s, t5s, t1e, t5e, t1tb, t5tb = a
    return {'queries': int(q), 'recall': int(rec), 'recall_pct': _pct(rec, q),
            'top1_strict': int(t1s), 'top1_strict_pct': _pct(t1s, q),
            'top5_strict': int(t5s), 'top5_strict_pct': _pct(t5s, q),
            'top1_equiv': int(t1e), 'top1_equiv_pct': _pct(t1e, q),
            'top5_equiv': int(t5e), 'top5_equiv_pct': _pct(t5e, q),
            'top1_tiebreak': int(t1tb), 'top1_tiebreak_pct': _pct(t1tb, q),
            'top5_tiebreak': int(t5tb), 'top5_tiebreak_pct': _pct(t5tb, q)}


def part_local(sdk, out_path, variant, taus=(2, 4, 8, 16, 32, 64), k0s=(1, 2, 4),
               limit=None, workers=4):
    _need_numpy()
    import multiprocessing as mp
    st = _init_local_state(sdk, limit=limit)
    _attach_local(st)
    spec = variants()[variant]
    rules = ['L0_public']
    for cond in ('L1', 'L2'):
        rules.append(f'{cond}_min')
        for k0 in k0s:
            rules.append(f'{cond}_bayes_k{k0}')
        for k0 in k0s:
            for tau in taus:
                rules.append(f'{cond}_wsoft_k{k0}_tau{tau}')
    tasks = []
    for mode in (0, 1):
        qr = st['modes'][mode]['q_rate']
        for r in (3, 4):
            ids = [int(x) for x in np.flatnonzero(qr == r)]
            for a in range(0, len(ids), 256):
                tasks.append((spec, mode, r, ids[a:a + 256], list(taus), list(k0s)))
    pool = mp.Pool(processes=workers)
    try:
        chunks = pool.map(_eval_local_chunk, tasks)
    finally:
        pool.close()
        pool.join()
    agg = defaultdict(lambda: [0] * 8)          # (mode, rule, sub)
    lat = {m: {'t_pub': 0.0, 't_loc1': 0.0, 't_loc2': 0.0, 'count': 0} for m in (0, 1)}
    for ch in chunks:
        mode = ch['mode']
        lat[mode]['t_pub'] += ch['t_pub']
        lat[mode]['t_loc1'] += ch['t_loc1']
        lat[mode]['t_loc2'] += ch['t_loc2']
        lat[mode]['count'] += ch['count']
        for rule, subs in ch['acc'].items():
            for sub, a in subs.items():
                tgt = agg[(mode, rule, sub)]
                for j in range(8):
                    tgt[j] += a[j]
    rules_out = {}
    for rule in rules:
        entry = {'by_mode': {}}
        for mode in (0, 1):
            entry['by_mode'][MODES[mode]] = {
                sub: _counts_metrics(agg[(mode, rule, sub)]) for sub in ('all', 'multi', 'pref')}
        for sub in ('all', 'multi', 'pref'):
            tot = [0] * 8
            for mode in (0, 1):
                a = agg[(mode, rule, sub)]
                for j in range(8):
                    tot[j] += a[j]
            entry[sub] = _counts_metrics(tot)
        rules_out[rule] = entry
    lat_out = {}
    for mode in (0, 1):
        L = lat[mode]
        n = max(L['count'], 1)
        lat_out[MODES[mode]] = {
            'count': L['count'],
            'public_ms': round(L['t_pub'] * 1000.0 / n, 3),
            'loc1_ms': round(L['t_loc1'] * 1000.0 / n, 3),
            'loc2_ms': round(L['t_loc2'] * 1000.0 / n, 3),
            'L0_ms': round(L['t_pub'] * 1000.0 / n, 3),
            'L1_ms': round((L['t_pub'] + L['t_loc1']) * 1000.0 / n, 3),
            'L2_ms': round((L['t_pub'] + L['t_loc1'] + L['t_loc2']) * 1000.0 / n, 3)}
    nt = sum(lat[m]['count'] for m in (0, 1))
    overall_ms = {
        'L0_ms': round(sum(lat[m]['t_pub'] for m in (0, 1)) * 1000.0 / max(nt, 1), 3),
        'L1_ms': round(sum(lat[m]['t_pub'] + lat[m]['t_loc1'] for m in (0, 1)) * 1000.0 / max(nt, 1), 3),
        'L2_ms': round(sum(lat[m]['t_pub'] + lat[m]['t_loc1'] + lat[m]['t_loc2'] for m in (0, 1)) * 1000.0 / max(nt, 1), 3),
        'note': LATENCY_NOTE}
    # zero-leakage assertion
    base = st['modes'][0]
    res = {
        'schema': 'rank15-round4-partLocal-v1',
        'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
        'scope': SCOPE, 'seed': SEED, 'variant': variant, 'spec': spec,
        'simulation': {
            'public_gallery': 'rate 1 (1x) template per label, per mode, WK15OBS2 synthetic data',
            'local_L1': 'rate 1.5 observations added as 1 local template per label (simulated locally collected)',
            'local_L2': 'rate 1.5 + rate 2 observations added as local templates (N=1..2; rate2 missing for 355 public CV-only labels)',
            'test_queries': 'rate 3 + rate 4 only; disjoint from rate 1/1.5/2 -> zero leakage',
            'shortlist': 'fixed public rate-1 hamm32 top-96 rule (same for L0/L1/L2)',
            'rules': {
                'L0_public': 'no local observations: public score only',
                'L*_min': 'min(public_score, local_min_score)',
                'L*_bayes_kK': '(K*public_score + n_local*local_min_score)/(K+n_local) (0 local -> 100% public)',
                'L*_wsoft_kK_tauT': '-T*log((K*exp(-s_pub/T) + sum_local exp(-s_local/T))/(K+n_local))'},
            'tie_break_prior': ('simulated local correction evidence: preferred spelling (lowest codepoint) of each '
                                'multi-label equivalence class has prior=1, other spellings 0; order = score asc, '
                                'prior desc, global label index asc'),
            'latency_note': LATENCY_NOTE,
        },
        'queries_per_mode': {MODES[m]: int(st['modes'][m]['shortlist_queries']) for m in (0, 1)},
        'shortlist_recall': {MODES[m]: _pct(st['modes'][m]['shortlist_contains_truth'],
                                            st['modes'][m]['shortlist_queries']) for m in (0, 1)},
        'latency_ms_per_query_host': {'by_mode': lat_out, 'overall': overall_ms},
        'rules': rules_out,
        'sqlite_schema_prototype': _sqlite_schema_prototype(),
    }
    r2._write(out_path, res)
    print('local join latency', overall_ms, flush=True)
    for rule in ('L0_public', 'L1_min', 'L2_min', 'L1_bayes_k2', 'L2_bayes_k2'):
        e = rules_out[rule]['all']
        print(f'  {rule}: strict {e["top1_strict_pct"]}/{e["top5_strict_pct"]} '
              f'equiv {e["top1_equiv_pct"]}/{e["top5_equiv_pct"]} '
              f'tb {e["top1_tiebreak_pct"]}/{e["top5_tiebreak_pct"]}', flush=True)
    return res


# --------------------------------------------------------------------------
# cascade validation on held-out G{1,2} template gallery
# --------------------------------------------------------------------------
_TPL_MULTI = {}


def _tpl_refs_multi(mode, spec):
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    key = (mode, P, feat, aux, aux_w, dist)
    if key not in _TPL_MULTI:
        st = TST['modes'][mode]
        codes = np.array([r3._resample(c, P) for c in st['obs_codes']], dtype=np.uint16)
        if feat is None:
            refs, norms = codes, None
        else:
            refs = feat_from_codes(codes, feat, aux, aux_w)
            norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32) if dist == 'l2' else None
        _TPL_MULTI[key] = (codes, refs, norms)
    return _TPL_MULTI[key]


def _score_tpl_obs(q_codes_raw, obs_idx, spec, mode, gal=None):
    if gal is None:
        gal = _tpl_refs_multi(mode, spec)
    codes, refs, norms = gal
    P = spec.get('points', 24)
    feat = spec.get('feat') if spec['cost'] == 'feat' else None
    aux = spec.get('aux') if feat is not None else None
    aux_w = spec.get('aux_w', 0.0) if aux else 0.0
    dist = spec.get('dist', 'l2') if feat is not None else None
    q_codes = r3._resample(q_codes_raw, P)
    if feat is None:
        C = r3._discrete_cost(spec['cost'], q_codes, codes[obs_idx])
    else:
        qf = feat_from_codes(q_codes, feat, aux, aux_w)
        qn = np.einsum('ik,ik->i', qf, qf).astype(np.float32) if dist == 'l2' else None
        C = feat_cost(qf, refs[obs_idx], dist, spec.get('huber_delta', 1.0), qn,
                      norms[obs_idx] if norms is not None else None)
        C = add_hybrid(C, spec, q_codes, codes[obs_idx])
    tw = _time_profile(spec['time_w'], P) if spec.get('time_w') else None
    if tw is not None:
        C = (C.astype(np.float32) * tw[None, :, None]).astype(np.float32)
    return fast_dtw(C, spec, P)


def _eval_cascade_tpl_chunk(task):
    s1kind, s2spec, agg_name, mode, idxs, Ms = task
    s1spec = _stage1_spec(s1kind)
    st = TST['modes'][mode]
    sel_list = st['sel']
    q_truth = st['q_truth']
    label_class = st['label_class']
    q_obs_idx = st['q_obs_idx']
    q_obs_pos = st['q_obs_pos']
    q_obs_col = st['q_obs_col']
    sel_inv_list = st['sel_cls_inv']
    ncol = len(TST['gallery_rates'])
    obs_by_label = st['obs_by_label']
    gal1 = None if s1spec.get('kind') == 'coarse32' else _tpl_refs_multi(mode, s1spec)
    gal2 = _tpl_refs_multi(mode, s2spec)
    n = len(idxs)
    out = {M: {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
               'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n),
               'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)} for M in Ms}
    ms1 = np.zeros(n, dtype=np.float64)
    ms2 = {M: np.zeros(n, dtype=np.float64) for M in Ms}
    for k, i in enumerate(idxs):
        sel = sel_list[i]
        truth = int(q_truth[i])
        pos_t = int(np.searchsorted(sel, truth))
        rec_sel = pos_t < len(sel) and int(sel[pos_t]) == truth
        obs_idx = q_obs_idx[i]
        obs_pos = q_obs_pos[i]
        t0 = time.perf_counter()
        s1 = _score_tpl_obs(st['q_codes'][i], obs_idx, s1spec, mode, gal1 if gal1 is not None else None)
        s_min = np.full(len(sel), np.inf, dtype=np.float64)
        np.minimum.at(s_min, obs_pos, s1.astype(np.float64))
        ms1[k] = (time.perf_counter() - t0) * 1000.0
        order = np.argsort(s_min, kind='stable')
        for M in Ms:
            ch = np.sort(order[:M])
            subs = sel[ch]
            obs_list = []
            pos_list = []
            for p, lab in enumerate(subs):
                lst = obs_by_label[int(lab)]
                obs_list.extend(lst)
                pos_list.extend([p] * len(lst))
            oi = np.array(obs_list, dtype=np.int32)
            t0 = time.perf_counter()
            sc = _score_tpl_obs(st['q_codes'][i], oi, s2spec, mode, gal2)
            ms2[M][k] = (time.perf_counter() - t0) * 1000.0
            S = np.full((len(subs), ncol), np.inf, dtype=np.float64)
            S[np.array(pos_list, dtype=np.int32), st['obs_col'][oi]] = sc.astype(np.float64)
            v = _agg_values(S, [agg_name])[agg_name]
            o = out[M]
            pos = int(np.searchsorted(subs, truth))
            rec = rec_sel and pos < len(subs) and int(subs[pos]) == truth
            o['rec'][k] = rec
            if not rec:
                continue
            tv = float(v[pos])
            o['ts'][k] = tv
            o['le_s'][k] = int((v <= tv).sum())
            inv = np.unique(label_class[subs], return_inverse=True)[1]
            cmin = np.full(int(inv.max()) + 1, np.inf, dtype=np.float64)
            np.minimum.at(cmin, inv, v)
            tcl = int(inv[pos])
            o['le_e'][k] = int((cmin <= cmin[tcl]).sum())
            bp = int(np.argmin(v))
            o['best'][k] = int(subs[bp])
            o['bs'][k] = float(v[bp])
    return {'mode': mode, 'idxs': idxs, 'ms1': ms1, 'ms2': ms2, 'res': out,
            'Ms': Ms, 'count': n}


def part_cascade_g12(sdk, out_path, variant, agg_name, stage1_kind='dtw24_b3',
                     Ms=(8, 12, 16, 24, 32), limit=None, workers=4):
    _need_numpy()
    import multiprocessing as mp
    combine = r2.load_combined(sdk)
    gr, qr = ('1', '2'), ('1.5', '3', '4')
    st = r3._build_template_state(combine, gr, qr, limit=limit)
    _augment_template(st)
    for mode in (0, 1):
        m = st['modes'][mode]
        ob = [[] for _ in range(m['n_labels'])]
        for oi, lab in enumerate(m['obs_label']):
            ob[int(lab)].append(oi)
        m['obs_by_label'] = ob
    _attach_template(st)
    s1spec = _stage1_spec(stage1_kind)
    s2 = variants()[variant]
    res = {'schema': 'rank15-round4-partCascadeG12-v1',
           'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED,
           'gallery_rates': list(gr), 'query_rates': list(qr),
           'stage1': stage1_kind, 'stage2_variant': variant, 'aggregation': agg_name,
           'Ms': list(Ms), 'configs': {}}
    tasks = []
    for mode in (0, 1):
        n = st['modes'][mode]['shortlist_queries']
        for a in range(0, n, 256):
            tasks.append((stage1_kind, s2, agg_name, mode, list(range(a, min(n, a + 256))), list(Ms)))
    pool = mp.Pool(processes=workers)
    try:
        chunks = pool.map(_eval_cascade_tpl_chunk, tasks)
    finally:
        pool.close()
        pool.join()
    for M in Ms:
        per_mode = {}
        ms_tot = []
        m1s = []
        m2s = []
        for mode in (0, 1):
            n = st['modes'][mode]['shortlist_queries']
            d = {'rec': np.zeros(n, bool), 'le_s': np.full(n, INF_I, np.int32),
                 'le_e': np.full(n, INF_I, np.int32), 'ts': np.zeros(n),
                 'bs': np.zeros(n), 'best': np.full(n, -1, np.int32)}
            m1 = m2 = 0.0
            cnt = 0
            for ch in chunks:
                if ch['mode'] != mode:
                    continue
                ix = ch['idxs']
                r = ch['res'][M]
                d['rec'][ix] = r['rec']
                for kk in ('le_s', 'le_e', 'ts', 'bs', 'best'):
                    d[kk][ix] = r[kk]
                m1 += float(ch['ms1'].sum())
                m2 += float(ch['ms2'][M].sum())
                cnt += ch['count']
            d['ms_mean'] = (m1 + m2) / max(cnt, 1)
            d['ms1_mean'] = m1 / max(cnt, 1)
            d['ms2_mean'] = m2 / max(cnt, 1)
            per_mode[mode] = d
            ms_tot.append(d['ms_mean'])
            m1s.append(d['ms1_mean'])
            m2s.append(d['ms2_mean'])
        summ = _summarize_template(per_mode, sum(ms_tot) / 2,
                                   f'G12_cascade_{stage1_kind}+{variant}+{agg_name}+M{M}',
                                   gr, qr, f'{stage1_kind} top-{M} -> {variant} ({agg_name})')
        summ['stage1'] = stage1_kind
        summ['M'] = M
        summ['stage1_ms_mean'] = round(sum(m1s) / 2, 3)
        summ['stage2_ms_mean'] = round(sum(m2s) / 2, 3)
        res['configs'][f'{stage1_kind}__M{M}'] = summ
        print(f'G12 cascade M{M}: strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
              f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
              f'ms1 {summ["stage1_ms_mean"]} ms2 {summ["stage2_ms_mean"]}', flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# variable-rate (non-uniform tempo warp) stress set and robustness levers
# --------------------------------------------------------------------------
WARPS = (
    {'id': 'w1_slow_onset_fast_vowel_coda', 'bounds': [0.0, 0.25, 0.75, 1.0],
     'shares': [0.45, 0.33, 0.22]},
    {'id': 'w2_fast_onset_long_vowel', 'bounds': [0.0, 0.25, 0.75, 1.0],
     'shares': [0.10, 0.62, 0.28]},
    {'id': 'w3_slow_first_sharp_coda', 'bounds': [0.0, 0.70, 1.0],
     'shares': [0.80, 0.20]},
    {'id': 'w4_vowel_prolong_2x', 'bounds': [0.0, 0.25, 0.75, 1.0],
     'shares': [0.20, 0.62, 0.18]},
)


def _piecewise_warp(codes, bounds, shares, length_scale=1.6):
    L = len(codes)
    Lp = max(4, int(round(length_scale * L)))
    ns = [max(1, int(round(s * Lp))) for s in shares]
    guard = 0
    while sum(ns) != Lp and guard < Lp:
        guard += 1
        if sum(ns) < Lp:
            ns[int(np.argmax(shares))] += 1
        else:
            j = int(np.argmax(ns))
            if ns[j] > 1:
                ns[j] -= 1
            else:
                break
    out = []
    for k in range(len(shares)):
        a = bounds[k]
        b = bounds[k + 1]
        ia = int(round(a * (L - 1)))
        ib = int(round(b * (L - 1)))
        if ib <= ia:
            ib = min(L - 1, ia + 1)
        idx = np.rint(np.linspace(ia, ib, ns[k])).astype(int)
        out.extend(int(codes[j]) for j in idx)
    if len(out) != Lp:
        idx = np.clip(np.rint(np.linspace(0, L - 1, Lp)).astype(int), 0, L - 1)
        out = [int(codes[j]) for j in idx]
    return np.array(out, dtype=np.uint16)


def _build_var_state(sdk, limit=None):
    """Stress queries: 4 non-uniform warps of the held-out rate-3x codes.
    The rate-3x observations are not gallery templates (gallery is rate-1)."""
    _need_numpy()
    combined = r2.load_combined(sdk)
    st = {'modes': {}, 'groups': [w['id'] for w in WARPS],
          'warp_definitions': [{'id': w['id'], 'bounds': w['bounds'], 'shares': w['shares'],
                                'length_scale': 1.6, 'source_rate': '3'} for w in WARPS],
          'leakage_check': {}}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = sorted([r for r in rows if r['rate_index'] == 0], key=lambda r: r['codepoint'])
        labels = [r['codepoint'] for r in gal]
        lidx = {cp: i for i, cp in enumerate(labels)}
        g_codes = [r['codes'] for r in gal]
        src_map = {r['codepoint']: r['codes'] for r in rows if r['rate_index'] == 3}
        use_labels = labels[:limit] if limit else labels
        q_codes = []
        q_truth = []
        q_group = []
        q_rate = []
        for wi, w in enumerate(WARPS):
            for cp in use_labels:
                q_codes.append(_piecewise_warp(src_map[cp], w['bounds'], w['shares']))
                q_truth.append(lidx[cp])
                q_group.append(wi)
                q_rate.append(3)
        q_truth = np.array(q_truth, dtype=np.int32)
        q_group = np.array(q_group, dtype=np.int16)
        q_rate = np.array(q_rate, dtype=np.int8)
        sel, _, ov = r3._shortlist_hamm32(q_codes, g_codes, n_labels=len(labels))
        rec = 0
        for i in range(len(q_codes)):
            s = sel[i]
            p = int(np.searchsorted(s, int(q_truth[i])))
            if p < len(s) and int(s[p]) == int(q_truth[i]):
                rec += 1
        # zero-leakage: no warped sequence may be bit-identical to any gallery template
        gal_tuples = {tuple(c) for c in g_codes}
        for ri in (1, 2, 4):
            for r in rows:
                if r['rate_index'] == ri:
                    gal_tuples.add(tuple(r['codes']))
        leak = sum(1 for c in q_codes if tuple(int(x) for x in c) in gal_tuples)
        raw3_equal = 0
        k = 0
        for wi, w in enumerate(WARPS):
            for cp in use_labels:
                if tuple(int(x) for x in q_codes[k]) == tuple(src_map[cp]):
                    raw3_equal += 1
                k += 1
        groups = {}
        label_class = np.empty(len(labels), dtype=np.int32)
        sizes = []
        pref = []
        for idx, codes in enumerate(g_codes):
            key = tuple(codes)
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
                pref.append(idx)
            label_class[idx] = cid
            sizes[cid] += 1
        invs = []
        for s in sel:
            _, inv = np.unique(label_class[s], return_inverse=True)
            invs.append(inv.astype(np.int16))
        st['modes'][mode] = {
            'labels': labels, 'lidx': lidx, 'g_codes': g_codes,
            'q_codes': q_codes, 'q_truth': q_truth, 'q_rate': q_rate, 'q_group': q_group,
            'sel': sel, 'n_labels': len(labels), 'n_obs': len(g_codes),
            'shortlist_queries': len(q_codes), 'shortlist_contains_truth': rec,
            'shortlist_overflow': ov, 'label_class': label_class,
            'class_sizes': np.array(sizes, dtype=np.int32),
            'class_pref': np.array(pref, dtype=np.int32), 'n_classes': len(sizes),
            'sel_cls_inv': invs}
        st['leakage_check'][MODES[mode]] = {
            'warped_queries': len(q_codes), 'exact_matches_with_gallery_or_other_rates': int(leak),
            'warped_equals_raw_rate3': int(raw3_equal)}
        print(f'var-stress mode {MODES[mode]}: queries {len(q_codes)} recall {rec}/{len(q_codes)} '
              f'({100.0 * rec / len(q_codes):.3f}%) leak {leak} raw3_equal {raw3_equal}', flush=True)
    return st


def _summarize_var(agg, spec, name):
    groups = ST.get('groups', [])
    tot = defaultdict(int)
    byg = defaultdict(lambda: defaultdict(int))
    bym = {}
    ms = []
    for mode, d in sorted(agg.items()):
        n = len(d['le_s'])
        rec = d['rec']
        le_s = d['le_s']
        le_e = d['le_e']
        rrec = int(rec.sum())
        t1s = int(((le_s == 1) & rec).sum())
        t5s = int(((le_s <= 5) & rec).sum())
        t1e = int(((le_e == 1) & rec).sum())
        t5e = int(((le_e <= 5) & rec).sum())
        for k, v in (('queries', n), ('rec', rrec), ('t1s', t1s), ('t5s', t5s),
                     ('t1e', t1e), ('t5e', t5e)):
            tot[k] += v
        bym[MODES[mode]] = {
            'queries': n, 'recall': rrec, 'recall_pct': _pct(rrec, n),
            'top1_strict_pct': _pct(t1s, n), 'top5_strict_pct': _pct(t5s, n),
            'top1_equiv_pct': _pct(t1e, n), 'top5_equiv_pct': _pct(t5e, n)}
        qg = ST['modes'][mode]['q_group']
        for g in range(len(groups)):
            m2 = qg == g
            rn = int(m2.sum())
            if rn == 0:
                continue
            b = byg[groups[g]]
            b['queries'] += rn
            b['rec'] += int((rec & m2).sum())
            b['t1s'] += int(((le_s == 1) & rec & m2).sum())
            b['t5s'] += int(((le_s <= 5) & rec & m2).sum())
            b['t1e'] += int(((le_e == 1) & rec & m2).sum())
            b['t5e'] += int(((le_e <= 5) & rec & m2).sum())
        ms.append(d['ms_mean'])
    q = tot['queries']
    return {
        'variant': name, 'family': spec.get('family'), 'paper': spec.get('paper'),
        'desc': spec.get('desc'),
        'spec': {k: v for k, v in spec.items() if k not in ('family', 'paper', 'desc')},
        'queries': q,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': _pct(tot['rec'], q),
        'top1_strict': tot['t1s'], 'top1_strict_pct': _pct(tot['t1s'], q),
        'top5_strict': tot['t5s'], 'top5_strict_pct': _pct(tot['t5s'], q),
        'top1_equiv': tot['t1e'], 'top1_equiv_pct': _pct(tot['t1e'], q),
        'top5_equiv': tot['t5e'], 'top5_equiv_pct': _pct(tot['t5e'], q),
        'by_mode': bym,
        'by_warp': {g: {'queries': v['queries'], 'recall_pct': _pct(v['rec'], v['queries']),
                        'top1_strict_pct': _pct(v['t1s'], v['queries']),
                        'top5_strict_pct': _pct(v['t5s'], v['queries']),
                        'top1_equiv_pct': _pct(v['t1e'], v['queries']),
                        'top5_equiv_pct': _pct(v['t5e'], v['queries'])}
                    for g, v in byg.items()},
        'latency_ms_per_query_host': {'fine_mean': round(float(sum(ms) / len(ms)), 3),
                                      'note': LATENCY_NOTE},
    }


def _var_variants(best):
    base = dict(variants()[best])
    v = {
        'r3_base_dtw24_b4': variants()['base_dtw24_b4'],
        'r3_best_cmvn48_b8': variants()['r3_best_cmvn48_b8'],
    }
    if best not in ('r3_best_cmvn48_b8', 'base_dtw24_b4'):
        v[f'best_{best}'] = dict(base, family='VAR', paper='round-4 best fine (linear resample)',
                                 desc=f'best from part-a: {best}')

    def mk(name, paper, desc, **kw):
        d = dict(base)
        d.update(kw)
        d['family'] = 'VAR'
        d['paper'] = paper
        d['desc'] = desc
        v[name] = d

    mk('var_seg3_25_50_25', 'adaptive segment-normalized 3-segment resample (25/50/25)',
       'best fine + adaptive 3-segment normalization applied to query+gallery',
       resample='seg3_25_50_25', resample_apply='both')
    mk('var_seg3_20_60_20', 'adaptive segment-normalized 3-segment resample (20/60/20)',
       'best fine + adaptive 3-segment normalization (long vowel share) query+gallery',
       resample='seg3_20_60_20', resample_apply='both')
    mk('var_log_p0.4', 'log-time nonlinear resample (alpha=+0.4)',
       'best fine + log-time query resample alpha=+0.4 (dense early)',
       resample='log0.4', resample_apply='query')
    mk('var_log_m0.4', 'log-time nonlinear resample (alpha=-0.4)',
       'best fine + log-time query resample alpha=-0.4 (dense late)',
       resample='log-0.4', resample_apply='query')
    mk('var_band6', 'Sakoe-Chiba band 6', 'best fine with band 6', band=6)
    mk('var_band12', 'Sakoe-Chiba band 12', 'best fine with band 12', band=12)
    mk('var_slope_p1', 'Sakoe & Chiba 1978 P=1 slope constraint',
       'best fine + slope constraint P=1', slope_p1=True)
    mk('var_slope_p05', 'Sakoe & Chiba 1978 slope constraint P=0.5 (stricter)',
       'best fine + slope constraint P=0.5 (non-diagonal steps isolated by diagonals)',
       slope_p1='p05')
    mk('var_endpoint_s6_pen0', 'subsequence / endpoint-relaxed DTW (slack 6, penalty 0)',
       'best fine + open begin/end slack 6 frames, zero penalty',
       endpoint_slack=6, endpoint_pen=0.0)
    mk('var_endpoint_s6_pen5', 'subsequence / endpoint-relaxed DTW (slack 6, penalty 5)',
       'best fine + open begin/end slack 6 frames, penalty 5 per skipped frame',
       endpoint_slack=6, endpoint_pen=5.0)
    mk('var_endpoint_s10_pen5', 'subsequence / endpoint-relaxed DTW (slack 10, penalty 5)',
       'best fine + open begin/end slack 10 frames, penalty 5 per skipped frame',
       endpoint_slack=10, endpoint_pen=5.0)
    return v


def part_var(sdk, out_path, best, only=None, limit=None, workers=4, append=False):
    _need_numpy()
    st = _build_var_state(sdk, limit=limit)
    _attach_g1(st)
    vv = _var_variants(best)
    names = [n for n in vv if not only or n in only]
    if append and out_path.exists():
        res = json.loads(out_path.read_text())
    else:
        res = {'schema': 'rank15-round4-partVar-v1',
               'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
               'scope': SCOPE, 'seed': SEED, 'best_variant': best,
               'warp_definitions': st['warp_definitions'],
               'leakage_check': st['leakage_check'],
               'shortlist': {
                   'rule': 'hamm32 top-96 labels over public rate-1 gallery, ties included, cap 192',
                   'queries': sum(st['modes'][m]['shortlist_queries'] for m in (0, 1)),
                   'shortlist_contains_truth': sum(st['modes'][m]['shortlist_contains_truth'] for m in (0, 1)),
                   'shortlist_recall_pct': _pct(
                       sum(st['modes'][m]['shortlist_contains_truth'] for m in (0, 1)),
                       sum(st['modes'][m]['shortlist_queries'] for m in (0, 1)))},
               'note': ('Non-uniform tempo warp stress set from held-out rate-3x code sequences: '
                        'piecewise time-map resampling only (no audio synthesis, no gallery leakage). '
                        'All numbers are synthetic-TTS rank15 code retrieval diagnostics.'),
               'variants': {}}
    for nm in names:
        spec = vv[nm]
        t0 = time.time()
        agg = _run_g1_variant(spec, workers=workers)
        summ = _summarize_var(agg, spec, nm)
        res['variants'][nm] = summ
        res['generated_at_kst'] = time.strftime('%Y-%m-%d %H:%M:%S')
        print(f'{nm}: strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
              f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
              f'ms {summ["latency_ms_per_query_host"]["fine_mean"]} wall {time.time() - t0:.1f}s', flush=True)
        r2._write(out_path, res)
    r2._write(out_path, res)
    return res


def _build_var_tpl_state(combined, stress_st, gallery_rates):
    st = {'modes': {}, 'gallery_rates': list(gallery_rates), 'query_rates': ('3',)}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = [r for r in rows if RATES[r['rate_index']] in gallery_rates]
        sm = stress_st['modes'][mode]
        lidx = sm['lidx']
        obs_label = np.array([lidx[r['codepoint']] for r in gal], dtype=np.int32)
        obs_col = np.array([gallery_rates.index(RATES[r['rate_index']]) for r in gal], dtype=np.int8)
        obs_codes = [r['codes'] for r in gal]
        m = {'labels': sm['labels'], 'lidx': lidx, 'obs_label': obs_label, 'obs_col': obs_col,
             'obs_codes': obs_codes, 'q_codes': sm['q_codes'], 'q_truth': sm['q_truth'],
             'q_rate': sm['q_rate'], 'q_group': sm['q_group'], 'sel': sm['sel'],
             'n_labels': len(sm['labels']), 'n_obs': len(obs_codes),
             'shortlist_queries': sm['shortlist_queries'],
             'shortlist_contains_truth': sm['shortlist_contains_truth'],
             'shortlist_overflow': sm['shortlist_overflow']}
        st['modes'][mode] = m
    _augment_template(st)
    return st


def _summarize_var_template(per_mode, ms_mean, name, gallery_rates, variant, agg_name, spec_desc):
    groups = TST.get('groups', [])
    tot = defaultdict(int)
    byg = defaultdict(lambda: defaultdict(int))
    bym = {}
    for mode, d in sorted(per_mode.items()):
        n = len(d['le_s'])
        rec = d['rec']
        le_s = d['le_s']
        le_e = d['le_e']
        rrec = int(rec.sum())
        t1s = int(((le_s == 1) & rec).sum())
        t5s = int(((le_s <= 5) & rec).sum())
        t1e = int(((le_e == 1) & rec).sum())
        t5e = int(((le_e <= 5) & rec).sum())
        for k, v in (('queries', n), ('rec', rrec), ('t1s', t1s), ('t5s', t5s),
                     ('t1e', t1e), ('t5e', t5e)):
            tot[k] += v
        bym[MODES[mode]] = {
            'queries': n, 'recall_pct': _pct(rrec, n),
            'top1_strict_pct': _pct(t1s, n), 'top5_strict_pct': _pct(t5s, n),
            'top1_equiv_pct': _pct(t1e, n), 'top5_equiv_pct': _pct(t5e, n)}
        qg = TST['modes'][mode]['q_group']
        for g in range(len(groups)):
            m2 = qg == g
            rn = int(m2.sum())
            if rn == 0:
                continue
            b = byg[groups[g]]
            b['queries'] += rn
            b['rec'] += int((rec & m2).sum())
            b['t1s'] += int(((le_s == 1) & rec & m2).sum())
            b['t5s'] += int(((le_s <= 5) & rec & m2).sum())
            b['t1e'] += int(((le_e == 1) & rec & m2).sum())
            b['t5e'] += int(((le_e <= 5) & rec & m2).sum())
    qn = tot['queries']
    return {
        'config': name, 'variant': variant, 'aggregation': agg_name,
        'gallery_rates': list(gallery_rates), 'fine_spec': spec_desc,
        'queries': qn,
        'shortlist_contains_truth': tot['rec'], 'shortlist_recall_pct': _pct(tot['rec'], qn),
        'top1_strict_pct': _pct(tot['t1s'], qn), 'top5_strict_pct': _pct(tot['t5s'], qn),
        'top1_equiv_pct': _pct(tot['t1e'], qn), 'top5_equiv_pct': _pct(tot['t5e'], qn),
        'top1_strict': tot['t1s'], 'top5_strict': tot['t5s'],
        'top1_equiv': tot['t1e'], 'top5_equiv': tot['t5e'],
        'by_mode': bym,
        'by_warp': {g: {'queries': v['queries'], 'recall_pct': _pct(v['rec'], v['queries']),
                        'top1_strict_pct': _pct(v['t1s'], v['queries']),
                        'top5_strict_pct': _pct(v['t5s'], v['queries']),
                        'top1_equiv_pct': _pct(v['t1e'], v['queries']),
                        'top5_equiv_pct': _pct(v['t5e'], v['queries'])}
                    for g, v in byg.items()},
        'latency_ms_per_query_host': {'fine_mean': round(float(ms_mean), 3), 'note': LATENCY_NOTE},
    }


def part_var_tpl(sdk, out_path, best, aggs, gallery_ids=('G12', 'G124'), limit=None, workers=4):
    _need_numpy()
    combine = r2.load_combined(sdk)
    stress = _build_var_state(sdk, limit=limit)
    spec = variants()[best]
    res = {'schema': 'rank15-round4-partVarTpl-v1',
           'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'seed': SEED, 'best_variant': best,
           'warp_definitions': stress['warp_definitions'],
           'leakage_check': stress['leakage_check'],
           'shortlist': {
               'rule': 'fixed public rate-1 hamm32 top-96 shortlist (same as single-template stress results)',
               'queries': sum(stress['modes'][m]['shortlist_queries'] for m in (0, 1)),
               'shortlist_contains_truth': sum(stress['modes'][m]['shortlist_contains_truth'] for m in (0, 1))},
           'note': 'multi-speed gallery G{1,2} / G{1,2,4} evaluated on the same variable-rate stress queries with fixed rate-1 shortlist.',
           'configs': {}}
    gmap = {'G12': (('1', '2'),), 'G124': (('1', '2', '4'),)}
    for gid in gallery_ids:
        gr = gmap[gid][0]
        tst = _build_var_tpl_state(combine, stress, gr)
        tst['groups'] = stress['groups']
        _attach_template(tst)
        t0 = time.time()
        agg_out = _run_template_spec(tst, spec, aggs, workers=workers)
        for a in aggs:
            per_mode, ms = agg_out[a]
            key = f'{gid}_{best}_{a}'
            summ = _summarize_var_template(per_mode, ms, key, gr, best, a, f'{best} + {a}')
            res['configs'][key] = summ
            print(f'{key}: strict {summ["top1_strict_pct"]}/{summ["top5_strict_pct"]} '
                  f'equiv {summ["top1_equiv_pct"]}/{summ["top5_equiv_pct"]} '
                  f'ms {summ["latency_ms_per_query_host"]["fine_mean"]}', flush=True)
            r2._write(out_path, res)
        print(f'  ({gid} wall {time.time() - t0:.1f}s)', flush=True)
    r2._write(out_path, res)
    return res


# --------------------------------------------------------------------------
# merge + CLI
# --------------------------------------------------------------------------
def merge(part_paths, out_path):
    merged = {'schema': 'rank15-round4-metrics-v1',
              'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
              'scope': SCOPE, 'seed': SEED,
              'note': ('Round-4 experiments over the pinned WK15CAN2 bank + experimental WK15OBS2 DB '
                       '(same 24,628 H1 queries and hamm32 top-96 shortlist as rounds 2-3), plus '
                       'operation on the same H1 query set with strict and equivalence-class metrics, '
                       'two-stage cascade, R-K band and a zero-leakage public+local join simulation. '
                       'Synthetic-TTS retrieval diagnostics only; not human whisper accuracy. Latencies are '
                       'host numpy/python per-query CPU measurements in a 4-worker pool, not Android timing.'),
              'parts': {}}
    for p in part_paths:
        merged['parts'][p.name] = json.loads(p.read_text())
    r2._write(out_path, merged)


def _build_parser():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd')
    s = sub.add_parser('part-a')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partA.json'))
    s.add_argument('--only', default=None)
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.add_argument('--append', action='store_true')
    s.set_defaults(func=lambda a: part_a(a.sdk, pathlib.Path(a.out),
                                         only=(a.only.split(',') if a.only else None),
                                         limit=a.limit, workers=a.workers, append=a.append))
    s = sub.add_parser('part-b')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partB.json'))
    s.add_argument('--variant', default=None)
    s.add_argument('--aggs', default=None)
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_b(a.sdk, pathlib.Path(a.out), variant=a.variant,
                                         aggs=(a.aggs.split(',') if a.aggs else None),
                                         limit=a.limit, workers=a.workers))
    s = sub.add_parser('part-cascade')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partC.json'))
    s.add_argument('--variant', required=True)
    s.add_argument('--stage1', default=None)
    s.add_argument('--Ms', default='8,12,16,24,32')
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_cascade(
        a.sdk, pathlib.Path(a.out), a.variant,
        stage1_kinds=(a.stage1.split(',') if a.stage1 else None),
        Ms=tuple(int(x) for x in a.Ms.split(',')), limit=a.limit, workers=a.workers))
    s = sub.add_parser('part-cascade-g12')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partCascadeG12.json'))
    s.add_argument('--variant', required=True)
    s.add_argument('--agg', required=True)
    s.add_argument('--stage1', default='dtw24_b3')
    s.add_argument('--Ms', default='8,12,16,24,32')
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_cascade_g12(
        a.sdk, pathlib.Path(a.out), a.variant, a.agg, stage1_kind=a.stage1,
        Ms=tuple(int(x) for x in a.Ms.split(',')), limit=a.limit, workers=a.workers))
    s = sub.add_parser('part-rk')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partRK.json'))
    s.add_argument('--variant', required=True)
    s.add_argument('--sample', type=int, default=120)
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_rk(a.sdk, pathlib.Path(a.out), a.variant,
                                          sample_per=a.sample, limit=a.limit, workers=a.workers))
    s = sub.add_parser('part-local')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partLocal.json'))
    s.add_argument('--variant', required=True)
    s.add_argument('--taus', default='2,4,8,16,32,64')
    s.add_argument('--k0s', default='1,2,4')
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_local(
        a.sdk, pathlib.Path(a.out), a.variant,
        taus=tuple(float(x) for x in a.taus.split(',')),
        k0s=tuple(int(x) for x in a.k0s.split(',')), limit=a.limit, workers=a.workers))
    s = sub.add_parser('part-var')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partVar.json'))
    s.add_argument('--best', required=True)
    s.add_argument('--only', default=None)
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.add_argument('--append', action='store_true')
    s.set_defaults(func=lambda a: part_var(a.sdk, pathlib.Path(a.out), a.best,
                                          only=(a.only.split(',') if a.only else None),
                                          limit=a.limit, workers=a.workers, append=a.append))
    s = sub.add_parser('part-var-tpl')
    s.add_argument('--sdk', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-partVarTpl.json'))
    s.add_argument('--best', required=True)
    s.add_argument('--aggs', default='min')
    s.add_argument('--gallery', default='G12,G124')
    s.add_argument('--limit', type=int, default=None)
    s.add_argument('--workers', type=int, default=4)
    s.set_defaults(func=lambda a: part_var_tpl(a.sdk, pathlib.Path(a.out), a.best,
                                              aggs=a.aggs.split(','),
                                              gallery_ids=tuple(a.gallery.split(',')),
                                              limit=a.limit, workers=a.workers))
    s = sub.add_parser('merge')
    s.add_argument('--parts', nargs='+', required=True)
    s.add_argument('--out', default=str(HERE / 'round4-metrics.json'))
    s.set_defaults(func=lambda a: merge([pathlib.Path(x) for x in a.parts], pathlib.Path(a.out)))
    return p


def main():
    p = _build_parser()
    if len(sys.argv) == 1:
        p.print_usage()
        print('\nExample (run from the repository root):\n'
              '  python3 experiments/rank15-expansion/rank15_round4.py part-a --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round4.py part-b --sdk . --variant <name>\n'
              '  python3 experiments/rank15-expansion/rank15_round4.py part-cascade --sdk . --variant <name>\n'
              '  python3 experiments/rank15-expansion/rank15_round4.py part-local --sdk . --variant <name>\n'
              '  python3 experiments/rank15-expansion/rank15_round4.py merge --parts round4-part*.json')
        return
    a = p.parse_args()
    if not hasattr(a, 'func'):
        p.print_usage()
        return
    a.func(a)


if __name__ == '__main__':
    main()
