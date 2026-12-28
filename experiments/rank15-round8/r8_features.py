#!/usr/bin/env python3
"""Rank15 round-8 F3 first-rise spectrum features — anchor definitions and extraction.

Feature block F3 (same 4 numbers as round-7):
  hb47          fraction of band energy in bands 4-7 (2647-11197 Hz)
  hb57          fraction of band energy in bands 5-7 (3557-11197 Hz)
  centroid_khz  band-energy weighted centroid (kHz)
  tilt_db_oct   log band energy vs log centre frequency slope (dB/oct)

The *anchor* (which frames of the 512/160 Hann frame grid supply the band
energies) is what round-7 showed to be decisive.  Five anchors are extracted:

  A_padgrid    padding-grid frames t0, t0+1  (first above-POWER_FLOOR frames of
               the zero-padded audio grid; includes the pad/window overlap —
               round-7 "A", negative control)
  C_onset01    pad-stripped speech grid, frames 0 and 1 (anchored at the first
               non-zero sample; round-7 "C", the main body extractor)
  C_above      pad-stripped speech grid, first above-floor frames t0, t0+1
               (identical to round-7 r7_features.extract_features F3)
  B_rise       pad-stripped speech grid, average of frames t10..t90 (10%..90%
               of peak frame power; round-7 "B")
  L0_zerobase  LEADING-MARGIN ZERO-START anchor (user's original request):
               the pre-rise leading margin's per-band energy (mean of speech
               frames before t10) is subtracted from the onset frames
               t0, t0+1 (clipped at 0), i.e. the baseline/noise floor just
               before the first rise is set to zero and only the energy above
               that zero reference is described.

All features are computed on the rate-1 base PCM (speed 160 wpm) unless the
gen2 database (speed 120/200 wpm independent realisation) is passed.

Subcommands:
  base     extract base features -> work/feat_base.npz (+ work/feat_meta.json)
  gen2     extract gen2 features -> work/feat_gen2.npz
  stats    anchor descriptive stats + LOVO (leave-one-vowel-out) onset acc
  latency  per-obs extraction time (us) for each anchor
No arguments -> usage.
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
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
R4 = pathlib.Path(str(EXP / 'rank15-expansion'))
sys.path.insert(0, str(R4))
import rank15_core as core  # noqa: E402

N, HOP = core.N, core.HOP
POWER_FLOOR = core.POWER_FLOOR
HANN = core.HANN
BAND_BINS = core.BAND_BINS
BAND_CENTER = np.array([0.5 * (core.EDGES[b] + core.EDGES[b + 1]) for b in range(8)], dtype=np.float64)

ANCHORS = ('A_padgrid', 'C_onset01', 'C_above', 'B_rise', 'L0_zerobase')
FEATS = ('hb47', 'hb57', 'centroid_khz', 'tilt_db_oct')
CORE3 = (0, 2, 3)  # hb47, centroid_khz, tilt_db_oct (round-7 CORE F3_spectrum block)
BASE_DB = WORK / 'r8_base.sqlite'
GEN2_DB = WORK / 'r8_gen2.sqlite'
GEN2_SPEEDS = ('120', '200')


def frame_powers(x):
    L = len(x)
    if L < N:
        seg = np.zeros(N, dtype=np.float64)
        seg[:L] = x
        return np.array([float(np.dot(seg, seg))])
    n = (L - N) // HOP + 1
    idx = (np.arange(n)[:, None] * HOP + np.arange(N)[None, :])
    fr = x[idx]
    return np.einsum('ij,ij->i', fr, fr)


def band_energies(x, max_frames=None):
    """(F, 8) band energies of every 512/160 Hann frame of x (pad as needed)."""
    L = len(x)
    if L < N:
        seg = np.zeros(N, dtype=np.float64)
        seg[:L] = x
        x = seg
        L = N
    n = (L - N) // HOP + 1
    if max_frames is not None:
        n = min(n, max_frames)
    idx = (np.arange(n)[:, None] * HOP + np.arange(N)[None, :])
    fr = x[idx] * HANN[None, :]
    spec = np.fft.rfft(fr, axis=1)
    en = spec.real * spec.real + spec.imag * spec.imag
    out = np.empty((n, 8), dtype=np.float64)
    for b in range(8):
        out[:, b] = en[:, BAND_BINS[b]].sum(axis=1)
    return out


def _spectrum_feats(be_frames):
    """be_frames: (k, 8) band energies of the anchor frames (round-7 arithmetic:
    hb47/hb57/centroid from the mean of per-frame *fractions*, tilt from the
    mean of band energies) -> (hb47, hb57, centroid_khz, tilt_db_oct)."""
    be_frames = np.atleast_2d(be_frames)
    tot = be_frames.sum(axis=1)
    ok = np.isfinite(tot) & (tot > 1e-30)
    if not ok.any():
        return np.zeros(4, dtype=np.float64)
    frs = be_frames[ok] / tot[ok, None]
    fr = frs.mean(axis=0)
    be = be_frames[ok].mean(axis=0)
    hb47 = float(fr[4:].sum())
    hb57 = float(fr[5:].sum())
    cen = float((fr * BAND_CENTER).sum() / 1000.0)
    lx = np.log10(BAND_CENTER)
    ly = np.log10(be + 1e-30)
    lx0 = lx - lx.mean()
    tilt = float((lx0 * (ly - ly.mean())).sum() / (lx0 * lx0).sum() * 10.0)
    return np.array([hb47, hb57, cen, tilt], dtype=np.float64)


def extract_anchor_features(pcm_i16, want=ANCHORS):
    """pcm_i16: padded 16 kHz s16le bytes -> {anchor: (4,) feats}, plus meta dict."""
    x = np.frombuffer(pcm_i16, dtype='<i2').astype(np.float64) / 32768.0
    out = {a: np.zeros(4, dtype=np.float64) for a in want}
    meta = {'t0': 0, 't10': 0, 't90': 0, 'F': 0, 'baseline_rel': 0.0, 'base_zero': True}
    nz = np.flatnonzero(x != 0)
    if len(nz) == 0:
        return out, meta
    speech = x[nz[0]:nz[-1] + 1]
    p = frame_powers(speech)
    F = len(p)
    pmax = float(p.max())
    meta['F'] = int(F)
    if pmax <= 0:
        return out, meta
    above = np.flatnonzero(p >= POWER_FLOOR)
    t0 = int(above[0]) if len(above) else 0
    t10 = int(np.flatnonzero(p >= 0.1 * pmax)[0])
    t90 = int(np.flatnonzero(p >= 0.9 * pmax)[0])
    meta.update({'t0': t0, 't10': t10, 't90': t90})
    maxf = max(t90 + 3, t0 + 3, 4)
    be = band_energies(speech, max_frames=min(F, maxf))
    Fb = len(be)
    j1 = min(t0 + 1, Fb - 1)
    if 'C_above' in want:
        out['C_above'] = _spectrum_feats(be[[t0, j1]])
    if 'C_onset01' in want:
        out['C_onset01'] = _spectrum_feats(be[[0, min(1, Fb - 1)]])
    if 'B_rise' in want:
        lo, hi = min(t10, Fb - 1), min(max(t90, t10), Fb - 1)
        out['B_rise'] = _spectrum_feats(be[lo:hi + 1])
    if 'A_padgrid' in want:
        p_pad = frame_powers(x)
        above_pad = np.flatnonzero(p_pad >= POWER_FLOOR)
        tp = int(above_pad[0]) if len(above_pad) else 0
        be_pad = band_energies(x, max_frames=min(len(p_pad), tp + 3))
        tp = min(tp, len(be_pad) - 1)
        tp1 = min(tp + 1, len(be_pad) - 1)
        out['A_padgrid'] = _spectrum_feats(be_pad[[tp, tp1]])
    if 'L0_zerobase' in want:
        # leading-margin zero-start: subtract the pre-rise margin baseline
        if t10 > 0:
            b = be[:min(t10, Fb)].mean(axis=0)
        else:
            b = np.zeros(8, dtype=np.float64)
        meta['baseline_rel'] = float(b.sum() / (pmax + 1e-30))
        meta['base_zero'] = bool(b.sum() <= 0.0)
        delta = np.maximum(be[[t0, j1]] - b[None, :], 0.0)
        out['L0_zerobase'] = _spectrum_feats(delta)
    return out, meta


def _labels():
    c = sqlite3.connect(str(BASE_DB))
    labels = [r[0] for r in c.execute('SELECT DISTINCT codepoint FROM base ORDER BY codepoint')]
    c.close()
    return labels


def load_base():
    c = sqlite3.connect(str(BASE_DB))
    rows = c.execute('SELECT codepoint, mode, pcm_z FROM base ORDER BY codepoint, mode').fetchall()
    c.close()
    return rows


def load_gen2():
    c = sqlite3.connect(str(GEN2_DB))
    rows = c.execute('SELECT codepoint, mode, speed, pcm_z FROM obs ORDER BY codepoint, mode, speed').fetchall()
    c.close()
    return rows


def cmd_base(a):
    rows = load_base()
    labels = sorted({r[0] for r in rows})
    lidx = {cp: i for i, cp in enumerate(labels)}
    modes = ('normal', 'whisper')
    arr = np.zeros((2, len(labels), len(ANCHORS), len(FEATS)), dtype=np.float32)
    bas = np.zeros((2, len(labels), 3), dtype=np.float64)  # baseline_rel, base_zero, t10
    t0 = time.perf_counter()
    for k, (cp, mode, pz) in enumerate(rows):
        pcm = zlib.decompress(pz)
        f, meta = extract_anchor_features(pcm)
        mi = modes.index(mode)
        li = lidx[cp]
        for ai, an in enumerate(ANCHORS):
            arr[mi, li, ai] = f[an]
        bas[mi, li] = (meta['baseline_rel'], float(meta['base_zero']), meta['t10'])
    print(f'base features {len(rows)} obs in {time.perf_counter() - t0:.1f}s')
    np.savez_compressed(WORK / 'feat_base.npz', feat=arr, baseline=bas)
    (WORK / 'feat_meta.json').write_text(json.dumps(
        {'labels': labels, 'anchors': list(ANCHORS), 'features': list(FEATS),
         'core3': [FEATS[i] for i in CORE3], 'modes': list(modes),
         'note': 'shape (2 modes, n_labels, n_anchors, 4 feats); base = speed 160 wpm padded PCM'},
        ensure_ascii=False, indent=1))
    print('saved work/feat_base.npz', arr.shape)


def cmd_gen2(a):
    rows = load_gen2()
    labels = sorted({r[0] for r in rows})
    lidx = {cp: i for i, cp in enumerate(labels)}
    modes = ('normal', 'whisper')
    speeds = list(GEN2_SPEEDS)
    arr = np.zeros((2, len(labels), len(speeds), len(ANCHORS), len(FEATS)), dtype=np.float32)
    bas = np.zeros((2, len(labels), len(speeds), 3), dtype=np.float64)
    t0 = time.perf_counter()
    for k, (cp, mode, sp, pz) in enumerate(rows):
        pcm = zlib.decompress(pz)
        f, meta = extract_anchor_features(pcm)
        mi = modes.index(mode)
        li = lidx[cp]
        si = speeds.index(sp)
        for ai, an in enumerate(ANCHORS):
            arr[mi, li, si, ai] = f[an]
        bas[mi, li, si] = (meta['baseline_rel'], float(meta['base_zero']), meta['t10'])
    print(f'gen2 features {len(rows)} obs in {time.perf_counter() - t0:.1f}s')
    np.savez_compressed(WORK / 'feat_gen2.npz', feat=arr, baseline=bas)
    print('saved work/feat_gen2.npz', arr.shape)


def lovo_centroid_acc(X, init_idx, vowel_idx, n_cls=19):
    """Leave-one-vowel-out nearest centroid (z-scored globally)."""
    mu = X.mean(0)
    sd = X.std(0) + 1e-12
    Z = (X - mu) / sd
    correct = total = 0
    for v in sorted(set(vowel_idx.tolist())):
        te = vowel_idx == v
        tr = ~te
        cents, ok = [], []
        for c in range(n_cls):
            m = tr & (init_idx == c)
            if m.sum() == 0:
                continue
            cents.append(Z[m].mean(0))
            ok.append(c)
        cents = np.array(cents)
        ok = np.array(ok)
        d = ((Z[te][:, None, :] - cents[None, :, :]) ** 2).sum(-1)
        pred = ok[d.argmin(1)]
        correct += int((pred == init_idx[te]).sum())
        total += int(te.sum())
    return 100.0 * correct / total


def cmd_stats(a):
    meta = json.loads((WORK / 'feat_meta.json').read_text())
    labels = np.array(meta['labels'], dtype=np.int64)
    init_idx = (((labels - 0xAC00) // (21 * 28)) % 19).astype(np.int32)
    vowel_idx = (((labels - 0xAC00) // 28) % 21).astype(np.int32)
    coda_idx = ((labels - 0xAC00) % 28).astype(np.int32)
    z = np.load(WORK / 'feat_base.npz')
    arr, bas = z['feat'], z['baseline']
    out = {'schema': 'rank15-round8-featstats-v1', 'lovo_onset_acc': {}, 'baseline': {},
           'by_anchor_feature_mean_sd': {}}
    for mi, mode in enumerate(('normal', 'whisper')):
        out['lovo_onset_acc'][mode] = {}
        for ai, an in enumerate(ANCHORS):
            X = arr[mi, :, ai, :].astype(np.float64)
            for tag, sl in (('core3', list(CORE3)), ('all4', [0, 1, 2, 3]),
                            ('hb47', [0]), ('hb57', [1]), ('centroid', [2]), ('tilt', [3])):
                out['lovo_onset_acc'][mode][f'{an}:{tag}'] = round(
                    lovo_centroid_acc(X[:, sl], init_idx, vowel_idx), 2)
        out['baseline'][mode] = {
            'nonzero_baseline_labels': int((bas[mi, :, 1] == 0).sum()),
            'baseline_rel_mean': round(float(bas[mi, :, 0].mean()), 5),
            'baseline_rel_p50': round(float(np.median(bas[mi, :, 0])), 5),
            'baseline_rel_p95': round(float(np.percentile(bas[mi, :, 0], 95)), 5),
            't10_mean': round(float(bas[mi, :, 2].mean()), 2),
        }
        out['by_anchor_feature_mean_sd'][mode] = {}
        for ai, an in enumerate(ANCHORS):
            X = arr[mi, :, ai, :].astype(np.float64)
            out['by_anchor_feature_mean_sd'][mode][an] = {
                FEATS[j]: [round(float(X[:, j].mean()), 4), round(float(X[:, j].std()), 4)]
                for j in range(4)}
    z2 = np.load(WORK / 'feat_gen2.npz')
    g2 = z2['feat']
    out['gen2_baseline'] = {}
    for mi, mode in enumerate(('normal', 'whisper')):
        out['gen2_baseline'][mode] = {}
        for si, sp in enumerate(GEN2_SPEEDS):
            b = z2['baseline'][mi, :, si]
            out['gen2_baseline'][mode][sp] = {
                'nonzero_baseline_labels': int((b[:, 1] == 0).sum()),
                'baseline_rel_mean': round(float(b[:, 0].mean()), 5),
                't10_mean': round(float(b[:, 2].mean()), 2)}
    (HERE / 'r8-feature-stats.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('LOVO onset acc (19 classes, chance 5.26%):')
    for mode in ('normal', 'whisper'):
        print(' ', mode)
        for an in ANCHORS:
            print('   ', an, {k.split(":")[1]: v for k, v in out['lovo_onset_acc'][mode].items()
                              if k.startswith(an + ':')})
    print('baseline:', json.dumps(out['baseline'], ensure_ascii=False))
    print('gen2 baseline:', json.dumps(out['gen2_baseline'], ensure_ascii=False))


def cmd_latency(a):
    rows = load_base()[:400]
    pcm = [zlib.decompress(r[2]) for r in rows]
    out = {}
    for ai, an in enumerate(ANCHORS):
        t0 = time.perf_counter()
        for p in pcm:
            extract_anchor_features(p, want=(an,))
        dt = (time.perf_counter() - t0) / len(pcm)
        out[an] = round(dt * 1e6, 1)
    t0 = time.perf_counter()
    for p in pcm:
        extract_anchor_features(p, want=ANCHORS)
    out['all5_anchors'] = round((time.perf_counter() - t0) / len(pcm) * 1e6, 1)
    t0 = time.perf_counter()
    for p in pcm:
        x = np.frombuffer(p, dtype='<i2')
        core.sketch(p)
    out['production_sketch'] = round((time.perf_counter() - t0) / len(pcm) * 1e6, 1)
    print(json.dumps(out, indent=1))
    (HERE / 'r8-latency.json').write_text(json.dumps(out, indent=1))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['base', 'gen2', 'stats', 'latency'])
    a = ap.parse_args()
    if a.cmd == 'base':
        cmd_base(a)
    elif a.cmd == 'gen2':
        cmd_gen2(a)
    elif a.cmd == 'stats':
        cmd_stats(a)
    elif a.cmd == 'latency':
        cmd_latency(a)


if __name__ == '__main__':
    main()
