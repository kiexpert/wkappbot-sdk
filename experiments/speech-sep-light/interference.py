#!/usr/bin/env python3
"""Synthetic interference generators + SNR mixing + SI-SDR for the
speech-separation benchmark (all synthetic; no downloaded/copyrighted audio).

  1. percussive_135bpm : 135 BPM 4/4 beat — low kick (4-on-floor), high snare
                         (beats 2 & 4), high-hat (8th notes) — all synthesized.
  2. tap_irregular     : irregular keyboard / desk taps (damped bursts, random
                         interval 60–360 ms, random pitch/amplitude).
  3. wind_gust         : low-frequency (<~250 Hz) wind noise with slow gusts.

Mixing: active-speech RMS SNR (same definition as audio-tokens-v2.mix_snr):
320-sample frames whose RMS > 0.1 * max are "active speech"; noise is scaled
so mean active-speech RMS / mean active-noise RMS = 10^(snr/20).

SI-SDR is the standard scale-invariant SDR to the clean reference.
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

import math

import numpy as np

SR = 16000
FRAME = 320
SEED = 20261228

INTERFERENCES = ('percussive_135bpm', 'tap_irregular', 'wind_gust')
SNRS = (0.0, 5.0, 10.0)


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------
def _fft_filter(x, gain_fn):
    """Apply a real frequency-domain gain function gain_fn(freqs) to x."""
    n = len(x)
    X = np.fft.rfft(x)
    f = np.fft.rfftfreq(n, 1.0 / SR)
    return np.fft.irfft(X * gain_fn(f), n=n)


def _band_noise(n, lo, hi, rng):
    w = rng.normal(0.0, 1.0, n)
    return _fft_filter(w, lambda f: ((f >= lo) & (f <= hi)).astype(np.float64))


def _norm_peak(x, peak=1.0):
    m = float(np.abs(x).max())
    return x * (peak / m) if m > 0 else x


def _norm_std(x):
    s = float(x.std())
    return x / s if s > 0 else x


# ---------------------------------------------------------------------------
# 1. 135 BPM percussive beat
# ---------------------------------------------------------------------------
def make_percussive_135bpm(n, rng, bpm=135.0):
    beat = SR * 60.0 / bpm                     # 7111.1 samples @ 135 BPM
    y = np.zeros(n + int(0.35 * SR), dtype=np.float64)

    def add(buf, start, sig):
        if start >= len(buf) or start + len(sig) <= 0:
            return
        a = max(0, start)
        b = min(len(buf), start + len(sig))
        buf[a:b] += sig[a - start:b - start]

    # --- kick: decaying pitch-sweep sine + 2 ms click ---
    def kick(amp=1.0, seed=0):
        L = int(0.22 * SR)
        t = np.arange(L) / SR
        f = 52.0 + 95.0 * np.exp(-t / 0.022)
        ph = 2 * np.pi * np.cumsum(f) / SR
        s = np.exp(-t / 0.075) * np.sin(ph)
        r = np.random.RandomState(seed + 11)
        click = r.normal(0, 1, int(0.003 * SR)) * np.exp(-np.arange(int(0.003 * SR)) / (0.0008 * SR))
        s[:len(click)] += 0.25 * click
        return _norm_peak(s) * amp

    # --- snare: band noise burst + 190 Hz body ---
    def snare(amp=1.0, seed=0):
        L = int(0.18 * SR)
        t = np.arange(L) / SR
        r = np.random.RandomState(seed + 23)
        nz = _band_noise(L, 180.0, 5500.0, r)
        body = np.sin(2 * np.pi * 190.0 * t) * np.exp(-t / 0.030)
        s = 0.85 * nz * np.exp(-t / 0.045) / (np.std(nz) + 1e-9) + 0.45 * body
        return _norm_peak(s) * amp

    # --- hi-hat: high-passed noise, short decay ---
    def hihat(amp=1.0, seed=0):
        L = int(0.08 * SR)
        t = np.arange(L) / SR
        r = np.random.RandomState(seed + 37)
        nz = _band_noise(L, 5000.0, 7900.0, r)
        s = nz * np.exp(-t / 0.016) / (np.std(nz) + 1e-9)
        return _norm_peak(s) * amp

    bar_beats = 4.0
    bar_len = int(round(bar_beats * beat))
    nbars = int(math.ceil((n + int(0.35 * SR)) / bar_len)) + 1
    for b in range(nbars):
        base = int(round(b * bar_len))
        # kick: 4-on-the-floor, slight accent variation
        for i, a in enumerate((1.0, 0.86, 0.96, 0.86)):
            st = base + int(round(i * beat))
            add(y, st, kick(a, seed=b * 100 + i))
        # snare: beats 2 and 4 (1-indexed) = index 1, 3
        for i in (1, 3):
            st = base + int(round(i * beat))
            add(y, st, snare(0.78, seed=b * 100 + 10 + i))
        # hi-hat: 8th notes; off-beats accented
        for k in range(8):
            st = base + int(round(k * 0.5 * beat))
            a = 0.62 if k % 2 == 1 else 0.30
            add(y, st, hihat(a, seed=b * 100 + 30 + k))
    return _norm_peak(y[:n])


# ---------------------------------------------------------------------------
# 2. irregular keyboard / desk taps
# ---------------------------------------------------------------------------
def make_tap_irregular(n, rng):
    y = np.zeros(n, dtype=np.float64)
    pos = int(rng.uniform(0.03, 0.15) * SR)
    k = 0
    while pos < n:
        kind = rng.rand()
        if kind < 0.78:
            # keyboard key click: 6–26 ms damped oscillation 900–4200 Hz + 1 ms tick
            L = int(rng.uniform(0.006, 0.026) * SR)
            t = np.arange(L) / SR
            f = rng.uniform(900.0, 4200.0)
            tau = rng.uniform(0.002, 0.008)
            s = np.sin(2 * np.pi * f * t + rng.uniform(0, 6.28)) * np.exp(-t / tau)
            tickL = max(8, int(0.0012 * SR))
            s[:tickL] += 0.6 * rng.normal(0, 1, tickL) * np.hanning(tickL)
            amp = rng.uniform(0.35, 1.0)
        else:
            # desk thud: 35–70 ms low damped resonance 120–380 Hz
            L = int(rng.uniform(0.035, 0.070) * SR)
            t = np.arange(L) / SR
            f = rng.uniform(120.0, 380.0)
            s = np.sin(2 * np.pi * f * t) * np.exp(-t / rng.uniform(0.012, 0.028))
            amp = rng.uniform(0.5, 1.0)
        s = _norm_peak(s) * amp
        b = min(n, pos + L)
        y[pos:b] += s[:b - pos]
        k += 1
        gap = rng.uniform(0.06, 0.36)
        if rng.rand() < 0.08:
            gap += rng.uniform(0.25, 0.5)
        pos += int(gap * SR)
    return _norm_peak(y)


# ---------------------------------------------------------------------------
# 3. wind gust (low-frequency)
# ---------------------------------------------------------------------------
def make_wind_gust(n, rng):
    w = rng.normal(0.0, 1.0, n)
    y = _fft_filter(w, lambda f: ((f >= 15.0) / (1.0 + (f / 250.0) ** 2)).astype(np.float64))
    y = _norm_std(y)
    t = np.arange(n) / SR
    p1, p2 = rng.uniform(0, 6.28, 2)
    mod = 0.55 + 0.42 * np.sin(2 * np.pi * rng.uniform(0.55, 0.85) * t + p1) \
        + 0.22 * np.sin(2 * np.pi * rng.uniform(1.8, 2.4) * t + p2)
    y = y * np.clip(mod, 0.05, None)
    return _norm_peak(y)


def make_interference(kind, n, seed, rng=None):
    r = rng if rng is not None else np.random.RandomState(seed)
    if kind == 'percussive_135bpm':
        return make_percussive_135bpm(n, r)
    if kind == 'tap_irregular':
        return make_tap_irregular(n, r)
    if kind == 'wind_gust':
        return make_wind_gust(n, r)
    raise ValueError(kind)


# ---------------------------------------------------------------------------
# SNR mixing + SI-SDR
# ---------------------------------------------------------------------------
def _active_mask(x, frame=FRAME):
    nf = len(x) // frame
    fr = x[:nf * frame].reshape(nf, frame)
    e = np.sqrt((fr ** 2).mean(axis=1))
    act = e > max(1e-5, 0.1 * e.max())
    m = np.repeat(act, frame)
    out = np.zeros(len(x), dtype=bool)
    out[:len(m)] = m
    return out, e, act


def mix_snr(speech_i16, noise, snr_db, rng=None):
    """Speech int16 + float noise at active-speech RMS SNR (dB).

    Returns (mix_float_[-1,1], noise_scaled_float, scale).
    """
    x = np.asarray(speech_i16, dtype=np.float64) / 32768.0
    n = np.asarray(noise, dtype=np.float64)
    if len(n) < len(x):
        n = np.resize(n, len(x))
    n = n[:len(x)]
    act, _, _ = _active_mask(x)
    xa = x[act]
    na = n[act]
    sp = math.sqrt(float((xa ** 2).mean())) if len(xa) else 1e-6
    no = math.sqrt(float((na ** 2).mean())) if len(na) else 1e-6
    scale = sp / max(no, 1e-9) * (10.0 ** (-snr_db / 20.0))
    mix = x + scale * n
    peak = float(np.abs(mix).max())
    gain = 1.0
    if peak > 0.95:
        gain = 0.95 / peak
        mix = mix * gain
    return mix, scale * n * gain, scale * gain


def to_pcm(x):
    return np.round(np.clip(x, -1.0, 1.0) * 32767.0).astype(np.int16)


def si_sdr(ref, est, eps=1e-12):
    """Scale-invariant SDR (dB) of est w.r.t. ref (float arrays, same length)."""
    ref = np.asarray(ref, dtype=np.float64)
    est = np.asarray(est, dtype=np.float64)
    n = min(len(ref), len(est))
    r = ref[:n] - ref[:n].mean()
    e = est[:n] - est[:n].mean()
    denom = float(np.dot(r, r)) + eps
    alpha = float(np.dot(e, r)) / denom
    s = alpha * r
    err = e - s
    return 10.0 * math.log10((float(np.dot(s, s)) + eps) / (float(np.dot(err, err)) + eps))


def snr_db(ref, est, eps=1e-12):
    """Plain SNR of est against ref (est-ref = noise) -- informational."""
    ref = np.asarray(ref, dtype=np.float64)
    est = np.asarray(est, dtype=np.float64)
    n = min(len(ref), len(est))
    r = ref[:n]
    e = est[:n]
    sig = float(np.dot(r, r)) + eps
    noi = float(np.dot(e - r, e - r)) + eps
    return 10.0 * math.log10(sig / noi)


if __name__ == '__main__':
    rng = np.random.RandomState(SEED)
    for k in INTERFERENCES:
        y = make_interference(k, SR * 3, SEED, rng)
        print(f'{k}: len={len(y)} peak={np.abs(y).max():.3f} rms={y.std():.4f}')
