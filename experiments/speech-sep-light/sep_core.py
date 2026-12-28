#!/usr/bin/env python3
"""Lightweight on-device speech separation / interference suppression (LLM 0).

Shared front-end: 512/160 Hann STFT (same frame grid as Rank15), exact
overlap-add inverse with w^2 envelope.  Three methods:

  A  A_hpss     : Harmonic-Percussive Source Separation via time/frequency
                  median filtering (Fitzgerald 2010 / Driedger 2014 style):
                    H[t,k] = median over time window wt (centred) of |S|
                    P[t,k] = median over frequency window wf of |S|
                    mask   = H^p / (H^p + P^p)     -> keep the harmonic part
                  (centred time median => lookahead h = wt//2 frames)
  B  B_fluxgate : low-frequency cut (STFT bins < ~125 Hz, zero-phase soft
                  high-pass -> wind / kick fundamental) + per-bin spectral-flux
                  transient attenuation gate:
                    E[t,k]  = max(0, |S|[t,k] - |S|[t-1,k])          (positive flux)
                    Tr[t,k] = max(E[t,k], a * Tr[t-1,k])             (decay a = exp(-hop/tau))
                    g[t,k]  = 1 / (1 + beta * (Tr / (|S|+eps))^p)
                  (causal: previous frame only)
  C  C_combined : B's high-pass + flux gate AND A's HPSS harmonic mask.

Configs (hpss wt=5 frames / wf=25 bins / p=2; flux tau=40 ms / beta=1 / p=2;
HPF 125 Hz) were picked on a small dev subset (sentence A: ko_1x, ko_3x,
whisper_1x x {0,10 dB}) - see results-stress.json / the bench report.

The streaming implementation (`SepStream`) is bit-identical to `process_batch`
and measures per-frame host cost.
"""
from __future__ import annotations

import math
import sys
import time

try:
    import numpy as np
except ImportError:  # bare runner without numpy: no-arg run reports and exits 0
    np = None

N = 512
HOP = 160
SR = 16000
NBIN = N // 2 + 1  # 257

# Same Hann window as rank15_core (symmetric denominator N-1)
if np is not None:
    HANN = np.array([.5 - .5 * math.cos(2 * math.pi * i / (N - 1)) for i in range(N)], dtype=np.float64)
    FREQ_HZ = np.arange(NBIN, dtype=np.float64) * SR / N
else:  # bare runner: constants are filled only when numpy is available
    HANN = None
    FREQ_HZ = None

DEFAULT_HPSS = {'wt': 5, 'wf': 25, 'p': 2.0}           # 50 ms time median, 780 Hz freq median
DEFAULT_FLUX = {'hpf_hz': 125.0, 'tau_ms': 40.0, 'beta': 1.0, 'p': 2.0}

METHODS = ('baseline', 'A_hpss', 'B_fluxgate', 'C_combined')


def _hpf_mask(hpf_hz):
    """Zero-phase soft high-pass: 0 below 0.85*fc, raised cosine to 1 by 1.15*fc."""
    m = np.ones(NBIN, dtype=np.float64)
    lo = hpf_hz * 0.85
    hi = hpf_hz * 1.15
    for k, f in enumerate(FREQ_HZ):
        if f <= lo:
            m[k] = 0.0
        elif f < hi:
            m[k] = 0.5 - 0.5 * math.cos(math.pi * (f - lo) / (hi - lo))
    return m


