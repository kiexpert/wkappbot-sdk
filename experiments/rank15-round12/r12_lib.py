#!/usr/bin/env python3
"""Round-12 shared library — human->human syllable representation showdown.

Reuses the confirmed human split logic from real-human-stream-remix/axis2:
  * FLEURS ko_kr dev existing theta-PLL syllable segments (base, eval-valid)
  * clip-disjoint gallery = earliest clip occurrence per label
  * up to 3 query segments per label from other clips, preferring opposite gender
For English, the same split logic is applied to language-specific syllable
segments (theta-PLL + eSpeak IPA word-syllable labels); paths are kept separate
per language (no cross-language pooling).
"""
from __future__ import annotations

# No-argument run on a bare runner (numpy unavailable): nothing to run here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see docs/research/dictation-r12-song-codec-20261228/ for the full commands')
            raise SystemExit(0)

import collections
import hashlib
import json
import math
import pathlib
import sqlite3
import sys
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
RESULTS = HERE / 'results'
DB = HERE.parent / 'real-human-smoke' / 'data' / 'real_human.sqlite'
KO_SEGMENTS = HERE.parent / 'real-human-smoke' / 'results' / 'syllable_segments.jsonl'
SR = 16000
WIN = 400      # 25 ms
HOP = 160      # 10 ms
NFFT = 512
NBANDS = 24
FMIN, FMAX = 70.0, 7600.0
SEED = 20261228

# ---------------------------------------------------------------------------
# data loading / split (copied semantics of axis2_human_human.build_split)
# ---------------------------------------------------------------------------
def load_clips(sql_where='1=1', order='clip_id'):
    c = sqlite3.connect(str(DB))
    rows = c.execute(
        "SELECT clip_id,key,corpus,lang,style,speaker,gender,duration_s,transcript,"
        "syl_groups,license,source_url,pcm_z FROM clips WHERE " + sql_where +
        " ORDER BY " + order).fetchall()
    c.close()
    out = {}
    for r in rows:
        out[r[0]] = {
            'clip_id': r[0], 'key': r[1], 'corpus': r[2], 'lang': r[3], 'style': r[4],
            'speaker': r[5], 'gender': r[6], 'duration_s': r[7], 'transcript': r[8],
            'syl_groups': json.loads(r[9]) if r[9] else [], 'license': r[10],
            'source_url': r[11],
            'pcm': np.frombuffer(zlib.decompress(r[12]), dtype='<i2').astype(np.int16),
        }
    return out


def load_ko_records(variant='base'):
    out = []
    with open(KO_SEGMENTS) as f:
        for line in f:
            r = json.loads(line)
            if r['variant'] == variant and r.get('eval') is not None:
                out.append(r)
    return out


def build_split(recs, clips_by_id):
    """Exact same split builder as axis2_human_human.build_split."""
    by_cp = collections.defaultdict(list)
    for r in recs:
        by_cp[r['truth_cp']].append(r)
    gallery, queries = [], []
    n_labels_multi = 0
    for cp, occ in sorted(by_cp.items()):
        occ = sorted(occ, key=lambda r: (r['clip_id'], r['seg_idx']))
        by_clip = collections.defaultdict(list)
        for r in occ:
            by_clip[r['clip_id']].append(r)
        if len(by_clip) < 2:
            continue
        n_labels_multi += 1
        g = occ[0]
        g_gender = clips_by_id[g['clip_id']]['gender']
        other = [r for r in occ if r['clip_id'] != g['clip_id']]
        cross = [r for r in other if clips_by_id[r['clip_id']]['gender'] != g_gender]
        pool = cross if cross else other
        qclips = collections.defaultdict(list)
        for r in pool:
            qclips[r['clip_id']].append(r)
        order = []
        cl = sorted(qclips)
        k = 0
        while len(order) < 3:
            added = False
            for c in cl:
                if len(qclips[c]) > k and len(order) < 3:
                    order.append(qclips[c][k])
                    added = True
            if not added:
                break
            k += 1
        if not order:
            continue
        gallery.append({'cp': cp, 'rec': g, 'gender': g_gender})
        for q in order:
            queries.append({'cp': cp, 'rec': q,
                            'gender': clips_by_id[q['clip_id']]['gender'],
                            'cross_gender': clips_by_id[q['clip_id']]['gender'] != g_gender})
    return gallery, queries, n_labels_multi


