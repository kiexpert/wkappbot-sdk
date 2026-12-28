#!/usr/bin/env python3
"""Round-11 axis 1 — 3-segment bc[1..6] + slope Δbc token features (time-aware bc).

Reuses the round-10 token feature definition (`vocoder_feats.token_features`):
  * pad-stripped speech grid (leading/trailing zero samples stripped), 512/160
    Hann frames, active frames = frame power >= rank15_core.POWER_FLOOR
    (optionally AND a VAD active-frame mask for noisy audio, as in r10).
  * per active frame: 8-band log-energy fraction DCT-II k=1..6 -> bc (6 floats)
    (c0 gain removed).

Round-10 reduced the active frames to one token mean `bc[1..6]` (6 floats),
discarding temporal structure.  Round-11 keeps the syllable time structure by
splitting the active frames into three segments (onset / vowel / coda):

  seg_bc    (18)  = [mean_bc(onset), mean_bc(vowel), mean_bc(coda)]
  delta_bc  (12)  = [mean_bc(vowel) - mean_bc(onset),
                     mean_bc(coda)  - mean_bc(vowel)]   (slope across segments)
  bc         (6)  = mean over all active frames (round-10 reference)

Segment definitions (dev-selected; all extracted):
  count3  active frames split into three equal-count thirds (by frame order)
  time3   active-frame span cut at 1/3, 2/3 of (frame index - first)/(last-first)
  energy3 cut at 1/3, 2/3 of cumulative active-frame power
  dur25   active-frame span cut at 1/4, 3/4 (onset 25% / vowel 50% / coda 25%)
If a split leaves an empty segment it falls back to count3.

Subcommands: extract base|gen2 | stats | latency
Outputs: work/seg_feat_base.npz / work/seg_feat_gen2.npz
  keys: labels, bc (2, n, [2], 6), and for each split:<name>_seg (…,18),
        <name>_delta (…,12).
"""

# No-argument run on a bare runner (numpy unavailable): nothing to benchmark here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see REPORT.md for the full commands')
            raise SystemExit(0)
import argparse
import json
import math
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(EXP / 'rank15-expansion'))
import rank15_core as core  # noqa: E402

N, HOP, SR = 512, 160, 16000
HANN = core.HANN
BAND_BINS = core.BAND_BINS
POWER_FLOOR = core.POWER_FLOOR

R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
R8_GEN2 = str(EXP / 'rank15-round8' / 'work' / 'r8_gen2.sqlite')

_B = np.arange(8)
COS_K = np.stack([np.cos(math.pi * k * (_B + 0.5) / 8.0) for k in range(1, 7)], axis=0)  # (6,8)
SPLITS = ('count3', 'time3', 'energy3', 'dur25')


def frame_bc_active(pcm_i16, frame_mask=None):
    """Return dict with per-active-frame bc (A,6), keep (A,), active power (A,)."""
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    x = pcm_i16.astype(np.float64) / 32768.0
    nz = np.flatnonzero(x != 0)
    if len(nz) == 0:
        return None
    speech = x[nz[0]:nz[-1] + 1]
    L = len(speech)
    if L < N:
        speech = np.concatenate([speech, np.zeros(N - L)])
        L = N
    F = (L - N) // HOP + 1
    idx = np.arange(F)[:, None] * HOP + np.arange(N)[None, :]
    fr = speech[idx]
    pw = np.einsum('ij,ij->i', fr, fr)
    if frame_mask is not None:
        fm = np.asarray(frame_mask, dtype=bool)
        if len(fm) >= F:
            act = fm[:F] & (pw >= POWER_FLOOR)
        else:
            act = pw >= POWER_FLOOR
    else:
        act = pw >= POWER_FLOOR
    if act.sum() == 0:
        act = pw > 0
    keep = np.flatnonzero(act)
    if len(keep) == 0:
        return None
    fr_a = fr[keep]
    spec = np.fft.rfft(fr_a * HANN[None, :], axis=1)
    en = spec.real * spec.real + spec.imag * spec.imag
    be = np.stack([en[:, BAND_BINS[b]].sum(axis=1) for b in range(8)], axis=1)
    rb = be / (be.sum(axis=1, keepdims=True) + 1e-30)
    lb = np.log(rb + 1e-6)
    lb = lb - lb.mean(axis=1, keepdims=True)
    c = lb @ COS_K.T                                   # (A, 6)
    return {'bc': c, 'keep': keep, 'pw': pw[keep], 'F': F}


