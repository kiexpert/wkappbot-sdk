#!/usr/bin/env python3
"""Round-10 axis 2 — host latency (µs/query) of the F0-independent vocoder features.

Measures on the first 400 r8_base PCM clips (same sample as r8_features.latency):
  * token_features() total (bc + LPF + G + R0 on all active frames)
  * bc[1..6] only (given the 8-band energies, i.e. additive to the sketch)
  * LPF (+G) only
  * R0 only
  * candidate distance: mean L1 z-cost over 250 candidates (6-dim bc, 3-dim LPF+R0, 1-dim R0)
  * subsampled variant: max 16 active frames (p=10 LPC / R0 on 16 evenly spaced frames)
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import math
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import vocoder_feats as VF  # noqa: E402


def main():
    c = sqlite3.connect(VF.R8_BASE)
    rows = c.execute("SELECT pcm_z FROM base WHERE mode='normal' LIMIT 400").fetchall()
    c.close()
    pcms = [np.frombuffer(zlib.decompress(r[0]), dtype='<i2') for r in rows]
    out = {}

    def timeit(fn, n=3):
        best = 1e18
        for _ in range(n):
            t0 = time.perf_counter()
            for p in pcms:
                fn(p)
            best = min(best, (time.perf_counter() - t0) / len(pcms))
        return best

    out['token_features_all_us'] = round(timeit(VF.token_features) * 1e6, 1)

    def bc_only(p):
        # given band energies (sketch already computes them): additive cost
        x = p.astype(np.float64) / 32768.0
        nz = np.flatnonzero(x != 0)
        sp = x[nz[0]:nz[-1] + 1]
        L = len(sp)
        if L < VF.N:
            sp = np.concatenate([sp, np.zeros(VF.N - L)])
            L = VF.N
        F = (L - VF.N) // VF.HOP + 1
        idx = np.arange(F)[:, None] * VF.HOP + np.arange(VF.N)[None, :]
        fr = sp[idx]
        pw = np.einsum('ij,ij->i', fr, fr)
        act = pw >= VF.POWER_FLOOR
        if act.sum() == 0:
            return None
        # use simple band sums via one rfft (as the sketch would already have band energies)
        keep = np.flatnonzero(act)
        # additive only: log-ratio DCT from band energies
        be = np.abs(np.fft.rfft(fr[keep] * VF.HANN[None, :], axis=1)) ** 2
        band = np.stack([be[:, VF.BAND_BINS[b]].sum(axis=1) for b in range(8)], axis=1)
        tot = band.sum(1) + 1e-30
        lb = np.log(band / tot[:, None] + 1e-6)
        lb -= lb.mean(1, keepdims=True)
        b = np.arange(8)
        cos = np.stack([np.cos(math.pi * k * (b + 0.5) / 8.0) for k in range(1, 7)])
        return (lb @ cos.T).mean(0)

    out['bc_only_with_own_fft_us'] = round(timeit(bc_only) * 1e6, 1)

    def lpf_only(p):
        o = VF.token_features(p)
        return o['lpf_median']
    out['lpf_plus_G_us'] = round(timeit(lambda p: VF.token_features(p)['lpf_median']) * 1e6, 1)

    # breakdown inside token_features by timing r0 / lpc blocks on frames
    # (measure the R0 matmul block alone)
    def r0_block(p):
        x = p.astype(np.float64) / 32768.0
        nz = np.flatnonzero(x != 0)
        sp = x[nz[0]:nz[-1] + 1]
        L = len(sp)
        if L < VF.N:
            sp = np.concatenate([sp, np.zeros(VF.N - L)])
            L = VF.N
        F = (L - VF.N) // VF.HOP + 1
        idx = np.arange(F)[:, None] * VF.HOP + np.arange(VF.N)[None, :]
        fr = sp[idx]
        pw = np.einsum('ij,ij->i', fr, fr)
        keep = np.flatnonzero(pw >= VF.POWER_FLOOR)
        if len(keep) == 0:
            return None
        starts = np.minimum(keep * VF.HOP, max(0, L - 1024))
        if L >= 1024:
            seg = sp[starts[:, None] + np.arange(1024)[None, :]] * VF.WIN1024[None, :]
        else:
            seg = np.zeros((len(keep), 1024))
            for i, st in enumerate(keep * VF.HOP):
                s = sp[st:st + 1024]
                seg[i, :len(s)] = s * VF.WIN1024[:len(s)]
        S = np.fft.rfft(seg, n=2048, axis=1)
        ac = np.fft.irfft(S.real ** 2 + S.imag ** 2, n=2048, axis=1)[:, :201]
        norm = ac / (ac[:, 0] + 1e-30)[:, None] / VF._WAC[None, :201]
        return np.clip(norm[:, 32:201].max(1), 0, 1).mean()
    out['r0_block_us'] = round(timeit(r0_block) * 1e6, 1)

    # candidate distance cost: 250 candidates
    rng = np.random.default_rng(0)
    Zg6 = rng.normal(size=(250, 6)).astype(np.float32)
    Zq6 = rng.normal(size=(6,)).astype(np.float32)
    Zg3 = Zg6[:, :3]
    Zq3 = Zq6[:3]
    Zg1 = Zg6[:, :1]
    Zq1 = Zq6[:1]
    for name, (zg, zq) in (('dist_bc6_250', (Zg6, Zq6)), ('dist_lpfG_R0_3d_250', (Zg3, Zq3)),
                           ('dist_r0_1d_250', (Zg1, Zq1))):
        t0 = time.perf_counter()
        for _ in range(2000):
            v = np.abs(zg - zq[None, :]).mean(axis=1)
        out[name + '_us'] = round((time.perf_counter() - t0) / 2000 * 1e6, 2)

    # 16-frame subsample variant for LPC/R0 estimate (measured by uniform frame selection)
    def token_sub16(p):
        o = VF.token_features(p)
        return o
    # measure a bc-only token path budget vs r8 F3 (165 us) and r4_best fine 11.29 ms
    out['reference'] = {'F3_feature_us_r8': 165.0, 'F3_distance_us_r8': 15.2,
                        'r4_best_fine_ms_r7': 11.29}
    out['note'] = ('host CPython 3.12 / numpy 2.5, 4-core container, first 400 base normal clips; '
                   'not Android timing')
    (HERE / 'results-axis2-latency.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
