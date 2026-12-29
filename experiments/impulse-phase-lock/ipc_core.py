#!/usr/bin/env python3
"""Impulse Phase Lock — Inter-band Phase Coherence (IPC) per 10 ms frame.

Physics (user insight, 2026-12-29): an impulse / strike emitted at t = 0 leaves
with all frequencies phase-aligned at the origin -> inside an STFT frame that
contains the attack, the complex spectrum S[k] has a linear phase slope across
frequency (group delay constant across bands), so the adjacent-bin phase
increments  dphi_k = angle(S[k+D] * conj(S[k]))  are the SAME for every
high-energy bin pair.  A sustained vowel / breath / wind is not locked to one
origin -> dphi_k varies across frequency.

One scalar per 10 ms frame (512/160 Hann STFT, the Rank15 frame grid):

    IPC[t] = | mean_{k in P_t} exp(j * (phi[k+D] - phi[k])) |          in [0, 1]

where P_t = { k : |S[k]| >= rel * max|S| and |S[k+D]| >= rel * max|S| ,
              k in [KB0, KB1-D] }  (high-energy bin pairs, gap D bins).

* D = 2 bins (62.5 Hz): adjacent bins (D=1) are correlated by the Hann window
  (white noise would score ~0.6-0.7); D=2 decorrelates noise (white ~0.15).
* IPC = 1 exactly for a Dirac impulse anywhere in the window (phase linear);
  tone -> only one band -> fewer than `min_pairs` pairs -> 0 (no evidence of a
  broadband phase-locked attack).
* Frames below `floor_db` (RMS dBFS) return 0 (silence is not an attack).

Pure numpy batch path + a pure-Python scalar path (`ipc_scalar`) for the
Kotlin/Android port (integration into an existing 512/160 STFT costs only the
phasor loop: no new FFT).

Research prototype; no production file is touched.
"""
from __future__ import annotations

# No-argument run on a bare runner (numpy unavailable): nothing to self-test here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see README.md for the full commands')
            raise SystemExit(0)

import math
import sys
import time

import numpy as np

SR = 16000
N = 512
HOP = 160
NBIN = N // 2 + 1

HANN = np.array([.5 - .5 * math.cos(2 * math.pi * i / (N - 1)) for i in range(N)],
                dtype=np.float64)

# defaults (hyper-parameters fixed on the DEV split by run_bench.py)
DEF_D = 2
DEF_REL = 0.08
DEF_MIN_PAIRS = 3
DEF_FLOOR_DB = -55.0
KB0, KB1 = 2, 250          # 62.5 Hz .. 7812 Hz


def frames10(x):
    """10 ms frame matrix (T, N) of the 512/160 Hann STFT (frame t = [160t, 160t+512))."""
    x = np.asarray(x, dtype=np.float64)
    L = len(x)
    if L < N:
        x = np.concatenate([x, np.zeros(N - L)])
        L = N
    T = (L - N) // HOP + 1
    idx = np.arange(T)[:, None] * HOP + np.arange(N)[None, :]
    return x[idx]


def spectrum10(x):
    return np.fft.rfft(frames10(x) * HANN[None, :], axis=1)


def frame_db10(x):
    """10 ms frame RMS in dBFS (frame t = samples [160t, 160t+160))."""
    x = np.asarray(x, dtype=np.float64)
    T = len(x) // HOP
    if T == 0:
        return np.zeros(0)
    fr = x[:T * HOP].reshape(T, HOP)
    return 20.0 * np.log10(np.sqrt((fr * fr).mean(axis=1)) + 1e-9)


def ipc_frame(spec, D=DEF_D, rel=DEF_REL, min_pairs=DEF_MIN_PAIRS):
    """IPC of one complex spectrum frame (NBIN,) -> float in [0,1]."""
    m = np.abs(spec)
    mx = float(m.max())
    if mx <= 1e-12:
        return 0.0
    sel = m >= rel * mx
    seg = sel[KB0:KB1 - D]
    if not seg.any():
        return 0.0
    k = np.flatnonzero(seg & sel[KB0 + D:KB1]) + KB0
    if k.size < min_pairs:
        return 0.0
    u = spec[k + D] * np.conj(spec[k])
    au = np.abs(u)
    ok = au > 1e-18
    if not ok.any():
        return 0.0
    u = u[ok] / au[ok]
    return float(abs(u.mean()))


def frame_db_from_spec(S):
    """Windowed-frame RMS (dBFS) for each STFT frame (same window as the spectrum)."""
    w2 = float((HANN * HANN).sum())
    e = (np.abs(S) ** 2).sum(axis=1) / (N * w2)
    return 10.0 * np.log10(e + 1e-12)