def _seg_ids(keep, pw, split):
    A = len(keep)
    if A < 3:
        return None
    if split == 'count3':
        seg = np.empty(A, dtype=np.int8)
        for s, part in enumerate(np.array_split(np.arange(A), 3)):
            seg[part] = s
        return seg
    span = float(keep[-1] - keep[0])
    if span <= 0:
        return None
    pos = (keep - keep[0]) / span
    if split == 'time3':
        cuts = (1.0 / 3.0, 2.0 / 3.0)
        seg = np.digitize(pos, cuts).astype(np.int8)
    elif split == 'dur25':
        cuts = (0.25, 0.75)
        seg = np.digitize(pos, cuts).astype(np.int8)
    elif split == 'energy3':
        cum = np.cumsum(pw) / (pw.sum() + 1e-30)
        mid = cum - 0.5 * pw / (pw.sum() + 1e-30)
        seg = np.digitize(mid, (1.0 / 3.0, 2.0 / 3.0)).astype(np.int8)
    else:
        raise ValueError(split)
    if any(int((seg == s).sum()) == 0 for s in (0, 1, 2)):
        return None
    return seg


def token_seg_features(pcm_i16, frame_mask=None):
    """All split features for one clip.  Returns dict with bc + per-split arrays."""
    fa = frame_bc_active(pcm_i16, frame_mask=frame_mask)
    if fa is None:
        out = {'bc': np.zeros(6, dtype=np.float32)}
        for sp in SPLITS:
            out[sp + '_seg'] = np.zeros(18, dtype=np.float32)
            out[sp + '_delta'] = np.zeros(12, dtype=np.float32)
        out['n_active'] = 0
        return out
    c, keep, pw = fa['bc'], fa['keep'], fa['pw']
    out = {'bc': c.mean(axis=0).astype(np.float32), 'n_active': int(len(keep))}
    for sp in SPLITS:
        seg = _seg_ids(keep, pw, sp)
        if seg is None:
            seg = np.empty(len(keep), dtype=np.int8)
            for s, part in enumerate(np.array_split(np.arange(len(keep)), 3)):
                seg[part] = s
        m = np.stack([c[seg == s].mean(axis=0) for s in (0, 1, 2)], axis=0)  # (3,6)
        out[sp + '_seg'] = m.reshape(-1).astype(np.float32)
        out[sp + '_delta'] = np.concatenate([m[1] - m[0], m[2] - m[1]]).astype(np.float32)
    return out


def _extract(which):
    if which == 'base':
        path, sql = R8_BASE, 'SELECT codepoint, mode, pcm_z FROM base ORDER BY codepoint, mode'
    else:
        path, sql = R8_GEN2, 'SELECT codepoint, mode, speed, pcm_z FROM obs ORDER BY codepoint, mode, speed'
    c = sqlite3.connect(path)
    rows = c.execute(sql).fetchall()
    c.close()
    labels = sorted({r[0] for r in rows})
    lidx = {cp: i for i, cp in enumerate(labels)}
    t0 = time.time()
    if which == 'base':
        nsp = 1
        arrs = {'bc': np.zeros((2, len(labels), 6), dtype=np.float32)}
        for sp in SPLITS:
            arrs[sp + '_seg'] = np.zeros((2, len(labels), 18), dtype=np.float32)
            arrs[sp + '_delta'] = np.zeros((2, len(labels), 12), dtype=np.float32)
        na = np.zeros((2, len(labels)), dtype=np.int32)
        for cp, mode, pz in rows:
            pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
            o = token_seg_features(pcm)
            mi = 0 if mode == 'normal' else 1
            li = lidx[cp]
            for k in arrs:
                arrs[k][mi, li] = o[k]
            na[mi, li] = o['n_active']
        np.savez_compressed(WORK / 'seg_feat_base.npz', labels=np.array(labels, dtype=np.int64),
                            n_active=na, **arrs)
        print('base', arrs['bc'].shape, round(time.time() - t0, 1), 's')
    else:
        arrs = {'bc': np.zeros((2, len(labels), 2, 6), dtype=np.float32)}
        for sp in SPLITS:
            arrs[sp + '_seg'] = np.zeros((2, len(labels), 2, 18), dtype=np.float32)
            arrs[sp + '_delta'] = np.zeros((2, len(labels), 2, 12), dtype=np.float32)
        na = np.zeros((2, len(labels), 2), dtype=np.int32)
        speeds = ['120', '200']
        for cp, mode, sp_, pz in rows:
            pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
            o = token_seg_features(pcm)
            mi = 0 if mode == 'normal' else 1
            li = lidx[cp]
            si = speeds.index(sp_)
            for k in arrs:
                arrs[k][mi, li, si] = o[k]
            na[mi, li, si] = o['n_active']
        np.savez_compressed(WORK / 'seg_feat_gen2.npz', labels=np.array(labels, dtype=np.int64),
                            speeds=np.array(speeds), n_active=na, **arrs)
        print('gen2', arrs['bc'].shape, round(time.time() - t0, 1), 's')