def dev_label_mask(M):
    """Deterministic label-level dev/test split: sorted gallery index i%3==0 -> dev (1/3)."""
    return np.array([(i % 3 == 0) for i in range(M)], dtype=bool)


# ---------------------------------------------------------------------------
# audio features
# ---------------------------------------------------------------------------
def seg_pcm(clips_by_id, rec):
    c = clips_by_id[rec['clip_id']]
    a = int(round(rec['a_s'] * SR))
    b = int(round(rec['b_s'] * SR))
    return np.asarray(c['pcm'][a:b], dtype=np.int16)


def seg_pcm_padded(clips_by_id, rec):
    seg = seg_pcm(clips_by_id, rec)
    return np.concatenate([np.zeros(160, dtype=np.int16), seg,
                           np.zeros(320, dtype=np.int16)])


def _hz_to_mel(f):
    return 2595.0 * np.log10(1.0 + np.asarray(f, dtype=np.float64) / 700.0)


def _mel_to_hz(m):
    return 700.0 * (10.0 ** (np.asarray(m, dtype=np.float64) / 2595.0) - 1.0)


def _mel_bank(nb=NBANDS, fmin=FMIN, fmax=FMAX, nfft=NFFT, sr=SR):
    nfreq = nfft // 2 + 1
    freqs = np.linspace(0.0, sr / 2.0, nfreq)
    mels = _hz_to_mel(np.linspace(fmin, fmax, nb + 2))
    hz = _mel_to_hz(mels)
    fb = np.zeros((nb, nfreq), dtype=np.float64)
    for b in range(nb):
        lo, ce, hi = hz[b], hz[b + 1], hz[b + 2]
        up = (freqs - lo) / max(ce - lo, 1e-9)
        dn = (hi - freqs) / max(hi - ce, 1e-9)
        fb[b] = np.maximum(0.0, np.minimum(up, dn))
        s = fb[b].sum()
        if s > 0:
            fb[b] /= s
    return fb.astype(np.float32)


