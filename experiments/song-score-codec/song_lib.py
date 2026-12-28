#!/usr/bin/env python3
"""song_lib.py — 0%-copyright self-composed multitrack song synthesizer + shared audio utils.

Used by the song-score-codec benchmark (experiments/song-score-codec/).

Everything here is original & synthetic:
  * lyrics/melody/chords : composed in this file (no existing song)
  * vocal               : eSpeak-NG WASM (ko) syllable -> rubberband pitch-shift + time-stretch
                          (formant preserved) -> optional 5-6 Hz ±40 cent vibrato (time-varying resample)
  * drums (135 BPM)     : same synthesis design as speech-sep-light/interference.py
                          (kick 4-on-floor / snare beats 2&4 / hi-hat 8ths), fixed templates here
  * bass / chords       : additive synthesis from the chord progression (Am F C G)

Reused confirmed code (unchanged):
  * theta_pll_bezier.ThetaPLLBezier  (via real-human-stream-remix/remix_lib.ThetaPLLBezierLong)
  * speech-sep-light/sep_core.py     (B_fluxgate front-end)
  * rank15-round10/vocoder_feats.py  (R0 64 ms Hann autocorrelation design; extended here with
                                      first-peak F0 lag selection & parabolic refinement)
  * speech-sep-light/interference.py (drum timbre formulas; templates re-implemented locally)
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

import io
import json
import math
import os
import pathlib
import subprocess
import sys
import wave

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
RESULTS = HERE / 'results'
WORK.mkdir(parents=True, exist_ok=True)
RESULTS.mkdir(parents=True, exist_ok=True)

SR = 16000
BPM = 135.0
BEAT = 60.0 / BPM          # 0.44444 s
BAR = 4.0 * BEAT           # 1.77778 s
SEED = 20261228

NODE = os.environ.get('NODE', 'node')
ESPEAK = os.environ.get('ESPEAK_HELPER', str(HERE.parent / 'rank15-expansion' / 'espeak_wasm.mjs'))

sys.path.insert(0, str(HERE.parent / 'real-human-stream-remix'))
sys.path.insert(0, str(HERE.parent / 'speech-sep-light'))
sys.path.insert(0, str(HERE.parent / 'rank15-round10'))
sys.path.insert(0, str(HERE.parent / 'rank15-pool'))
sys.path.insert(0, str(HERE.parent / 'rank15-expansion'))


# ---------------------------------------------------------------------------
# basic conversions
# ---------------------------------------------------------------------------
def midi_to_hz(m):
    return 440.0 * (2.0 ** ((float(m) - 69.0) / 12.0))


def hz_to_midi(f):
    return 69.0 + 12.0 * math.log2(max(float(f), 1e-9) / 440.0)


def cents_err(f_est, f_true):
    return 1200.0 * math.log2(max(float(f_est), 1e-9) / max(float(f_true), 1e-9))


def to_int16(x):
    return np.round(np.clip(x, -1.0, 1.0) * 32767.0).astype(np.int16)


def to_float(pcm_i16):
    return np.asarray(pcm_i16, dtype=np.float64) / 32768.0


def write_wav(path, pcm_i16, sr=SR):
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    with wave.open(str(path), 'wb') as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm_i16.tobytes())


def read_wav(path):
    with wave.open(str(path), 'rb') as w:
        sr = w.getframerate()
        x = np.frombuffer(w.readframes(w.getnframes()), dtype='<i2').astype(np.int16)
    return x, sr


# ---------------------------------------------------------------------------
# F0 by normalized autocorrelation (R0 design from vocoder_feats.py, extended)
# ---------------------------------------------------------------------------
_WIN1024 = np.array([.5 - .5 * math.cos(2 * math.pi * i / 1023.0) for i in range(1024)], dtype=np.float64)
_WIN512 = np.array([.5 - .5 * math.cos(2 * math.pi * i / 511.0) for i in range(512)], dtype=np.float64)
_WAC1024 = np.correlate(_WIN1024, _WIN1024, mode='full')[1023:]
_WAC1024 = _WAC1024 / _WAC1024[0]
_WAC512 = np.correlate(_WIN512, _WIN512, mode='full')[511:]
_WAC512 = _WAC512 / _WAC512[0]
_F0_RANGE = {1024: (18, 130), 512: (9, 65)}   # vocal-ish range 123..889 Hz (1024) / 246..1778 Hz (512)


def _first_peak_f0(norm, lo, hi, rel=0.85, floor=0.30):
    """Pick the shortest-lag local maximum of the normalized autocorrelation.

    norm[t] = (R(t)/R(0)) / WAC(t).  The shortest strong peak avoids the
    sub-harmonic bias of plain argmax (R(2T)/WAC(2T) >= R(T)/WAC(T) for a
    perfectly periodic signal).  Returns (lag_float, norm_peak, none) or
    (0.0, 0.0) when no peak is above floor.
    """
    seg = norm[lo:hi + 1]
    mx = float(seg.max())
    if mx < floor:
        return 0.0, 0.0
    thr = rel * mx
    for k in range(lo + 1, hi):
        v = norm[k]
        if v >= norm[k - 1] and v >= norm[k + 1] and v >= thr:
            a, b, c = norm[k - 1], norm[k], norm[k + 1]
            den = a - 2.0 * b + c
            d = 0.5 * (a - c) / den if abs(den) > 1e-12 else 0.0
            d = max(-0.5, min(0.5, d))
            return k + d, float(min(v, 1.5))
    k = int(np.argmax(seg)) + lo
    return float(k), mx


def f0_track(x, hop=160, win=1024, f_lo=123.0, f_hi=889.0, rel=0.85, floor=0.30):
    """Frame-wise F0 & R0 strength of a mono float signal (16 kHz).

    x: float array [-1,1].  Frames every `hop` samples, Hann `win` (1024 or 512).
    Returns dict of arrays: t (s, frame start), f0 (Hz), r0 (strength), lag.
    """
    x = np.asarray(x, dtype=np.float64)
    L = len(x)
    if L < win:
        x = np.concatenate([x, np.zeros(2 * win - L)])
        L = len(x)
    F = (L - win) // hop + 1
    idx = np.arange(F)[:, None] * hop + np.arange(win)[None, :]
    fr = x[idx]
    w = _WIN1024 if win == 1024 else _WIN512
    wac = _WAC1024 if win == 1024 else _WAC512
    nfft = 2 * win
    S = np.fft.rfft(fr * w[None, :], n=nfft, axis=1)
    ac = np.fft.irfft(S.real ** 2 + S.imag ** 2, n=nfft, axis=1)
    lo = max(2, int(math.floor(SR / f_hi)))
    hi = min(len(wac) - 2, int(math.ceil(SR / f_lo)))
    norm = ac[:, :hi + 2] / (ac[:, 0:1] + 1e-30) / wac[None, :hi + 2]
    f0 = np.zeros(F)
    r0 = np.zeros(F)
    for i in range(F):
        lag, r = _first_peak_f0(norm[i], lo, hi, rel=rel, floor=floor)
        if lag > 0:
            f0[i] = SR / lag
            r0[i] = r
    t = np.arange(F) * (hop / SR)
    return {'t': t, 'f0': f0, 'r0': r0, 'win': win, 'hop': hop}


def f0_median_span(track, t0, t1, r0_min=0.45):
    """Robust F0 of a time span: median of log-F0 over voiced frames in [t0, t1]."""
    t = track['t']
    m = (t >= t0) & (t < t1) & (track['r0'] >= r0_min) & (track['f0'] > 0)
    if m.sum() == 0:
        return None, 0
    f = track['f0'][m]
    return float(np.exp(np.median(np.log(f)))), int(m.sum())


# ---------------------------------------------------------------------------
# eSpeak-NG WASM Korean syllable TTS (cached)
# ---------------------------------------------------------------------------
_TTS_CACHE = {}


def tts_syllable(text, speed=140, pitch=99):
    """eSpeak-NG WASM ko syllable -> int16 16 kHz mono (silence-trimmed not here)."""
    key = (text, int(speed), int(pitch))
    if key in _TTS_CACHE:
        return _TTS_CACHE[key]
    out = subprocess.run([NODE, ESPEAK, 'ko', text, str(speed), str(pitch)],
                         stdout=subprocess.PIPE, check=True).stdout
    w = wave.open(io.BytesIO(out))
    sr = w.getframerate()
    x = np.frombuffer(w.readframes(w.getnframes()), dtype='<i2').astype(np.float32) / 32768.0
    raw = (np.clip(x, -1, 1) * 32767).astype('<i2').tobytes()
    y = subprocess.run(['ffmpeg', '-nostdin', '-v', 'error', '-f', 's16le', '-ar', str(sr),
                        '-ac', '1', '-i', 'pipe:0', '-ar', str(SR), '-ac', '1', '-f', 's16le', 'pipe:1'],
                       input=raw, stdout=subprocess.PIPE, check=True).stdout
    pcm = np.frombuffer(y, dtype='<i2').astype(np.int16)
    _TTS_CACHE[key] = pcm
    return pcm


def trim_silence(pcm_f, rel=0.02, pad_ms=4.0):
    """Trim leading/trailing near-silence of a float syllable."""
    a = np.abs(pcm_f)
    if len(a) == 0:
        return pcm_f
    thr = max(1e-4, rel * float(a.max()))
    nz = np.flatnonzero(a > thr)
    if len(nz) == 0:
        return pcm_f
    pad = int(pad_ms * SR / 1000.0)
    i0 = max(0, int(nz[0]) - pad)
    i1 = min(len(pcm_f), int(nz[-1]) + 1 + pad)
    return pcm_f[i0:i1]


def _fade(y, fin_ms=4.0, fout_ms=8.0):
    y = np.asarray(y, dtype=np.float64).copy()
    n_in = min(len(y), int(fin_ms * SR / 1000.0))
    n_out = min(len(y), int(fout_ms * SR / 1000.0))
    if n_in > 0:
        y[:n_in] *= np.linspace(0.0, 1.0, n_in)
    if n_out > 0:
        y[-n_out:] *= np.linspace(1.0, 0.0, n_out)
    return y


# natural F0 of eSpeak syllables (cached)
_NAT_F0 = {}


def natural_f0(text, speed=140, pitch=99):
    key = (text, int(speed), int(pitch))
    if key in _NAT_F0:
        return _NAT_F0[key]
    pcm = tts_syllable(text, speed, pitch)
    x = trim_silence(to_float(pcm))
    tr = f0_track(x, hop=160, win=1024, f_lo=70.0, f_hi=500.0, floor=0.30)
    f, n = f0_median_span(tr, 0.0, len(x) / SR + 1e-3, r0_min=0.45)
    if f is None:
        f = 120.0
    _NAT_F0[key] = float(f)
    return float(f)


def rubberband_pitch_tempo(x_float, pitch_ratio, tempo_ratio, formant='preserved'):
    """ffmpeg rubberband: pitch_ratio (>1 up), tempo_ratio (>1 faster/shorter)."""
    raw = (np.clip(x_float, -1, 1) * 32767).astype('<i2').tobytes()
    af = f'rubberband=pitch={pitch_ratio:.5f}:tempo={tempo_ratio:.5f}:formant={formant}'
    out = subprocess.run(['ffmpeg', '-nostdin', '-v', 'error', '-f', 's16le', '-ar', str(SR),
                          '-ac', '1', '-i', 'pipe:0', '-af', af, '-f', 's16le', 'pipe:1'],
                         input=raw, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout
    return np.frombuffer(out, dtype='<i2').astype(np.float64) / 32768.0


_VOC_CACHE = {}


def flatten_to(y, f_target, iters=2, win=512, hop=80):
    """Autotune a voiced syllable to constant f_target (removes the eSpeak pitch
    declination).  Time-varying resample rate(t) = f0(t)/f_target."""
    y = np.asarray(y, dtype=np.float64)
    for _ in range(iters):
        tr = f0_track(y, hop=hop, win=win, f_lo=f_target * 0.55, f_hi=f_target * 1.8,
                      rel=0.85, floor=0.30)
        f0, r0 = tr['f0'], tr['r0']
        ok = (f0 > 0) & (r0 > 0.35)
        if ok.sum() < 2:
            break
        ratio = np.ones(len(f0))
        ratio[ok] = np.clip(f_target / f0[ok], 0.6, 1.6)   # rate multiplies frequency
        idx = np.arange(len(f0))
        nearest = np.interp(idx, idx[ok], ratio[ok])
        t_frames = tr['t'] + 0.5 * win / SR
        rate_samples = np.interp(np.arange(len(y)) / SR, t_frames, nearest)
        pos = np.cumsum(rate_samples) - rate_samples[0]
        src = np.arange(len(y), dtype=np.float64)
        y = np.interp(pos, src, y, left=0.0, right=0.0)
    return y


def vocal_note_pcm(text, midi, dur_s, vib_hz=0.0, depth_cents=0.0, phase=0.0, speed=140, pitch=99):
    """Pitch-shifted, time-stretched sung syllable of exactly round(dur_s*SR) samples.

    TTS syllable -> trim -> rubberband (pitch = target_f0 / measured natural F0,
    tempo = natural_dur / dur_s, formant preserved) -> crop/pad -> autotune flatten
    (removes eSpeak pitch declination so the note holds its pitch) -> optional
    vibrato by time-varying resample rate(t) = 2^(c(t)/1200),
    c(t) = depth_cents * ramp(t) * sin(2π vib_hz t + phase).
    """
    key = (text, int(midi), int(round(dur_s * 1000)), round(float(vib_hz), 2),
           round(float(depth_cents), 1), round(float(phase), 3), int(speed), int(pitch))
    if key in _VOC_CACHE:
        return _VOC_CACHE[key].copy()
    natt = natural_f0(text, speed, pitch)
    f_tgt = midi_to_hz(midi)
    pitch_ratio = f_tgt / natt
    x = trim_silence(to_float(tts_syllable(text, speed, pitch)))
    nat_dur = len(x) / SR
    tempo_ratio = nat_dur / max(dur_s, 1e-3)
    y = rubberband_pitch_tempo(x, pitch_ratio, tempo_ratio, formant='preserved')
    N = int(round(dur_s * SR))
    if len(y) < N:
        y = np.concatenate([y, np.zeros(N - len(y))])
    else:
        y = y[:N]
    y = flatten_to(y, f_tgt, iters=2, win=512, hop=80)
    if vib_hz > 0 and depth_cents != 0.0:
        t = np.arange(N) / SR
        ramp = np.clip(t / 0.06, 0.0, 1.0) * np.clip((dur_s - t) / 0.08, 0.0, 1.0)
        c = depth_cents * ramp * np.sin(2.0 * math.pi * vib_hz * t + phase)
        rate = np.power(2.0, c / 1200.0)
        pos = np.cumsum(rate) - rate[0]
        src_idx = np.arange(N, dtype=np.float64)
        y = np.interp(pos, src_idx, y, left=0.0, right=0.0)
    y = _fade(y, 4.0, 10.0)
    y = y.astype(np.float32)
    _VOC_CACHE[key] = y
    return y.copy()


# ---------------------------------------------------------------------------
# drum synthesis (same timbre design as interference.py make_percussive_135bpm)
# ---------------------------------------------------------------------------
def _norm_peak(x, peak=1.0):
    m = float(np.abs(x).max())
    return x * (peak / m) if m > 0 else x


def _band_noise(L, lo, hi, rng):
    w = rng.normal(0.0, 1.0, L)
    X = np.fft.rfft(w)
    f = np.fft.rfftfreq(L, 1.0 / SR)
    X[(f < lo) | (f > hi)] = 0.0
    return np.fft.irfft(X, n=L)


def _kick_template(seed=11):
    L = int(0.22 * SR)
    t = np.arange(L) / SR
    f = 52.0 + 95.0 * np.exp(-t / 0.022)
    ph = 2 * np.pi * np.cumsum(f) / SR
    s = np.exp(-t / 0.075) * np.sin(ph)
    r = np.random.RandomState(seed)
    click = r.normal(0, 1, int(0.003 * SR)) * np.exp(-np.arange(int(0.003 * SR)) / (0.0008 * SR))
    s[:len(click)] += 0.25 * click
    return _norm_peak(s)


def _snare_template(seed=23):
    L = int(0.18 * SR)
    t = np.arange(L) / SR
    r = np.random.RandomState(seed)
    nz = _band_noise(L, 180.0, 5500.0, r)
    body = np.sin(2 * np.pi * 190.0 * t) * np.exp(-t / 0.030)
    s = 0.85 * nz * np.exp(-t / 0.045) / (np.std(nz) + 1e-9) + 0.45 * body
    return _norm_peak(s)


def _hihat_template(seed=37):
    L = int(0.08 * SR)
    t = np.arange(L) / SR
    r = np.random.RandomState(seed)
    nz = _band_noise(L, 5000.0, 7900.0, r)
    s = nz * np.exp(-t / 0.016) / (np.std(nz) + 1e-9)
    return _norm_peak(s)


DRUM_TEMPLATES = {0: _kick_template(), 1: _snare_template(), 2: _hihat_template()}
DRUM_NAMES = {0: 'kick', 1: 'snare', 2: 'hihat'}


def add_hit(buf, start_sample, sig, amp):
    if start_sample >= len(buf) or start_sample + len(sig) <= 0:
        return
    a = max(0, start_sample)
    b = min(len(buf), start_sample + len(sig))
    buf[a:b] += amp * sig[a - start_sample:b - start_sample]


def drum_pattern_bar():
    """One bar (4 beats) of the 135 BPM groove -> list of (beat_in_bar, instr, amp)."""
    hits = []
    for i, a in enumerate((1.0, 0.86, 0.96, 0.86)):
        hits.append((float(i), 0, a))
    for i in (1, 3):
        hits.append((float(i), 1, 0.78))
    for k in range(8):
        a = 0.62 if k % 2 == 1 else 0.30
        hits.append((k * 0.5, 2, a))
    return hits


def render_drum_hits(total_samples, hits, sr=SR):
    """hits: list of (time_s, instr, amp) -> float64 mono buffer."""
    y = np.zeros(total_samples, dtype=np.float64)
    for t, instr, amp in hits:
        add_hit(y, int(round(t * sr)), DRUM_TEMPLATES[int(instr)], float(amp))
    return y


# ---------------------------------------------------------------------------
# bass / chord additive synthesis
# ---------------------------------------------------------------------------
def adsr(n, sr=SR, a_ms=6.0, d_ms=80.0, s=0.75, r_ms=25.0):
    env = np.full(n, float(s), dtype=np.float64)
    na = min(n, int(a_ms * sr / 1000.0))
    nr = min(n, int(r_ms * sr / 1000.0))
    if na > 0:
        env[:na] = np.linspace(0.0, 1.0, na)
    nd = min(n - na, int(d_ms * sr / 1000.0))
    if nd > 0:
        env[na:na + nd] = np.linspace(1.0, s, nd)
    if nr > 0:
        env[-nr:] *= np.linspace(1.0, 0.0, nr)
    return env


def synth_bass_note(midi, dur_s, amp=1.0):
    n = max(1, int(round(dur_s * SR)))
    t = np.arange(n) / SR
    f = midi_to_hz(midi)
    w = np.sin(2 * np.pi * f * t) + 0.40 * np.sin(2 * np.pi * 2 * f * t + 0.3) \
        + 0.18 * np.sin(2 * np.pi * 3 * f * t + 0.7) + 0.06 * np.sin(2 * np.pi * 4 * f * t)
    return amp * w * adsr(n, a_ms=5.0, d_ms=120.0, s=0.72, r_ms=30.0)


def synth_chord_note(midi, dur_s, amp=1.0, detune=0.0):
    n = max(1, int(round(dur_s * SR)))
    t = np.arange(n) / SR
    f = midi_to_hz(midi) * (1.0 + detune)
    w = np.sin(2 * np.pi * f * t) + 0.50 * np.sin(2 * np.pi * 2 * f * t + 0.2) \
        + 0.22 * np.sin(2 * np.pi * 3 * f * t + 0.5) + 0.10 * np.sin(2 * np.pi * 4 * f * t + 0.1)
    return amp * w * adsr(n, a_ms=35.0, d_ms=150.0, s=0.70, r_ms=70.0)


# ---------------------------------------------------------------------------
# score (original composition, key of A minor, 135 BPM, 4/4)
# ---------------------------------------------------------------------------
# Chord voicings (MIDI): root (bass register), quality, pad notes
CHORDS = {
    'Am': {'root_midi': 45, 'bass_midi': 33, 'quality': 1, 'pad': [45, 48, 52]},   # A2 C3 E3
    'F':  {'root_midi': 41, 'bass_midi': 29, 'quality': 0, 'pad': [41, 45, 48]},   # F2 A2 C3
    'C':  {'root_midi': 48, 'bass_midi': 36, 'quality': 0, 'pad': [48, 52, 55]},   # C3 E3 G3
    'G':  {'root_midi': 43, 'bass_midi': 31, 'quality': 0, 'pad': [43, 47, 50]},   # G2 B2 D3
}
PROGRESSION = ['Am', 'F', 'C', 'G']   # one chord per bar

# Original lyrics + melody: (beat_offset_in_phrase, dur_beats, midi, syllable)
VERSE = [
    (0.0, 0.5, 69, '달'), (0.5, 0.5, 69, '빛'), (1.0, 1.0, 72, '아'), (2.0, 0.5, 71, '래'),
    (2.5, 0.5, 69, '걸'), (3.0, 1.0, 64, '어'),
    (4.0, 0.75, 69, '가'), (4.75, 1.25, 65, '요'), (6.0, 0.5, 72, '바'), (6.5, 0.5, 69, '람'),
    (7.0, 1.0, 67, '따'),
    (8.0, 0.5, 64, '라'), (8.5, 0.5, 67, '노'), (9.0, 1.5, 72, '래'), (10.5, 0.5, 71, '해'),
    (11.0, 1.0, 67, '요'),
    (12.0, 0.5, 62, '꿈'), (12.5, 0.5, 67, '을'), (13.0, 0.5, 71, '그'), (13.5, 0.5, 69, '려'),
    (14.0, 2.0, 67, '요'),
]
CHORUS = [
    (0.0, 0.5, 69, '라'), (0.5, 0.5, 72, '라'), (1.0, 1.0, 76, '라'), (2.0, 0.5, 74, '노'),
    (2.5, 0.5, 72, '래'), (3.0, 1.0, 71, '해'),
    (4.0, 0.5, 69, '빛'), (4.5, 0.5, 72, '나'), (5.0, 1.5, 69, '는'), (6.5, 0.5, 67, '별'),
    (7.0, 1.0, 65, '을'),
    (8.0, 0.5, 64, '따'), (8.5, 0.5, 67, '라'), (9.0, 1.5, 72, '서'), (10.5, 0.5, 71, '가'),
    (11.0, 1.0, 72, '요'),
    (12.0, 0.5, 74, '함'), (12.5, 0.5, 71, '께'), (13.0, 0.5, 69, '가'), (13.5, 0.5, 67, '요'),
    (14.0, 2.0, 67, '워'),
]
# bridge: two long sung vowels with vibrato (0.6-1.2 s range: 2.5 beats = 1.111 s)
BRIDGE = [
    (0.0, 2.5, 69, '아'),
    (4.0, 2.5, 72, '오'),
]
PHRASES = {'verse': (VERSE, 4), 'chorus': (CHORUS, 4), 'bridge': (BRIDGE, 2)}

LONG_MIN_S = 0.6
VIB_HZ_SET = (5.0, 5.3, 5.6, 5.9, 5.5, 5.8)
VIB_DEPTH_CENTS = 40.0

# 52 bars = 92.44 s (1.54 min) @135 BPM
SONG_PLAN = [
    ('intro', 2), ('verse', 4), ('verse', 4), ('chorus', 4), ('chorus', 4),
    ('bridge', 2), ('break', 2),
    ('verse', 4), ('verse', 4), ('chorus', 4), ('chorus', 4),
    ('bridge', 2), ('chorus', 4), ('chorus', 4), ('outro', 2),
]


def make_score(plan=None, bpm=BPM, transpose=0):
    """Build the truth score (events & sections) for the composed song.

    Returns dict with bpm, beat_s, bar_s, total_bars, duration_s, sections,
    vocal [(start_s,dur_s,midi,text,long,vibrato,vib_hz,vib_phase)],
    drums [(time_s,instr,amp)], bass [(start_s,dur_s,midi)], chords [(start_s,dur_s,name,root,quality)]
    """
    plan = plan or SONG_PLAN
    beat = 60.0 / bpm
    bar = 4.0 * beat
    sections = []
    vocal, drums, bass, chords = [], [], [], []
    bar0 = 0
    vib_idx = 0
    for sec_name, n_bars in plan:
        start_s = bar0 * bar
        end_s = (bar0 + n_bars) * bar
        sections.append({'name': sec_name, 'start_bar': bar0, 'n_bars': n_bars,
                         'start_s': round(start_s, 5), 'end_s': round(end_s, 5)})
        if sec_name == 'break':
            bar0 += n_bars
            continue
        for b in range(n_bars):
            bar_idx = bar0 + b
            t_bar = bar_idx * bar
            ch_name = PROGRESSION[bar_idx % 4]
            ch = CHORDS[ch_name]
            chords.append({'start_s': round(t_bar, 5), 'dur_s': round(bar, 5), 'name': ch_name,
                           'root': ch['root_midi'], 'quality': ch['quality'],
                           'pad': ch['pad'], 'bass_midi': ch['bass_midi']})
            # bass: 2 notes per bar (beats 0 and 2)
            for btoff in (0.0, 2.0):
                bass.append({'start_s': round(t_bar + btoff * beat, 5),
                             'dur_s': round(1.6 * beat, 5), 'midi': ch['bass_midi']})
            # drums
            for (b_in_bar, instr, amp) in drum_pattern_bar():
                drums.append({'time_s': round(t_bar + b_in_bar * beat, 5),
                              'instr': instr, 'amp': amp})
        if sec_name in PHRASES:
            phrase, _ = PHRASES[sec_name]
            for (boff, dbeats, midi, text) in phrase:
                start = start_s + boff * beat
                dur = dbeats * beat
                is_long = dur >= LONG_MIN_S
                vib_hz = VIB_HZ_SET[vib_idx % len(VIB_HZ_SET)] if is_long else 0.0
                vib_phase = (vib_idx * 0.7) % (2 * math.pi)
                if is_long:
                    vib_idx += 1
                vocal.append({'start_s': round(start, 5), 'dur_s': round(dur, 5),
                              'midi': int(midi + transpose), 'text': text,
                              'codepoint': ord(text), 'long': bool(is_long),
                              'vibrato': bool(is_long), 'vib_hz': round(vib_hz, 2),
                              'vib_phase': round(vib_phase, 3),
                              'section': sec_name})
        bar0 += n_bars
    vocal.sort(key=lambda v: v['start_s'])
    return {'bpm': bpm, 'beat_s': round(beat, 6), 'bar_s': round(bar, 6),
            'total_bars': bar0, 'duration_s': round(bar0 * bar, 5),
            'sections': sections, 'vocal': vocal, 'drums': drums, 'bass': bass,
            'chords': chords}


# ---------------------------------------------------------------------------
# render the song (stems + mix)
# ---------------------------------------------------------------------------
def render_song(score, levels=None, collect_stems=True, sr=SR):
    """Synthesize the multitrack song from the score.

    levels: dict of stem RMS targets (linear, relative to full scale) for
    vocal / drums / bass / chords.  Returns dict with float64 stems & mix.
    """
    levels = levels or {'vocal': 0.090, 'drums': 0.070, 'bass': 0.060, 'chords': 0.035}
    n = int(round(score['duration_s'] * sr))
    vocal = np.zeros(n, dtype=np.float64)
    drums_hits = [(h['time_s'], h['instr'], h['amp']) for h in score['drums']]
    drums = render_drum_hits(n, drums_hits, sr)
    bass = np.zeros(n, dtype=np.float64)
    chords = np.zeros(n, dtype=np.float64)

    for v in score['vocal']:
        pcm = vocal_note_pcm(v['text'], v['midi'], v['dur_s'],
                             vib_hz=v.get('vib_hz', 0.0),
                             depth_cents=VIB_DEPTH_CENTS if v.get('vibrato') else 0.0,
                             phase=v.get('vib_phase', 0.0))
        a = int(round(v['start_s'] * sr))
        b = min(n, a + len(pcm))
        vocal[a:b] += pcm[:b - a]

    for bnote in score['bass']:
        w = synth_bass_note(bnote['midi'], bnote['dur_s'], amp=1.0)
        a = int(round(bnote['start_s'] * sr))
        b = min(n, a + len(w))
        bass[a:b] += w[:b - a]

    for c in score['chords']:
        dur = c['dur_s'] * 0.98
        for k, mnote in enumerate(c['pad']):
            w = synth_chord_note(mnote, dur, amp=1.0, detune=0.0015 * (k - 1))
            a = int(round(c['start_s'] * sr))
            b = min(n, a + len(w))
            chords[a:b] += w[:b - a]

    def norm_rms(x, target):
        r = float(np.sqrt((x ** 2).mean())) if len(x) else 0.0
        return x * (target / r) if r > 1e-12 else x

    vocal = norm_rms(vocal, levels['vocal'])
    drums = norm_rms(drums, levels['drums'])
    bass = norm_rms(bass, levels['bass'])
    chords = norm_rms(chords, levels['chords'])
    mix = vocal + drums + bass + chords
    pk = float(np.abs(mix).max())
    g = 0.95 / pk if pk > 0.95 else 1.0
    mix = mix * g
    out = {'mix': mix, 'g': g}
    if collect_stems:
        out.update({'vocal': vocal * g, 'drums': drums * g, 'bass': bass * g, 'chords': chords * g})
    return out


# ---------------------------------------------------------------------------
# streaming-friendly synthesis for the 1-hour medley (chunk on the fly)
# ---------------------------------------------------------------------------
_MEDLEY_SYL_BANK = None


def medley_syllable_bank(texts=None):
    """Pre-synthesize (once) TTS base for a small syllable bank so the 1-hour
    medley can be rendered in chunks on the fly without repeated node calls."""
    global _MEDLEY_SYL_BANK
    if _MEDLEY_SYL_BANK is None:
        texts = texts or sorted({v[3] for v in VERSE + CHORUS + BRIDGE})
        _MEDLEY_SYL_BANK = {t: to_float(tts_syllable(t, 140, 99)) for t in texts}
    return _MEDLEY_SYL_BANK


def medley_chunk_section(section):
    """Render one medley section {bpm, kind(verse/chorus/bridge/intro/silence), n_bars, transpose}
    into a float64 mono buffer (no disk)."""
    bpm = float(section['bpm'])
    beat = 60.0 / bpm
    bar = 4.0 * beat
    n = int(round(section['n_bars'] * bar * SR)) if section['kind'] != 'silence' else int(round(section['duration_s'] * SR))
    if section['kind'] == 'silence':
        return np.zeros(n, dtype=np.float64), []
    vocal = np.zeros(n, dtype=np.float64)
    drums = np.zeros(n, dtype=np.float64)
    bass = np.zeros(n, dtype=np.float64)
    chords = np.zeros(n, dtype=np.float64)
    hits = []
    vib_i = 0
    for b in range(section['n_bars']):
        t_bar = b * bar
        ch_name = PROGRESSION[b % 4]
        ch = CHORDS[ch_name]
        for (b_in_bar, instr, amp) in drum_pattern_bar():
            hits.append((t_bar + b_in_bar * beat, instr, amp))
        for btoff in (0.0, 2.0):
            w = synth_bass_note(ch['bass_midi'], 1.6 * beat)
            a = int(round((t_bar + btoff * beat) * SR)); bb = min(n, a + len(w))
            if a < n:
                bass[a:bb] += w[:bb - a]
        for k, mnote in enumerate(ch['pad']):
            w = synth_chord_note(mnote, bar * 0.98, detune=0.0015 * (k - 1))
            a = int(round(t_bar * SR)); bb = min(n, a + len(w))
            if a < n:
                chords[a:bb] += w[:bb - a]
    phrase, _ = PHRASES.get(section['kind'], (None, 0))
    if phrase:
        for (boff, dbeats, midi, text) in phrase:
            dur = dbeats * beat
            is_long = dur >= LONG_MIN_S
            vib_hz = VIB_HZ_SET[vib_i % len(VIB_HZ_SET)] if is_long else 0.0
            if is_long:
                vib_i += 1
            pcm = vocal_note_pcm(text, int(midi + section.get('transpose', 0)), dur,
                                 vib_hz=vib_hz,
                                 depth_cents=VIB_DEPTH_CENTS if is_long else 0.0,
                                 phase=0.3)   # fixed phase -> bounded vocal cache
            a = int(round(boff * beat * SR)); bb = min(n, a + len(pcm))
            if a < n:
                vocal[a:bb] += pcm[:bb - a]
    drums = render_drum_hits(n, hits)
    def nr(x, t):
        r = float(np.sqrt((x ** 2).mean()))
        return x * (t / r) if r > 1e-12 else x
    mix = nr(vocal, 0.090) + nr(drums, 0.070) + nr(bass, 0.060) + nr(chords, 0.035)
    pk = float(np.abs(mix).max())
    if pk > 0.95:
        mix *= 0.95 / pk
    return mix, hits


def medley_section_plan(total_s=3600.0, seed=20261228):
    """Build the 1-hour medley section list: tempo changes, drum/chords/long-vowel/
    vibrato/silence. Returns list of {bpm, kind, n_bars, transpose, start_s, duration_s}."""
    rng = np.random.RandomState(seed)
    tempo_cycle = [135.0, 120.0, 150.0, 90.0, 135.0]
    kinds = ['verse', 'chorus', 'intro', 'verse', 'chorus', 'bridge']
    secs = []
    t = 0.0
    ci = 0
    while t < total_s - 1e-6:
        bpm = tempo_cycle[ci % len(tempo_cycle)]
        kind = kinds[ci % len(kinds)]
        if ci % len(tempo_cycle) == len(tempo_cycle) - 1:
            # a 2 s silence after each tempo cycle
            secs.append({'bpm': bpm, 'kind': 'silence', 'n_bars': 0, 'transpose': 0,
                         'start_s': t, 'duration_s': 2.0})
            t += 2.0
            if t >= total_s - 1e-6:
                break
        n_bars = 4 if kind != 'bridge' else 2
        beat = 60.0 / bpm
        dur = n_bars * 4 * beat
        secs.append({'bpm': bpm, 'kind': kind, 'n_bars': n_bars, 'transpose': 0,
                     'start_s': t, 'duration_s': dur})
        t += dur
        ci += 1
    return secs


if __name__ == '__main__':
    # self-test: build score, print a summary
    sc = make_score()
    print('bars', sc['total_bars'], 'duration_s', sc['duration_s'],
          'vocal', len(sc['vocal']), 'drums', len(sc['drums']),
          'bass', len(sc['bass']), 'chords', len(sc['chords']))
    print('long notes', sum(1 for v in sc['vocal'] if v['long']))