def cmd_stats():
    fb = np.load(WORK / 'seg_feat_base.npz')
    fg = np.load(WORK / 'seg_feat_gen2.npz')
    out = {'n_labels': int(len(fb['labels'])), 'n_active': {
        'base_min': int(fb['n_active'].min()), 'base_p1': float(np.percentile(fb['n_active'], 1)),
        'base_lt3': int((fb['n_active'] < 3).sum()),
        'gen2_min': int(fg['n_active'].min()), 'gen2_lt3': int((fg['n_active'] < 3).sum())},
        'seg_mean_by_split': {}}
    for sp in SPLITS:
        seg = fb[sp + '_seg'].reshape(2, len(fb['labels']), 3, 6)
        out['seg_mean_by_split'][sp] = {
            'normal': [round(float(seg[0, :, s].mean()), 4) for s in range(3)],
            'whisper': [round(float(seg[1, :, s].mean()), 4) for s in range(3)]}
    # sanity: seg mean over splits should average to token mean bc
    b = fb['bc']
    seg3 = fb['count3_seg'].reshape(2, -1, 3, 6).mean(axis=2)
    out['count3_avg_vs_token_mean_max_abs'] = float(np.abs(seg3 - b).max())
    (HERE / 'r11-feature-stats.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print(json.dumps(out, ensure_ascii=False, indent=1))


def cmd_latency():
    c = sqlite3.connect(R8_BASE)
    rows = c.execute('SELECT pcm_z FROM base LIMIT 400').fetchall()
    c.close()
    pcms = [np.frombuffer(zlib.decompress(r[0]), dtype='<i2') for r in rows]
    out = {}
    t0 = time.perf_counter()
    for p in pcms:
        token_seg_features(p)
    out['token_seg_all_4splits_us'] = round((time.perf_counter() - t0) / len(pcms) * 1e6, 1)
    # single split cost (frame bc + one split)
    t0 = time.perf_counter()
    for p in pcms:
        fa = frame_bc_active(p)
        seg = _seg_ids(fa['keep'], fa['pw'], 'count3')
        m = np.stack([fa['bc'][seg == s].mean(axis=0) for s in (0, 1, 2)], axis=0)
        _ = np.concatenate([m[1] - m[0], m[2] - m[1]])
    out['token_seg_one_split_us'] = round((time.perf_counter() - t0) / len(pcms) * 1e6, 1)
    # gallery match cost: mean L1 over D dims vs 512 shortlist candidates per query
    rng = np.random.default_rng(0)
    for D in (6, 18, 30):
        Zg = rng.standard_normal((3256, D)).astype(np.float32)
        Zq = rng.standard_normal((512, D)).astype(np.float32)
        idx = np.arange(0, 3256, 6)[:512]
        t0 = time.perf_counter()
        for _ in range(200):
            C = np.abs(Zq[:, None, :] - Zg[idx][None, :, :]).mean(axis=2)
        dt = (time.perf_counter() - t0) / 200 / 512 * 1e6
        out[f'dist_512cand_D{D}_us_per_q'] = round(dt, 1)
        # full-gallery dense block cost (what the offline harness does per query)
        t0 = time.perf_counter()
        for _ in range(5):
            for a in range(0, 512, 128):
                C = np.abs(Zq[a:a + 128, None, :] - Zg[None, :, :]).mean(axis=2)
        dt2 = (time.perf_counter() - t0) / 5 / 512 * 1e6
        out[f'dense_3256_D{D}_us_per_q'] = round(dt2, 1)
    # storage: gallery float32 and int8-quantized
    out['storage_kb'] = {f'D{D}': {'float32_gallery_both_modes': round(D * 4 * 3256 * 2 / 1024, 1),
                                   'int8_gallery_both_modes': round(D * 3256 * 2 / 1024, 1)}
                         for D in (6, 18, 30)}
    print(json.dumps(out, indent=1))
    (HERE / 'results-axis1-latency.json').write_text(json.dumps(out, indent=1))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['extract', 'stats', 'latency'])
    ap.add_argument('which', nargs='?', default='base', choices=['base', 'gen2'])
    a = ap.parse_args()
    if a.cmd == 'extract':
        _extract(a.which)
    elif a.cmd == 'stats':
        cmd_stats()
    else:
        cmd_latency()


if __name__ == '__main__':
    main()