MEL_FB = _mel_bank()
_WIN = np.hanning(WIN).astype(np.float32)  # periodic-ish; deterministic
_FREQS = np.linspace(0.0, SR / 2.0, NFFT // 2 + 1)


def _warp_index(alpha):
    """Piecewise-linear VTLN frequency warp (0->0, Nyquist->Nyquist, cut=4 kHz)."""
    if abs(alpha - 1.0) < 1e-12:
        return None
    nyq = SR / 2.0
    fc = 4000.0
    a = float(alpha)
    fw = _FREQS.copy()
    # inverse map warped-bin frequency -> original frequency
    low = fw <= a * fc
    fo = np.empty_like(fw)
    fo[low] = fw[low] / a
    fo[~low] = fc + (fw[~low] - a * fc) * (nyq - fc) / (nyq - a * fc)
    fo = np.clip(fo, 0.0, nyq)
    pos = fo / (nyq / (len(_FREQS) - 1))
    i0 = np.floor(pos).astype(np.int32)
    i0 = np.clip(i0, 0, len(_FREQS) - 2)
    frac = (pos - i0).astype(np.float32)
    return i0, frac


_WARP_CACHE = {}


def warp_power(P, alpha):
    if abs(alpha - 1.0) < 1e-12:
        return P
    key = round(float(alpha), 6)
    if key not in _WARP_CACHE:
        _WARP_CACHE[key] = _warp_index(alpha)
    idx = _WARP_CACHE[key]
    if idx is None:
        return P
    i0, frac = idx
    return P[:, i0] * (1.0 - frac)[None, :] + P[:, i0 + 1] * frac[None, :]


def stft_power(pcm_i16, preemph=False):
    x = np.asarray(pcm_i16, dtype=np.float32) / 32768.0
    if preemph:
        x = np.concatenate([x[:1], x[1:] - 0.97 * x[:-1]])
    if len(x) < 16:
        x = np.pad(x, (0, 16 - len(x)))
    # center pad so short 100 ms segments yield >= 10 frames
    pad = WIN // 2
    if len(x) > pad:
        xp = np.pad(x, (pad, pad), mode='reflect')
    else:
        xp = np.pad(x, (pad, pad), mode='constant')
    sw = np.lib.stride_tricks.sliding_window_view(xp, WIN)[::HOP]
    spec = np.fft.rfft(sw.astype(np.float32) * _WIN[None, :], n=NFFT, axis=1)
    return (spec.real ** 2 + spec.imag ** 2).astype(np.float32)


def _trim_edges(P, trim_db=35.0):
    """Trim leading/trailing low-energy frames relative to the frame maximum."""
    if len(P) <= 3:
        return P
    pw = P.sum(axis=1)
    mx = float(pw.max())
    if mx <= 1e-12:
        return P
    thr = mx * (10.0 ** (-trim_db / 10.0))
    act = np.flatnonzero(pw >= thr)
    if len(act) < max(3, int(0.4 * len(P))):
        return P
    a, b = int(act[0]), int(act[-1]) + 1
    return P[a:b]


def logmel_frames(pcm_i16, alpha=1.0, trim=True, preemph=False):
    P = stft_power(pcm_i16, preemph=preemph)
    if trim:
        P = _trim_edges(P, 35.0)
    P = warp_power(P, alpha)
    mel = P @ MEL_FB.T
    # natural log with small floor; also cap tiny negative from float noise
    return np.log(np.maximum(mel, 0.0) + 1e-8).astype(np.float32)


_DCT_CACHE = {}
def dct_matrix(n_out=13, n_in=NBANDS):
    key = (n_out, n_in)
    if key not in _DCT_CACHE:
        k = np.arange(n_out)[:, None]
        n = np.arange(n_in)[None, :]
        D = np.cos(math.pi * k * (n + 0.5) / n_in)
        D[0] *= math.sqrt(1.0 / n_in)
        D[1:] *= math.sqrt(2.0 / n_in)
        _DCT_CACHE[key] = D.astype(np.float32)
    return _DCT_CACHE[key]


def _delta(X, N=2):
    T = len(X)
    if T == 0:
        return X
    t = np.arange(T)
    denom = 2.0 * sum(i * i for i in range(1, N + 1))
    out = np.zeros_like(X)
    for i in range(-N, N + 1):
        idx = np.clip(t + i, 0, T - 1)
        out += i * X[idx]
    return out / denom


def _cmvn(X):
    if len(X) <= 1:
        return np.zeros_like(X)
    mu = X.mean(axis=0, keepdims=True)
    sd = X.std(axis=0, keepdims=True)
    return (X - mu) / (sd + 1e-4)


def _resample_frames(X, n_frames):
    T = len(X)
    if T == n_frames:
        return X.astype(np.float32)
    if T == 1:
        return np.repeat(X, n_frames, axis=0).astype(np.float32)
    pos = np.linspace(0.0, T - 1, n_frames)
    i0 = np.floor(pos).astype(np.int32)
    i0 = np.clip(i0, 0, T - 2)
    fr = (pos - i0).astype(np.float32)
    return (X[i0] * (1.0 - fr)[:, None] + X[i0 + 1] * fr[:, None]).astype(np.float32)


def extract_seq_feat(pcm_i16, source='logmel', alpha=1.0, n_frames=16,
                     cmvn=True, trim=True, preemph=False, delta=True, mfcc13=True):
    """Candidate A (logmel24) / B (MFCC13 + Δ) sequence feature (n_frames, D)."""
    L = logmel_frames(pcm_i16, alpha=alpha, trim=trim, preemph=preemph)
    if source == 'logmel':
        X = L
    elif source == 'mfcc':
        k = 13 if mfcc13 else NBANDS
        X = L @ dct_matrix(k, NBANDS).T
        if delta:
            X = np.concatenate([X, _delta(X, 2)], axis=1)
    else:
        raise ValueError(source)
    if cmvn:
        X = _cmvn(X)
    return _resample_frames(X, n_frames)


def _segment_ids(T, split):
    idx = np.arange(T)
    if split == 'count3':
        seg = np.zeros(T, dtype=np.int8)
        for s, part in enumerate(np.array_split(idx, 3)):
            seg[part] = s
        return seg
    if T < 3:
        return None
    pos = idx.astype(np.float64) / max(1, T - 1)
    if split == 'time3':
        seg = np.digitize(pos, (1.0 / 3.0, 2.0 / 3.0)).astype(np.int8)
    elif split == 'dur25':
        seg = np.digitize(pos, (0.25, 0.75)).astype(np.int8)
    else:
        raise ValueError(split)
    if any(int((seg == s).sum()) == 0 for s in (0, 1, 2)):
        return None
    return seg


def extract_summary_feat(pcm_i16, source='mfcc', split='count3', content='mean',
                         alpha=1.0, cmvn=False, trim=True, preemph=False,
                         delta_src=True, mfcc13=True):
    """Candidate C: 3-segment onset/vowel/coda summary vector."""
    L = logmel_frames(pcm_i16, alpha=alpha, trim=trim, preemph=preemph)
    if source == 'logmel':
        X = L
    elif source == 'mfcc':
        k = 13 if mfcc13 else NBANDS
        X = L @ dct_matrix(k, NBANDS).T
        if delta_src:
            X = np.concatenate([X, _delta(X, 2)], axis=1)
    else:
        raise ValueError(source)
    if cmvn:
        X = _cmvn(X)
    seg = _segment_ids(len(X), split)
    if seg is None:
        seg = np.zeros(len(X), dtype=np.int8)
        for s, part in enumerate(np.array_split(np.arange(len(X)), 3)):
            seg[part] = s
    means = np.stack([X[seg == s].mean(axis=0) for s in (0, 1, 2)], axis=0)
    if content == 'mean':
        v = means.reshape(-1)
    elif content == 'mean_delta':
        v = np.concatenate([means.reshape(-1), means[1] - means[0], means[2] - means[1]])
    elif content == 'mean_std':
        stds = np.stack([X[seg == s].std(axis=0) if (seg == s).sum() > 1
                         else np.zeros(X.shape[1], dtype=np.float32) for s in (0, 1, 2)], axis=0)
        v = np.concatenate([means.reshape(-1), stds.reshape(-1)])
    else:
        raise ValueError(content)
    return v.astype(np.float32)


# ---------------------------------------------------------------------------
# scoring
# ---------------------------------------------------------------------------
def dtw_score_matrix(G, Q, metric='l2', norm_path=True, batch=32, progress=False):
    """Batched DTW distance matrix (Nq, M).

    G: (M,T,D) float32 gallery templates; Q: (Nq,T,D) float32 queries.
    Local cost: squared Euclidean ('l2') or cosine distance ('cos').
    DP steps: (1,0),(0,1),(1,1). Returns path-normalized DTW cost if norm_path.
    """
    G = np.asarray(G, dtype=np.float32)
    Q = np.asarray(Q, dtype=np.float32)
    M, T, D = G.shape
    if Q.shape[1] != T:
        raise ValueError('sequence length mismatch')
    N = Q.shape[0]
    if metric == 'cos':
        Gn = G / (np.linalg.norm(G, axis=2, keepdims=True) + 1e-8)
        Qn = Q / (np.linalg.norm(Q, axis=2, keepdims=True) + 1e-8)
    else:
        Gn = G
        Qn = Q
        Gsq = (G * G).sum(axis=2)   # (M,T)
        Qsq = (Q * Q).sum(axis=2)   # (N,T)
    Gflat = Gn.reshape(M * T, D).T  # (D, M*T)
    out = np.empty((N, M), dtype=np.float32)
    for s in range(0, N, batch):
        e = min(N, s + batch)
        b = e - s
        C = np.empty((b, T, T, M), dtype=np.float32)
        for tq in range(T):
            dot = Qn[s:e, tq, :] @ Gflat          # (b, M*T)
            dot = dot.reshape(b, M, T).transpose(0, 2, 1)  # (b, Tg, M)
            if metric == 'cos':
                C[:, tq, :, :] = 1.0 - dot
            else:
                C[:, tq, :, :] = (Qsq[s:e, tq][:, None, None] +
                                  Gsq.T[None, :, :] - 2.0 * dot)
        dp = np.empty_like(C)
        pl = np.empty_like(C) if norm_path else None
        dp[:, 0, 0, :] = C[:, 0, 0, :]
        if norm_path:
            pl[:, 0, 0, :] = 1.0
        INF = np.float32(1e30)
        for i in range(T):
            for j in range(T):
                if i == 0 and j == 0:
                    continue
                if i > 0 and j > 0:
                    cand = np.stack([dp[:, i - 1, j - 1, :],
                                     dp[:, i - 1, j, :],
                                     dp[:, i, j - 1, :]], axis=0)
                    if norm_path:
                        lens = np.stack([pl[:, i - 1, j - 1, :],
                                         pl[:, i - 1, j, :],
                                         pl[:, i, j - 1, :]], axis=0)
                elif i > 0:
                    cand = dp[:, i - 1, j, :][None, :, :]
                    if norm_path:
                        lens = pl[:, i - 1, j, :][None, :, :]
                else:
                    cand = dp[:, i, j - 1, :][None, :, :]
                    if norm_path:
                        lens = pl[:, i, j - 1, :][None, :, :]
                k = np.argmin(cand, axis=0)
                best = np.take_along_axis(cand, k[None, :, :], axis=0)[0]
                dp[:, i, j, :] = best + C[:, i, j, :]
                if norm_path:
                    bl = np.take_along_axis(lens, k[None, :, :], axis=0)[0]
                    pl[:, i, j, :] = bl + 1.0
        sc = dp[:, T - 1, T - 1, :]
        if norm_path:
            sc = sc / np.maximum(pl[:, T - 1, T - 1, :], 1.0)
        out[s:e] = sc
        if progress and ((s // batch) % 8 == 0):
            print(f'    dtw {e}/{N}', flush=True)
    return out


def summary_score_matrix(G, Q, metric='l2', standardize=True):
    G = np.asarray(G, dtype=np.float32)
    Q = np.asarray(Q, dtype=np.float32)
    if metric == 'cos':
        Gn = G / (np.linalg.norm(G, axis=1, keepdims=True) + 1e-8)
        Qn = Q / (np.linalg.norm(Q, axis=1, keepdims=True) + 1e-8)
        return 1.0 - Qn @ Gn.T
    if metric == 'l2':
        if standardize:
            mu = G.mean(axis=0, keepdims=True)
            sd = G.std(axis=0, keepdims=True) + 1e-4
            G = (G - mu) / sd
            Q = (Q - mu) / sd
        # squared euclidean, batch to bound memory
        Gs = (G * G).sum(axis=1)
        Qs = (Q * Q).sum(axis=1)
        D = Qs[:, None] + Gs[None, :] - 2.0 * (Q @ G.T)
        return np.maximum(D, 0.0) / G.shape[1]
    raise ValueError(metric)


# ---------------------------------------------------------------------------
# metrics
# ---------------------------------------------------------------------------
def topk_from_dist(D, truths, ks=(1, 5)):
    """D (N,M) distance matrix; truths (N,) gallery indices. Returns bool arrays."""
    N, M = D.shape
    res = {k: np.zeros(N, dtype=bool) for k in ks}
    for i in range(N):
        # argpartition for small M; exact order for top5
        if M <= 64:
            order = np.argsort(D[i])
        else:
            kk = max(ks)
            part = np.argpartition(D[i], kk - 1)[:kk]
            order = part[np.argsort(D[i, part])]
        for k in ks:
            res[k][i] = bool(np.any(order[:min(k, len(order))] == truths[i]))
    return res


def mcnemar_exact(fixed, broken):
    n = int(fixed) + int(broken)
    if n == 0:
        return 1.0
    k = min(int(fixed), int(broken))
    p = 2.0 * sum(math.comb(n, i) for i in range(0, k + 1)) / (2.0 ** n)
    return min(1.0, p)


def pct(a, b):
    return round(100.0 * float(a) / float(b), 2) if b else 0.0


def skill_metrics(D, truths, dev_idx=None, test_idx=None, cross_mask=None, prefix=''):
    """Return top1/top5 (+MRR) for all and dev/test/cross subsets."""
    N = len(truths)
    ok = topk_from_dist(D, truths, ks=(1, 5))
    # rank of the truth for every query (0-based), for MRR tie-breaks
    ranks = np.empty(N, dtype=np.int32)
    for i in range(N):
        ranks[i] = int(np.sum(D[i] < D[i, truths[i]]))
    rrs = 1.0 / (ranks + 1.0)
    out = {}
    def pack(mask):
        n = int(mask.sum())
        if n == 0:
            return {'n': 0, 'top1_pct': 0.0, 'top5_pct': 0.0, 'top1_n': 0, 'top5_n': 0,
                    'mrr': 0.0, 'mean_rank': 0.0}
        return {'n': n,
                'top1_n': int(ok[1][mask].sum()), 'top1_pct': pct(ok[1][mask].sum(), n),
                'top5_n': int(ok[5][mask].sum()), 'top5_pct': pct(ok[5][mask].sum(), n),
                'mrr': round(float(rrs[mask].mean()), 4),
                'mean_rank': round(float(ranks[mask].mean()), 2)}
    allm = np.ones(N, dtype=bool)
    out['all'] = pack(allm)
    if dev_idx is not None:
        m = np.zeros(N, dtype=bool); m[dev_idx] = True
        out['dev'] = pack(m)
    if test_idx is not None:
        m = np.zeros(N, dtype=bool); m[test_idx] = True
        out['test'] = pack(m)
    if cross_mask is not None:
        out['cross_gender'] = pack(cross_mask)
        # same-gender complement
        out['same_gender'] = pack(~cross_mask)
    out['correct_top1'] = ok[1]
    out['correct_top5'] = ok[5]
    return out


def compare_pair(new_ok, base_ok, mask=None):
    if mask is not None:
        new_ok = new_ok[mask]; base_ok = base_ok[mask]
    fixed = int(np.sum(new_ok & ~base_ok))
    broken = int(np.sum(~new_ok & base_ok))
    return {'n': int(len(new_ok)), 'fixed': fixed, 'broken': broken,
            'mcnemar_p': round(mcnemar_exact(fixed, broken), 5),
            'delta_pp': round(float(100.0 * (new_ok.mean() - base_ok.mean())), 2)
                        if len(new_ok) else 0.0}


# ---------------------------------------------------------------------------
# feature matrix builders (cached in memory per call site)
# ---------------------------------------------------------------------------
def seq_matrix(gallery, queries, clips, **feat_kw):
    G = np.stack([extract_seq_feat(seg_pcm(clips, g['rec']), **feat_kw) for g in gallery])
    Q = np.stack([extract_seq_feat(seg_pcm(clips, q['rec']), **feat_kw) for q in queries])
    return G.astype(np.float32), Q.astype(np.float32)


def summary_matrix(gallery, queries, clips, **feat_kw):
    G = np.stack([extract_summary_feat(seg_pcm(clips, g['rec']), **feat_kw) for g in gallery])
    Q = np.stack([extract_summary_feat(seg_pcm(clips, q['rec']), **feat_kw) for q in queries])
    return G.astype(np.float32), Q.astype(np.float32)


def gallery_bytes(kind, feat_kw, M):
    """Gallery template storage estimate (raw float16 template bytes)."""
    if kind == 'seq':
        T = feat_kw.get('n_frames', 16)
        D = NBANDS if feat_kw.get('source') == 'logmel' else (13 if feat_kw.get('mfcc13', True) else 24) * (2 if feat_kw.get('delta', True) else 1)
        per = T * D * 2
    elif kind == 'summary':
        src = feat_kw.get('source', 'mfcc')
        D0 = NBANDS if src == 'logmel' else (13 if feat_kw.get('mfcc13', True) else 24) * (2 if feat_kw.get('delta_src', True) else 1)
        c = feat_kw.get('content', 'mean')
        mult = {'mean': 3, 'mean_delta': 5, 'mean_std': 6}[c]
        per = D0 * mult * 2
    else:
        per = 0
    return {'per_template_bytes': int(per), 'M': int(M), 'total_bytes': int(per * M),
            'total_kb': round(per * M / 1024.0, 1)}


# ---------------------------------------------------------------------------
# Baseline Rank15 path (existing confirmed r4_best; imported lazily)
# ---------------------------------------------------------------------------
def baseline_rank15_eval(gallery, queries, clips, topk=96):
    """Replicates axis2_human_human.score_query for a given human split."""
    for p in (str(HERE.parent / 'real-human-smoke'),
              str(HERE.parent / 'real-human-stream-remix'),
              str(HERE.parent / 'speech-sep-light'),
              str(HERE.parent / 'rank15-round10'),
              str(HERE.parent / 'rank15-expansion')):
        if p not in sys.path:
            sys.path.insert(0, p)
    import smoke_lib as SL
    core, r3, r4 = SL.core, SL.r3, SL.r4
    codes_list = [core.sketch(seg_pcm_padded(clips, g['rec']).tobytes()) for g in gallery]
    g48 = np.array([r3._resample(c, 48) for c in codes_list], dtype=np.uint16)
    refs = r4.feat_from_codes(g48, 'rankprof_cmvn')
    norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32)
    g32 = np.array([r3._resample(c, 32) for c in codes_list], dtype=np.uint16)
    M = len(codes_list)
    lidx = {g['cp']: i for i, g in enumerate(gallery)}
    truths = np.array([lidx[q['cp']] for q in queries], dtype=np.int32)
    N = len(queries)
    ok1 = np.zeros(N, dtype=bool); ok5 = np.zeros(N, dtype=bool)
    rec = np.zeros(N, dtype=bool)
    for qi, q in enumerate(queries):
        codes = core.sketch(seg_pcm_padded(clips, q['rec']).tobytes())
        q32 = r3._resample(codes, 32)
        d = core.POPCOUNT[np.bitwise_xor(g32, q32)].sum(axis=1, dtype=np.int32)
        k = min(topk, M)
        cut = int(np.partition(d, k - 1)[k - 1])
        sel = np.flatnonzero(d <= cut).astype(np.int32)
        q48 = r3._resample(codes, 48)
        qf = r4.feat_from_codes(q48, 'rankprof_cmvn')
        qn = np.einsum('ik,ik->i', qf, qf).astype(np.float32)
        C = r4.feat_cost(qf, refs[sel], 'huber', 1.0, qn, norms[sel])
        C = C + np.float32(0.5) * r4._setrank_fast(q48, g48[sel], 2.0)
        sc = r4.fast_dtw(C, SL.SPEC, 48).astype(np.float32)
        truth = truths[qi]
        rec[qi] = bool(np.any(sel == truth))
        order = np.argsort(sc)
        if rec[qi]:
            ok1[qi] = bool(sel[order[0]] == truth)
            ok5[qi] = bool(np.any(sel[order[:5]] == truth))
    return {'truths': truths, 'rec': rec, 'correct_top1': ok1, 'correct_top5': ok5,
            'shortlist_recall_pct': pct(rec.sum(), N), 'M': M}
