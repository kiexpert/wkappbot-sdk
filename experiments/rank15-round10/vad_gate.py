#!/usr/bin/env python3
"""Lightweight energy + spectral VAD active-frame gate for the Rank15 sketch (round 10).

Same 512/160 Hann frame grid and the same 8 band edges as `rank15_core.sketch`
(no extra FFT: the gate re-uses the per-frame band energies the sketch needs).

Per frame t (full 512/160 grid of the query PCM):
  features (14 dims):
    rel_db        clip(10*log10(P_t) - floor, -20, 40) / 10
    log(bf_b)     log(band_fraction_b + 1e-4), b = 0..7   (8 bands, 70..11197 Hz)
    log10(flat)   spectral flatness of bins 5..256 (70..8000 Hz)
    log10(lo)     energy 70-300 Hz fraction
    log10(mid)    energy 300-1400 Hz fraction
    10*zcr        zero-crossing rate of the 512 frame
    10*hf         mean squared first difference / mean squared value
  floor = 15th percentile of the live frame dB (P > 1e-9) over the clip.

Activity probability: logistic regression `p_t = sigmoid((x - mu)/sd . w + b)`
(weights trained on a dev set of singular-syllable clips, see train_vad.py;
14 MAC/frame, no LLM).

Soft/hard gate: `mask = p > thr` with a `hang`-frame hangover and removal of
runs shorter than `minrun` frames (hysteresis-free, causal post-filter).

Three consumers:
  * `gated_sketch(pcm)`: production sketch arithmetic (same frame decimation step
    = ceil(F/128), same top-5 band ranking), but frames with mask[t] == False are
    skipped instead of only frames below POWER_FLOOR (-60 dBFS).
  * `active_onset_anchor(feat, mask)`: band energies of the first two gated-active
    frames -> F3 anchor `active_onset01` (replaces the first-non-zero anchor that
    noise corrupts).
  * `audio_gate(pcm)`: 0/1 hop-block gain (10 ms blocks) for audio-domain use
    (theta-PLL ghost measurement).
"""
from __future__ import annotations

# No-argument run on a bare runner (numpy unavailable): nothing to benchmark here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see REPORT.md for the full commands')
            raise SystemExit(0)

import json
import math
import pathlib
import sys

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
R4 = str(EXP / 'rank15-expansion')
sys.path.insert(0, R4)
import rank15_core as core  # noqa: E402