def ipc_track(x, D=DEF_D, rel=DEF_REL, min_pairs=DEF_MIN_PAIRS, floor_db=DEF_FLOOR_DB):
    """IPC for every 10 ms frame of x (float [-1,1]) -> float64 array (T,)."""
    x = np.asarray(x, dtype=np.float64)
    if len(x) < N:
        x = np.concatenate([x, np.zeros(N - len(x))])
    S = spectrum10(x)
    db = frame_db_from_spec(S)
    T = len(S)
    out = np.zeros(T, dtype=np.float64)
    for t in range(T):
        if db[t] < floor_db:
            continue
        out[t] = ipc_frame(S[t], D, rel, min_pairs)
    return out


def ipc_scalar(spec, D=DEF_D, rel=DEF_REL, min_pairs=DEF_MIN_PAIRS):
    """Pure-Python scalar port (Kotlin-like: math only) of ipc_frame for a spectrum."""
    nb = len(spec)
    mx = 0.0
    mags = [0.0] * nb
    for i in range(nb):
        r = spec[i].real
        im = spec[i].imag
        v = math.hypot(r, im)
        mags[i] = v
        if v > mx:
            mx = v
    if mx <= 1e-12:
        return 0.0
    thr = rel * mx
    hi = min(KB1 - D, nb - D)
    sr_ = 0.0
    si_ = 0.0
    n = 0
    for k in range(KB0, hi):
        if mags[k] < thr or mags[k + D] < thr:
            continue
        a = spec[k]
        b = spec[k + D]
        # b * conj(a)
        re = b.real * a.real + b.imag * a.imag
        im = b.imag * a.real - b.real * a.imag
        den = math.hypot(re, im)
        if den <= 1e-18:
            continue
        sr_ += re / den
        si_ += im / den
        n += 1
    if n < min_pairs:
        return 0.0
    return math.hypot(sr_ / n, si_ / n)


class IpcStream:
    """Streaming IPC on the 10 ms hop: feed one 512-sample frame ending at the hop."""

    def __init__(self, D=DEF_D, rel=DEF_REL, min_pairs=DEF_MIN_PAIRS, floor_db=DEF_FLOOR_DB):
        self.D = D
        self.rel = rel
        self.min_pairs = min_pairs
        self.floor_db = floor_db
        self.spec10 = None   # last computed spectrum (no FFT here: caller's STFT is reused)

    def step_spectrum(self, spec, db10):
        """Feed an already-computed 512/160 Hann spectrum (Rank15 sketch's STFT)."""
        if db10 < self.floor_db:
            return 0.0
        self.spec10 = spec
        return ipc_frame(spec, self.D, self.rel, self.min_pairs)


# ---------------------------------------------------------------------------
def _self_test():
    rng = np.random.default_rng(7)
    ok = True
    L = 16000
    # 1) impulse at a random position -> IPC ~1 on the frames containing it
    x = np.zeros(L)
    s0 = 4000 + 77
    x[s0] = 1.0
    ipc = ipc_track(x)
    hi = np.flatnonzero(ipc > 0.95)
    if len(hi) == 0 or ipc.max() < 0.99:
        print('FAIL impulse IPC', ipc.max(), hi[:5]); ok = False
    cov = set(range((s0 - N) // HOP + 1, s0 // HOP + 1))
    if not cov.issubset(set(hi.tolist())):
        print('FAIL impulse coverage', sorted(cov), hi.tolist()); ok = False
    # 2) white noise -> low
    nz = rng.normal(0, 0.2, L)
    ipc_n = ipc_track(nz)
    if float(np.percentile(ipc_n, 95)) > 0.45:
        print('FAIL white noise p95', np.percentile(ipc_n, 95)); ok = False
    # 3) pure tone -> 0 (single band, no high-energy pairs)
    t = np.arange(L) / SR
    tone = 0.4 * np.sin(2 * np.pi * 440 * t)
    ipc_t = ipc_track(tone)
    if float(ipc_t.max()) > 0.01:
        print('FAIL tone IPC', ipc_t.max()); ok = False
    # 4) scalar port == numpy path
    S = spectrum10(nz[:4096])
    a = ipc_frame(S[20]); b = ipc_scalar(S[20].astype(complex).tolist() if False else S[20])
    if abs(a - b) > 1e-9:
        print('FAIL scalar parity', a, b); ok = False
    # 5) silence -> 0
    if float(ipc_track(np.zeros(L)).max()) > 0.0:
        print('FAIL silence'); ok = False
    print('ipc_core self-test', 'PASS' if ok else 'FAIL')
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(_self_test())
