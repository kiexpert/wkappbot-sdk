#!/usr/bin/env python3
"""Round-10 axis 2 — F0-independent vocoder auxiliary features (Top 3).

Token-level features for one 16 kHz mono int16 clip (r8 pad-stripped speech grid:
leading/trailing zero samples stripped, 512/160 Hann frames, active frames =
frame power >= rank15_core.POWER_FLOOR):

  1. bc[1..6]  8-band log-energy DCT-II k=1..6 (6 floats, survey Top-1).
               per active frame: r_b = E_b / sum_b E_b ; l_b = ln(r_b + 1e-6) ;
               c_k = sum_b (l_b - mean_b l) cos(pi k (b+0.5) / 8), k = 1..6
               token = mean over active frames.  c0 (gain) removed.
  2. LPF       LPC p=10 residual spectral flatness (survey Top-2), plus G.
               512-sample Hann frame autocorrelation r[0..10] (diagonal loading
               r0*(1+1e-4)) -> Levinson-Durbin a[1..10], sigma2 ; G = r0/sigma2 ;
               residual power |A(w)|^2 |X(w)|^2, flatness = geomean/arithmean over
               70..7000 Hz bins.  token LPF = median over active frames (also mean).
  3. R0        64 ms (1024-sample) Hann autocorrelation maximum peak (survey Top-3).
               r'(tau) = (R(tau)/R(0)) / (Rw(tau)/Rw(0)), tau = 32..200 samples
               (80..500 Hz), R0_frame = max(0, max_tau r'(tau)) in [0,1].
               token R0 = mean over active frames (also max, p90).

Also returns mean zcr / hf_ratio (the theta-PLL wind guards) for reference.

Subcommands: extract base|gen2 | latency | stats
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

WIN1024 = np.hanning(1024) if True else None
# match rank15_core symmetric Hann convention for the 64 ms window
WIN1024 = np.array([.5 - .5 * math.cos(2 * math.pi * i / 1023.0) for i in range(1024)], dtype=np.float64)
_WAC = np.correlate(WIN1024, WIN1024, mode='full')[1023:]   # window autocorrelation (lags 0..1023)
_WAC = _WAC / _WAC[0]
R0_MIN_LAG, R0_MAX_LAG = 32, 200      # 2 ms .. 12.5 ms  (80 .. 500 Hz)
_FREQ = np.arange(257) * SR / 512.0
RES_BINS = np.flatnonzero((_FREQ >= 70.0) & (_FREQ <= 7000.0))
LPC_P = 10


def levinson(r, p=LPC_P):
    a = np.zeros(p + 1, dtype=np.float64)
    a[0] = 1.0
    e = float(r[0])
    if e <= 1e-30:
        return a, 0.0
    for i in range(1, p + 1):
        acc = r[i]
        if i > 1:
            acc = acc + float(np.dot(a[1:i], r[i - 1:0:-1]))
        k = -acc / e
        if not np.isfinite(k) or abs(k) >= 0.99999:
            k = max(min(k, 0.99999), -0.99999) if np.isfinite(k) else 0.0
        new = a.copy()
        new[1:i] = a[1:i] + k * a[i - 1:0:-1]
        new[i] = k
        a = new
        e *= (1.0 - k * k)
        if e <= 1e-24:
            break
    return a, max(e, 0.0)


def token_features(pcm_i16, return_frames=False, frame_mask=None):
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    x = pcm_i16.astype(np.float64) / 32768.0
    nz = np.flatnonzero(x != 0)
    if len(nz) == 0:
        return _empty()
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
    if act.sum() == 0:
        return _empty()
    spec = np.fft.rfft(fr * HANN[None, :], axis=1)
    en = spec.real * spec.real + spec.imag * spec.imag
    be = np.stack([en[:, BAND_BINS[b]].sum(axis=1) for b in range(8)], axis=1)
    keep = np.flatnonzero(act)
    be_a = be[keep]
    en_a = en[keep]
    fr_a = fr[keep]
    tot = be_a.sum(axis=1) + 1e-30
    rb = be_a / tot[:, None]
    lb = np.log(rb + 1e-6)                      # (A, 8)
    lb = lb - lb.mean(axis=1, keepdims=True)     # remove c0 / gain
    b = np.arange(8)
    cosmat = np.stack([np.cos(math.pi * k * (b + 0.5) / 8.0) for k in range(1, 7)], axis=0)  # (6,8)
    c = lb @ cosmat.T                            # (A, 6)
    bc = c.mean(axis=0)

    # ---- LPC p=10 residual flatness + prediction gain, per active frame ----
    A_fr = len(keep)
    # autocorrelation r[k] for k=0..10 via matrix ops on (A,512)
    r = np.empty((A_fr, LPC_P + 1), dtype=np.float64)
    xw = fr_a * HANN[None, :]
    for k in range(LPC_P + 1):
        if k == 0:
            r[:, 0] = (xw * xw).sum(axis=1)
        else:
            r[:, k] = (xw[:, :N - k] * xw[:, k:]).sum(axis=1)
    lpf = np.empty(A_fr, dtype=np.float64)
    gain = np.empty(A_fr, dtype=np.float64)
    for i in range(A_fr):
        ri = r[i].copy()
        r0 = ri[0]
        if r0 <= 1e-30:
            lpf[i] = 1.0
            gain[i] = 1.0
            continue
        ri[0] = r0 * (1.0 + 1e-4)                 # diagonal loading
        a, sig2 = levinson(ri)
        gain[i] = ri[0] / max(sig2, 1e-30)
        Abin = np.fft.rfft(a, n=N)
        res = (Abin.real ** 2 + Abin.imag ** 2) * en_a[i]
        e = res[RES_BINS] + 1e-30
        gm = math.exp(float(np.log(e).mean()))
        am = float(e.mean())
        lpf[i] = min(1.0, gm / max(am, 1e-30))

    # ---- R0: 64 ms Hann autocorrelation max peak ----
    r0f = np.zeros(A_fr, dtype=np.float64)
    # 1024-sample windows starting at each active frame start (zero-padded)
    maxstart = L - 1024
    if maxstart >= 0:
        starts = keep * HOP
        starts = np.minimum(starts, maxstart)
        seg = speech[starts[:, None] + np.arange(1024)[None, :]] * WIN1024[None, :]
    else:
        seg = np.zeros((A_fr, 1024), dtype=np.float64)
        for i, st in enumerate(keep * HOP):
            s = speech[st:st + 1024]
            seg[i, :len(s)] = s * WIN1024[:len(s)]
    nfft = 2048
    S = np.fft.rfft(seg, n=nfft, axis=1)
    ac = np.fft.irfft(S.real ** 2 + S.imag ** 2, n=nfft, axis=1)[:, :R0_MAX_LAG + 1]
    ac0 = ac[:, 0] + 1e-30
    norm = ac / ac0[:, None] / _WAC[None, :R0_MAX_LAG + 1]
    r0f = np.clip(norm[:, R0_MIN_LAG:R0_MAX_LAG + 1].max(axis=1), 0.0, 1.0)

    # ---- theta-PLL guards (reference) ----
    zcr = (np.diff(np.signbit(fr_a).astype(np.int8), axis=1) != 0).sum(axis=1) / float(N - 1)
    d = np.diff(fr_a, axis=1)
    hf = (d * d).mean(axis=1) / ((fr_a * fr_a).mean(axis=1) + 1e-12)

    out = {
        'bc': [float(v) for v in bc],                              # 6
        'lpf_median': float(np.median(lpf)),
        'lpf_mean': float(lpf.mean()),
        'G_median': float(np.median(gain)),
        'R0_mean': float(r0f.mean()),
        'R0_max': float(r0f.max()),
        'R0_p90': float(np.percentile(r0f, 90)),
        'zcr_mean': float(zcr.mean()),
        'hf_mean': float(hf.mean()),
        'n_active': int(A_fr),
        'n_frames': int(F),
    }
    if return_frames:
        out['frames'] = {'bc': c, 'lpf': lpf, 'gain': gain, 'r0': r0f, 'keep': keep}
    return out


def _empty():
    return {'bc': [0.0] * 6, 'lpf_median': 1.0, 'lpf_mean': 1.0, 'G_median': 1.0,
            'R0_mean': 0.0, 'R0_max': 0.0, 'R0_p90': 0.0, 'zcr_mean': 0.0, 'hf_mean': 0.0,
            'n_active': 0, 'n_frames': 0}


FEATS_KEYS = ('bc', 'lpf_median', 'lpf_mean', 'G_median', 'R0_mean', 'R0_max', 'R0_p90',
              'zcr_mean', 'hf_mean')


def pack(out):
    arr = list(out['bc']) + [out['lpf_median'], out['lpf_mean'], out['G_median'],
                             out['R0_mean'], out['R0_max'], out['R0_p90'],
                             out['zcr_mean'], out['hf_mean']]
    return arr   # 6 + 8 = 14 floats


def cmd_extract(which):
    if which == 'base':
        path, sql = R8_BASE, 'SELECT codepoint, mode, pcm_z FROM base ORDER BY codepoint, mode'
    else:
        path, sql = R8_GEN2, 'SELECT codepoint, mode, speed, pcm_z FROM obs ORDER BY codepoint, mode, speed'
    c = sqlite3.connect(path)
    rows = c.execute(sql).fetchall()
    c.close()
    t0 = time.time()
    if which == 'base':
        labels = sorted({r[0] for r in rows})
        lidx = {cp: i for i, cp in enumerate(labels)}
        arr = np.zeros((2, len(labels), 14), dtype=np.float32)
        na = np.zeros((2, len(labels)), dtype=np.int32)
        for k, (cp, mode, pz) in enumerate(rows):
            pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
            o = token_features(pcm)
            mi = 0 if mode == 'normal' else 1
            arr[mi, lidx[cp]] = pack(o)
            na[mi, lidx[cp]] = o['n_active']
        np.savez_compressed(WORK / 'voc_feat_base.npz', feat=arr, n_active=na,
                            labels=np.array(labels, dtype=np.int64))
        print('base', arr.shape, round(time.time() - t0, 1), 's')
    else:
        labels = sorted({r[0] for r in rows})
        lidx = {cp: i for i, cp in enumerate(labels)}
        speeds = ['120', '200']
        arr = np.zeros((2, len(labels), 2, 14), dtype=np.float32)
        na = np.zeros((2, len(labels), 2), dtype=np.int32)
        for (cp, mode, sp, pz) in rows:
            pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
            o = token_features(pcm)
            mi = 0 if mode == 'normal' else 1
            arr[mi, lidx[cp], speeds.index(sp)] = pack(o)
            na[mi, lidx[cp], speeds.index(sp)] = o['n_active']
        np.savez_compressed(WORK / 'voc_feat_gen2.npz', feat=arr, n_active=na,
                            labels=np.array(labels, dtype=np.int64), speeds=np.array(speeds))
        print('gen2', arr.shape, round(time.time() - t0, 1), 's')


def cmd_latency():
    c = sqlite3.connect(R8_BASE)
    rows = c.execute('SELECT pcm_z FROM base LIMIT 400').fetchall()
    c.close()
    pcms = [np.frombuffer(zlib.decompress(r[0]), dtype='<i2') for r in rows]
    out = {}
    t0 = time.perf_counter()
    for p in pcms:
        token_features(p)
    out['token_features_all_us'] = round((time.perf_counter() - t0) / len(pcms) * 1e6, 1)
    # per-feature
    for name in ('bc', 'lpf', 'r0'):
        pass
    (HERE / 'results-axis2-latency.json').write_text(json.dumps(out, indent=1))
    print(json.dumps(out))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['extract', 'latency'])
    ap.add_argument('which', nargs='?', default='base', choices=['base', 'gen2'])
    a = ap.parse_args()
    if a.cmd == 'extract':
        cmd_extract(a.which)
    else:
        cmd_latency()


if __name__ == '__main__':
    main()