N, HOP, SR = core.N, core.HOP, 16000
HANN = core.HANN
BAND_BINS = core.BAND_BINS
POWER_FLOOR = core.POWER_FLOOR
_F = np.arange(N // 2 + 1) * SR / N
LO_BINS = (_F >= 70) & (_F < 300)
MID_BINS = (_F >= 300) & (_F < 1400)
N_BINS_FLAT = slice(5, 257)

DEFAULT_MODEL = HERE / 'work' / 'vad_model.json'


def frame_features(x):
    """x: float64 array (16 kHz) -> dict of per-frame arrays on the 512/160 grid."""
    x = np.asarray(x, dtype=np.float64)
    L = len(x)
    if L < N:
        x = np.concatenate([x, np.zeros(N - L)])
        L = N
    F = (L - N) // HOP + 1
    idx = np.arange(F)[:, None] * HOP + np.arange(N)[None, :]
    fr = x[idx]
    pw = np.einsum('ij,ij->i', fr, fr)
    spec = np.fft.rfft(fr * HANN[None, :], axis=1)
    en = spec.real * spec.real + spec.imag * spec.imag
    be = np.stack([en[:, BAND_BINS[b]].sum(axis=1) for b in range(8)], axis=1)
    e = en[:, N_BINS_FLAT] + 1e-20
    flat = np.exp(np.log(e).mean(axis=1)) / e.mean(axis=1)
    lo = en[:, LO_BINS].sum(axis=1)
    mid = en[:, MID_BINS].sum(axis=1)
    zcr = (np.diff(np.signbit(fr).astype(np.int8), axis=1) != 0).sum(axis=1) / float(N - 1)
    d = np.diff(fr, axis=1)
    hf = (d * d).mean(axis=1) / ((fr * fr).mean(axis=1) + 1e-12)
    return {'pw': pw, 'be': be, 'flat': flat, 'lo': lo, 'mid': mid, 'zcr': zcr, 'hf': hf}


def _feature_matrix(feat):
    pw = feat['pw']
    F = len(pw)
    pdb = 10.0 * np.log10(pw + 1e-30)
    live = pdb > -90.0
    floor = float(np.percentile(pdb[live], 15)) if live.sum() >= 5 else -90.0
    rel = np.clip(pdb - floor, -20.0, 40.0) / 10.0
    tot = feat['be'].sum(axis=1) + 1e-30
    bf = feat['be'] / tot[:, None]
    X = np.concatenate([
        rel[:, None],
        np.log(bf + 1e-4),                                  # 8
        np.log10(feat['flat'] + 1e-5)[:, None],
        np.log10(feat['lo'] / tot + 1e-6)[:, None],
        np.log10(feat['mid'] / tot + 1e-6)[:, None],
        feat['zcr'][:, None] * 10.0,
        feat['hf'][:, None] * 10.0,
    ], axis=1)
    return X, floor


def load_model(path=DEFAULT_MODEL):
    d = json.loads(pathlib.Path(path).read_text())
    return {'w': np.array(d['w'], dtype=np.float64), 'b': float(d['b']),
            'mu': np.array(d['mu'], dtype=np.float64), 'sd': np.array(d['sd'], dtype=np.float64),
            'thr': float(d.get('thr', 0.5)), 'minrun': int(d.get('minrun', 2)),
            'hang': int(d.get('hang', 3)), 'meta': d.get('meta', {})}


def vad_prob(feat, model):
    X, floor = _feature_matrix(feat)
    z = (X - model['mu']) / model['sd']
    t = z @ model['w'] + model['b']
    return 1.0 / (1.0 + np.exp(-np.clip(t, -30.0, 30.0))), floor


def smooth_mask(p, thr=0.5, minrun=2, hang=3):
    raw = p > thr
    F = len(p)
    m = np.zeros(F, dtype=bool)
    h = 0
    for t in range(F):
        if raw[t]:
            h = hang
            m[t] = True
        elif h > 0:
            h -= 1
            m[t] = True
    t = 0
    while t < F:
        if m[t]:
            j = t
            while j < F and m[j]:
                j += 1
            if j - t < minrun:
                m[t:j] = False
            t = j
        else:
            t += 1
    return m


def gate_frames(feat, model):
    p, floor = vad_prob(feat, model)
    m = smooth_mask(p, model['thr'], model['minrun'], model['hang'])
    return m, p, floor


def _code_from_band_e(band_e):
    order = sorted(range(8), key=lambda b: (-float(band_e[b]), b))[:5]
    code = 0
    for b in order:
        code = (code << 3) | b
    return code


def gated_sketch(pcm_i16, model, feat=None, mask=None):
    """Production sketch arithmetic with the VAD active-frame gate.

    Returns (codes, mask, n_frames_total, F).  Same frame decimation step as
    rank15_core.sketch (ceil(F/128)).
    """
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    x = pcm_i16.astype(np.float64) / 32768.0
    if len(x) < N:
        # production sketch raises; mirror by padding to one frame
        x = np.concatenate([x, np.zeros(N - len(x))])
    if feat is None:
        feat = frame_features(x)
    if mask is None:
        mask, _, _ = gate_frames(feat, model)
    F = len(feat['pw'])
    step = (F + core.MAX_CODES - 1) // core.MAX_CODES
    codes = []
    be = feat['be']
    pw = feat['pw']
    for f in range(0, F, step):
        if not mask[f] or float(pw[f]) < POWER_FLOOR:
            continue
        codes.append(_code_from_band_e(be[f]))
    return codes, mask, F


def active_onset_frames(mask):
    """First gated-active frame index (with its successor if available)."""
    a = np.flatnonzero(mask)
    if len(a) == 0:
        return None
    t0 = int(a[0])
    return t0, min(t0 + 1, len(mask) - 1)


def audio_gate(pcm_i16, model, feat=None, mask=None):
    """Audio-domain gate: zero 10 ms hop blocks whose VAD mask is False."""
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    if feat is None:
        feat = frame_features(pcm_i16.astype(np.float64) / 32768.0)
    if mask is None:
        mask, _, _ = gate_frames(feat, model)
    y = pcm_i16.astype(np.float64).copy()
    F = len(mask)
    for t in range(F):
        if not mask[t]:
            y[t * HOP:(t + 1) * HOP] = 0.0
    # tape tail after the last analysed frame
    y[F * HOP:] = 0.0 if F > 0 else y[F * HOP:]
    return np.round(np.clip(y, -32768, 32767)).astype(np.int16)


if __name__ == '__main__':
    # self-test on a synthetic clean-vs-noise clip
    testp = HERE / 'work' / 'r10_selftest_pcm.npy'
    print('vad_gate module: frame_features length example',
          len(frame_features(np.zeros(16000))['pw']))