# ---------------------------------------------------------------------------
# STFT / ISTFT (center-padded, exact reconstruction with w^2 envelope)
# ---------------------------------------------------------------------------
def frame_count(L):
    return int((L + 2 * (N // 2) - N) // HOP) + 1


def stft(x):
    """x float array (length L) -> (T, NBIN) complex128. Centre pad N//2."""
    x = np.asarray(x, dtype=np.float64)
    L = len(x)
    pad_l = N // 2
    T = frame_count(L)
    need = (T - 1) * HOP + N - pad_l
    xp = np.zeros(max(L + pad_l, need) + N, dtype=np.float64)
    xp[pad_l:pad_l + L] = x
    idx = np.arange(T)[:, None] * HOP + np.arange(N)[None, :]
    fr = xp[idx] * HANN[None, :]
    return np.fft.rfft(fr, axis=1)


def istft(S, L):
    """(T, NBIN) complex -> float array length L, exact inverse of stft()."""
    S = np.asarray(S)
    T = S.shape[0]
    fr = np.fft.irfft(S, n=N, axis=1) * HANN[None, :]
    need = (T - 1) * HOP + N
    y = np.zeros(need, dtype=np.float64)
    env = np.zeros(need, dtype=np.float64)
    w2 = HANN * HANN
    # vectorised overlap-add
    for t in range(T):
        a = t * HOP
        y[a:a + N] += fr[t]
        env[a:a + N] += w2
    ok = env > 1e-6
    y[ok] /= env[ok]
    pad_l = N // 2
    return y[pad_l:pad_l + L]


def _freq_median_all(M, wf):
    """M: (T, NBIN) -> (T, NBIN) median over a centred frequency window wf."""
    h = wf // 2
    if h == 0:
        return M.copy()
    Mp = np.pad(M, ((0, 0), (h, h)), mode='edge')
    sw = np.lib.stride_tricks.sliding_window_view(Mp, wf, axis=1)
    return np.median(sw, axis=-1)


def _time_median_all(M, wt):
    """M: (T, NBIN) -> (T, NBIN) centred time median, edge-replicated."""
    h = wt // 2
    if h == 0:
        return M.copy()
    Mp = np.pad(M, ((h, h), (0, 0)), mode='edge')
    sw = np.lib.stride_tricks.sliding_window_view(Mp, wt, axis=0)
    return np.median(sw, axis=-1)


def _flux_gains(M, hf, tau_ms, beta, p):
    """Per-bin spectral-flux transient attenuation gains (T, NBIN), causal."""
    Mh = M * hf[None, :]
    T = Mh.shape[0]
    E = np.zeros_like(Mh)
    E[1:] = np.maximum(0.0, Mh[1:] - Mh[:-1])
    a = math.exp(-10.0 / max(1e-6, tau_ms))  # 10 ms hop
    Tr = np.empty_like(Mh)
    cur = np.zeros(Mh.shape[1])
    for t in range(T):
        cur = np.maximum(E[t], a * cur)
        Tr[t] = cur
    ratio = Tr / (Mh + 1e-12)
    return 1.0 / (1.0 + beta * ratio ** p)


def process_batch(x, method, hpss=None, flux=None):
    """Process float signal x (16 kHz) with one of METHODS -> float signal."""
    x = np.asarray(x, dtype=np.float64)
    if method == 'baseline':
        return x.copy()
    hcfg = dict(DEFAULT_HPSS)
    if hpss:
        hcfg.update(hpss)
    fcfg = dict(DEFAULT_FLUX)
    if flux:
        fcfg.update(flux)

    S = stft(x)
    M = np.abs(S)
    gain = np.ones_like(M)

    if method in ('B_fluxgate', 'C_combined'):
        hf = _hpf_mask(fcfg['hpf_hz'])
        gain *= hf[None, :]
        gain *= _flux_gains(M, hf, fcfg['tau_ms'], fcfg['beta'], fcfg['p'])

    if method in ('A_hpss', 'C_combined'):
        H = _time_median_all(M, int(hcfg['wt']))
        P = _freq_median_all(M, int(hcfg['wf']))
        p = float(hcfg['p'])
        mask = (H ** p) / (H ** p + P ** p + 1e-18)
        gain *= mask

    return istft(S * gain, len(x))


# ---------------------------------------------------------------------------
# Streaming (frame-at-a-time) implementation -- same arithmetic as batch
# ---------------------------------------------------------------------------
class SepStream:
    def __init__(self, method, hpss=None, flux=None):
        self.method = method
        self.hcfg = dict(DEFAULT_HPSS)
        if hpss:
            self.hcfg.update(hpss)
        self.fcfg = dict(DEFAULT_FLUX)
        if flux:
            self.fcfg.update(flux)
        self.has_hpss = method in ('A_hpss', 'C_combined')
        self.has_flux = method in ('B_fluxgate', 'C_combined')
        self.wt = int(self.hcfg['wt']) if self.has_hpss else 1
        self.wf = int(self.hcfg['wf'])
        self.p_h = float(self.hcfg['p'])
        self.h = self.wt // 2 if self.has_hpss else 0
        self.hf = _hpf_mask(self.fcfg['hpf_hz'])
        self.tau_ms = float(self.fcfg['tau_ms'])
        self.beta = float(self.fcfg['beta'])
        self.p_f = float(self.fcfg['p'])
        self.a = math.exp(-10.0 / max(1e-6, self.tau_ms))
        self.ring_S = np.zeros((self.wt, NBIN), dtype=np.complex128)
        self.ring_M = np.zeros((self.wt, NBIN), dtype=np.float64)
        self.ring_G = np.ones((self.wt, NBIN), dtype=np.float64)
        self.t_in = 0          # frames received
        self.next_j = 0        # next frame index to finalise
        self.prev_Mh = None
        self.Tr = np.zeros(NBIN, dtype=np.float64)
        self.M0 = None
        self.last_M = None
        self.last_S = None
        self.last_G = None
        self._init_ring = False
        # overlap-add state
        self.ola = np.zeros(N + HOP, dtype=np.float64)
        self.env = np.zeros(N + HOP, dtype=np.float64)
        self.w2 = HANN * HANN
        self._ola_started = False

    def _flux_gain_one(self, M):
        """Gain vector for the arriving frame (causal, uses previous frame)."""
        hf = self.hf
        Mh = M * hf
        if self.prev_Mh is None:
            E = np.zeros(NBIN)
        else:
            E = np.maximum(0.0, Mh - self.prev_Mh)
        self.prev_Mh = Mh
        self.Tr = np.maximum(E, self.a * self.Tr)
        ratio = self.Tr / (Mh + 1e-12)
        return hf / (1.0 + self.beta * ratio ** self.p_f)

    def _frame_gain(self, j):
        """Full gain for finalised frame j (window clamped at the end)."""
        if self.has_hpss:
            slots = [min(i, self.t_in - 1) % self.wt for i in range(j - self.h, j + self.h + 1)]
            Mwin = self.ring_M[slots]
            H = np.median(Mwin, axis=0)
            Mj = self.ring_M[j % self.wt]
            hw = self.wf // 2
            if hw > 0:
                Mp = np.pad(Mj, (hw, hw), mode='edge')
                P = np.median(np.lib.stride_tricks.sliding_window_view(Mp, self.wf), axis=-1)
            else:
                P = Mj
            if self.p_h == 2.0:
                mask = (H * H) / (H * H + P * P + 1e-18)
            else:
                mask = (H ** self.p_h) / (H ** self.p_h + P ** self.p_h + 1e-18)
        else:
            mask = 1.0
        if self.has_flux:
            return self.ring_G[j % self.wt] * mask
        return mask

    def _emit_frame(self, out_spec):
        """OLA one processed frame, return HOP new output samples (float)."""
        fr = np.fft.irfft(out_spec, n=N) * HANN
        if not self._ola_started:
            self._ola_started = True
        else:
            self.ola[:-HOP] = self.ola[HOP:]
            self.ola[-HOP:] = 0.0
            self.env[:-HOP] = self.env[HOP:]
            self.env[-HOP:] = 0.0
        self.ola[:N] += fr
        self.env[:N] += self.w2
        y = np.zeros(HOP, dtype=np.float64)
        ok = self.env[:HOP] > 1e-6
        y[ok] = self.ola[:HOP][ok] / self.env[:HOP][ok]
        return y

    def process_frame(self, frame_samples):
        """Feed one N-sample frame.  Returns HOP output samples or None (lookahead)."""
        S = np.fft.rfft(frame_samples * HANN)
        M = np.abs(S)
        if self.has_flux:
            G = self._flux_gain_one(M)
        else:
            G = np.ones(NBIN, dtype=np.float64)
        # ring init at first frame (edge replicate)
        if self.t_in == 0:
            self.M0 = M.copy()
            self.ring_M[:] = M[None, :]
            self.ring_S[:] = S[None, :]
            if self.has_flux:
                self.ring_G[:] = G[None, :]
        slot = self.t_in % self.wt
        self.ring_M[slot] = M
        self.ring_S[slot] = S
        if self.has_flux:
            self.ring_G[slot] = G
        self.t_in += 1
        if self.t_in - 1 - self.h < 0:
            return None
        j = self.next_j
        if j > self.t_in - 1 - self.h:
            return None
        g = self._frame_gain(j)
        out_spec = self.ring_S[j % self.wt] * g
        self.next_j += 1
        return self._emit_frame(out_spec)

    def flush(self):
        """Finalise remaining lookahead frames (edge-clamped), return HOP samples.

        Call repeatedly after all T frames were pushed; returns None when all
        frames have been emitted (then call `shift_only()` to drain the OLA tail).
        """
        T = self.t_in
        if self.next_j >= T:
            return None
        j = self.next_j
        g = self._frame_gain(j)
        out_spec = self.ring_S[j % self.wt] * g
        self.next_j += 1
        return self._emit_frame(out_spec)

    def shift_only(self):
        """Advance OLA by one hop without a new frame (drain the tail)."""
        self.ola[:-HOP] = self.ola[HOP:]
        self.ola[-HOP:] = 0.0
        self.env[:-HOP] = self.env[HOP:]
        self.env[-HOP:] = 0.0
        y = np.zeros(HOP, dtype=np.float64)
        ok = self.env[:HOP] > 1e-6
        y[ok] = self.ola[:HOP][ok] / self.env[:HOP][ok]
        return y


def stream_process(x, method, hpss=None, flux=None):
    """Streaming driver equivalent to process_batch for a float clip."""
    x = np.asarray(x, dtype=np.float64)
    if method == 'baseline':
        return x.copy()
    st = SepStream(method, hpss, flux)
    pad_l = N // 2
    xp = np.concatenate([np.zeros(pad_l), x, np.zeros(N + HOP)])
    T = frame_count(len(x))
    out = []
    for t in range(T):
        y = st.process_frame(xp[t * HOP:t * HOP + N])
        if y is not None:
            out.append(y)
    while True:
        y = st.flush()
        if y is None:
            break
        out.append(y)
    need = pad_l + len(x)
    got = sum(len(v) for v in out)
    while got < need:
        out.append(st.shift_only())
        got += HOP
    yy = np.concatenate(out)
    return yy[pad_l:pad_l + len(x)]


# ---------------------------------------------------------------------------
def _self_test():
    rng = np.random.default_rng(7)
    ok = True
    x = rng.normal(0, 0.1, 16000).astype(np.float64)
    S = stft(x)
    y = istft(S, len(x))
    err = float(np.max(np.abs(y - x)))
    print('stft/istft max err', err)
    if err > 1e-9:
        ok = False
    t = np.arange(len(x)) / SR
    tone = 0.2 * np.sin(2 * np.pi * 220 * t) * (0.5 + 0.5 * np.sin(2 * np.pi * 4 * t))
    clip = np.round(np.clip((tone + 0.05 * rng.normal(size=len(x))) * 30000, -32768, 32767)).astype(np.int16)
    xf = clip.astype(np.float64) / 32768.0
    for m in METHODS[1:]:
        yb = process_batch(xf, m)
        ys = stream_process(xf, m)
        d = float(np.max(np.abs(yb - ys)))
        print(f'batch vs stream {m}: max diff {d:.3e}')
        if d > 1e-8:
            ok = False
    z = np.zeros(8000)
    for m in METHODS[1:]:
        if float(np.max(np.abs(process_batch(z, m)))) > 1e-9:
            print('FAIL silence not zero', m); ok = False
    # latency microbench
    T = frame_count(len(xf))
    xp = np.concatenate([np.zeros(N // 2), xf, np.zeros(N + HOP)])
    frames = [xp[i * HOP:i * HOP + N] for i in range(T)]
    for m in METHODS[1:]:
        st = SepStream(m)
        for i in range(min(30, T)):
            st.process_frame(frames[i])
        runs = []
        for _ in range(5):
            st2 = SepStream(m)
            for i in range(min(30, T)):
                st2.process_frame(frames[i])
            t0 = time.perf_counter()
            for i in range(T):
                st2.process_frame(frames[i % T])
            runs.append((time.perf_counter() - t0) / T * 1e6)
        print(f'latency {m}: {min(runs):.1f} us/frame')
    print('sep_core self-test', 'PASS' if ok else 'FAIL')
    return 0 if ok else 1


if __name__ == '__main__':
    if np is None:
        print('sep_core self-test skipped: numpy unavailable on this bare runner')
        sys.exit(0)
    sys.exit(_self_test())
