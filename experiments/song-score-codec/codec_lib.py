#!/usr/bin/env python3
"""codec_lib.py — WSSC1 song/score event token codec (binary) + θ-PLL runner +
beat-grid drum fingerprint used by the song-score-codec benchmark.

Reused confirmed code (unchanged):
  * ThetaPLLBezierLong   = experiments/real-human-stream-remix/remix_lib.py
                           (ThetaPLLBezier + deque rebase fix for >81.4 s streams)
  * sep_core.process_batch = experiments/speech-sep-light/sep_core.py (B_fluxgate)
  * rank15_core.sketch / band edges = wkappbot-sdk/experiments/rank15-expansion

WSSC1 binary format (16 B header + records)
-------------------------------------------
Header (16 B, little endian):
  0..5   magic b'WSSC1\\x00'
  6..7   sr_khz     u16   (16)
  8..9   tick_ms    u16   (10  — timeline tick = 10 ms)
  10..11 tempo_q8   u16   (round(bpm * 256), initial tempo)
  12..15 duration_ms u32

Record (4 B base + 0/1 B optional), in time order:
  id        u16  source=0 vocal: Hangul syllable codepoint (0xAC00..0xD7A3)
                 rest token: id = 1..8191 -> advance clock by id ticks (10 ms);
                             id = 0 -> meta record (e.g. Δtempo)
                 source=1 drum: instrument id (0 kick, 1 snare, 2 hihat)
                 source=2 bass: 0
                 source=3 chord: quality id (0 major, 1 minor, 2 dim, 3 sus4)
  source_id u8   bits[3:0] source (0 vocal, 1 drum, 2 bass, 3 chord)
                 bit 7 = optional byte follows
  midi_note u8   0..127; 0 = silence / percussion (drum & rest)
                 vocal: MIDI pitch; bass: MIDI pitch; chord: root MIDI pitch
  optional flagsΔtempo u8 (present iff source_id bit7):
                 bit7 = 0 : flags bitmask  bit0 long vowel (>=0.6 s), bit1 vibrato (4.5-6.5 Hz)
                 bit7 = 1 : Δtempo, low 7 bits = signed two's-complement s in [-64,63],
                            tempo ratio = 2^(s/16); applies from this record on.

Clock rules: decoder clock starts at 0; a rest record advances it; every other
record is placed at the current clock (simultaneous events share a time and need
no rest between them).  Canonical order at the same time: drum, bass, chord, vocal.
"""
from __future__ import annotations

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['real-human-stream-remix/remix_lib.py']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import math
import pathlib
import struct
import sys

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'real-human-stream-remix'))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'speech-sep-light'))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'rank15-expansion'))

import remix_lib as R                  # noqa: E402  (ThetaPLLBezierLong, TempoHinter)
import rank15_core as core             # noqa: E402

ThetaPLLBezierLong = R.ThetaPLLBezierLong
TempoHinter = R.TempoHinter

SR = 16000
HOP = 160
FRAME = 320
NFFT_FRAME = 512
HANN = np.array([.5 - .5 * math.cos(2 * math.pi * i / (NFFT_FRAME - 1)) for i in range(NFFT_FRAME)])
FREQ = np.arange(NFFT_FRAME // 2 + 1) * SR / NFFT_FRAME

MAGIC = b'WSSC1\x00'
HEADER_FMT = '<6sHHHI'
HEADER_SIZE = struct.calcsize(HEADER_FMT)   # 16

SRC_VOCAL, SRC_DRUM, SRC_BASS, SRC_CHORD = 0, 1, 2, 3
SRC_ORDER = {SRC_DRUM: 0, SRC_BASS: 1, SRC_CHORD: 2, SRC_VOCAL: 3}
FLAG_LONG = 1
FLAG_VIB = 2
REST_MAX = 0x1FFF
HANGUL_LO, HANGUL_HI = 0xAC00, 0xD7A3

DRUM_NAMES = {0: 'kick', 1: 'snare', 2: 'hihat'}


# ---------------------------------------------------------------------------
# θ-PLL runner (same arithmetic as remix_lib.StreamingRunner.step for θ part)
# ---------------------------------------------------------------------------
def theta_run(pcm_float, det=None, record_gate=True):
    """Feed 10 ms hops of a float signal (-1..1) to the θ-PLL (20 ms frames).

    Mirrors remix_lib.StreamingRunner: a 640-sample rolling buffer; every odd
    hop the last 320 samples (20 ms) give rms / zcr / hf_ratio -> det.step().
    Returns dict: boundaries [{frame,time_s,rate_sps,interval_frames,run_frames}],
    gate (bool array per θ frame), n_theta_frames, det.
    """
    det = det if det is not None else ThetaPLLBezierLong()
    pcm16 = np.round(np.clip(pcm_float, -1.0, 1.0) * 32767.0).astype(np.int16)
    buf = np.zeros(4 * HOP, dtype=np.int16)
    n_hops = len(pcm16) // HOP
    boundaries = []
    gate = []
    frame_idx = -1
    last_bf = -100000
    for hi in range(n_hops):
        buf[:3 * HOP] = buf[HOP:]
        buf[3 * HOP:] = pcm16[hi * HOP:(hi + 1) * HOP]
        if hi % 2 == 1 and hi >= 1:
            fr = buf[4 * HOP - FRAME:].astype(np.float64) / 32768.0
            rms = float(np.sqrt((fr * fr).mean()))
            sg = np.signbit(fr).astype(np.int8)
            zcr = float((np.diff(sg) != 0).sum()) / float(FRAME - 1)
            d = np.diff(fr)
            hf = float((d * d).mean()) / (float((fr * fr).mean()) + 1e-12)
            o = det.step(rms, zcr, hf)
            boundary, rate_sps, period_ms, g, phi, locked, env, run_fr = o
            frame_idx += 1
            gate.append(bool(g))
            if boundary:
                iv = frame_idx - last_bf if last_bf >= 0 else None
                boundaries.append({'frame': frame_idx, 'time_s': round(frame_idx * 0.02, 3),
                                   'rate_sps': round(float(rate_sps), 3),
                                   'interval_frames': iv, 'run_frames': int(run_fr)})
                last_bf = frame_idx
    return {'boundaries': boundaries,
            'gate': np.array(gate, dtype=bool) if record_gate else None,
            'n_theta_frames': frame_idx + 1, 'det': det}


class ThetaStream:
    """Stateful streaming θ-PLL (same arithmetic as theta_run) that carries its
    deque pointers and frame index across chunks — used by the 1-hour medley."""

    def __init__(self):
        self.det = ThetaPLLBezierLong()
        self.buf = np.zeros(4 * HOP, dtype=np.int16)
        self.hop_idx = -1
        self.frame_idx = -1
        self.last_bf = -100000
        self.n_theta_frames = 0
        self.max_ft = 0
        self.max_mt = 0
        self.min_ft_after_rebase = None

    def step_hop(self, hop_i16):
        """Feed one 10 ms hop (160 int16 samples); returns boundary dict or None."""
        self.hop_idx += 1
        self.buf[:3 * HOP] = self.buf[HOP:]
        self.buf[3 * HOP:] = hop_i16
        if self.hop_idx % 2 == 1 and self.hop_idx >= 1:
            fr = self.buf[4 * HOP - FRAME:].astype(np.float64) / 32768.0
            rms = float(np.sqrt((fr * fr).mean()))
            sg = np.signbit(fr).astype(np.int8)
            zcr = float((np.diff(sg) != 0).sum()) / float(FRAME - 1)
            d = np.diff(fr)
            hf = float((d * d).mean()) / (float((fr * fr).mean()) + 1e-12)
            o = self.det.step(rms, zcr, hf)
            boundary, rate_sps, period_ms, g, phi, locked, env, run_fr = o
            self.frame_idx += 1
            self.n_theta_frames += 1
            self.max_ft = max(self.max_ft, self.det._ft)
            self.max_mt = max(self.max_mt, self.det._mt)
            if boundary:
                iv = self.frame_idx - self.last_bf if self.last_bf >= 0 else None
                self.last_bf = self.frame_idx
                return {'frame': self.frame_idx, 'time_s': round(self.frame_idx * 0.02, 3),
                        'rate_sps': round(float(rate_sps), 3), 'interval_frames': iv,
                        'run_frames': int(run_fr)}
        return None


# ---------------------------------------------------------------------------
# WSSC1 encoder / decoder
# ---------------------------------------------------------------------------
def encode_stream(events, duration_ms, tempo_q8=None, tick_ms=10, sr_khz=16, bpm=None):
    """events: iterable of dicts {t_ms, source, id, midi, flags (opt), dtempo (opt int s)}.

    Event times are quantised to ticks (tick_ms, default 10 ms).  Returns (blob, stats).
    Encoding is deterministic: stable sort by (t_tick, SRC_ORDER[source]) and rest
    tokens (id = delta ticks) fill the gaps.
    """
    evs = list(events)
    for e in evs:
        e['_tick'] = int(round(int(e['t_ms']) / float(tick_ms)))
    evs.sort(key=lambda e: (e['_tick'], SRC_ORDER.get(int(e['source']), 9),
                            int(e.get('id', 0)), int(e.get('midi', 0))))
    if tempo_q8 is None:
        tempo_q8 = int(round((bpm if bpm is not None else 135.0) * 256.0))
    out = bytearray(struct.pack(HEADER_FMT, MAGIC, int(sr_khz), int(tick_ms),
                                int(tempo_q8) & 0xFFFF, int(duration_ms) & 0xFFFFFFFF))
    cur_tick = 0
    n_rest = 0
    n_meta = 0
    n_flagbytes = 0
    for e in evs:
        t_tick = int(e['_tick'])
        delta = t_tick - cur_tick
        if delta < 0:
            raise ValueError(f'negative delta {delta} at tick={t_tick}')
        while delta > 0:
            r = min(delta, REST_MAX)
            out += struct.pack('<HBB', r, SRC_VOCAL, 0)
            n_rest += 1
            delta -= r
            cur_tick += r
        src = int(e['source'])
        eid = int(e.get('id', 0))
        midi = int(e.get('midi', 0))
        opt = None
        if e.get('dtempo') is not None:
            s = int(e['dtempo'])
            if not -64 <= s <= 63:
                raise ValueError('dtempo out of range')
            opt = 0x80 | (s & 0x7F)
        elif e.get('flags'):
            opt = int(e['flags']) & 0x7F
        srcb = (src & 0x0F) | (0x80 if opt is not None else 0)
        out += struct.pack('<HBB', eid & 0xFFFF, srcb, midi & 0xFF)
        if opt is not None:
            out += struct.pack('<B', opt)
            n_flagbytes += 1
        if src == SRC_VOCAL and eid == 0 and opt is not None:
            n_meta += 1
    return bytes(out), {'n_events': len(evs), 'n_rest': n_rest, 'n_meta': n_meta,
                        'n_flagbytes': n_flagbytes, 'n_bytes': len(out)}


def decode_stream(blob):
    """Parse a WSSC1 blob -> (header dict, events list, meta list)."""
    if len(blob) < HEADER_SIZE:
        raise ValueError('short blob')
    magic, sr_khz, tick_ms, tempo_q8, duration_ms = struct.unpack_from(HEADER_FMT, blob, 0)
    if magic != MAGIC:
        raise ValueError('bad magic')
    hdr = {'sr_khz': sr_khz, 'tick_ms': tick_ms, 'tempo_q8': tempo_q8,
           'tempo': tempo_q8 / 256.0, 'duration_ms': duration_ms}
    p = HEADER_SIZE
    clock_tick = 0
    tempo = tempo_q8 / 256.0
    events = []
    metas = []
    n = len(blob)
    while p + 4 <= n:
        eid, srcb, midi = struct.unpack_from('<HBB', blob, p)
        p += 4
        opt = None
        if srcb & 0x80:
            if p + 1 > n:
                raise ValueError('truncated optional byte')
            opt = blob[p]
            p += 1
        src = srcb & 0x0F
        if src == SRC_VOCAL and eid < HANGUL_LO:
            if eid == 0:
                if opt is not None and (opt & 0x80):
                    s = opt & 0x7F
                    if s >= 64:
                        s -= 128
                    tempo = tempo * (2.0 ** (s / 16.0))
                    metas.append({'time_ms': clock_tick * tick_ms, 'type': 'dtempo', 's': s,
                                  'tempo': round(tempo, 4)})
                continue
            clock_tick += eid
            continue
        flags = None
        dtempo = None
        if opt is not None:
            if opt & 0x80:
                s = opt & 0x7F
                if s >= 64:
                    s -= 128
                dtempo = s
                tempo = tempo * (2.0 ** (s / 16.0))
                metas.append({'time_ms': clock_tick * tick_ms, 'type': 'dtempo', 's': s,
                              'tempo': round(tempo, 4)})
            else:
                flags = opt
        events.append({'time_ms': clock_tick * tick_ms, 'source': src, 'id': eid, 'midi': midi,
                       'flags': flags, 'dtempo': dtempo, 'tempo': round(tempo, 4)})
    return hdr, events, metas


# ---------------------------------------------------------------------------
# band flux & beat-grid drum fingerprint
# ---------------------------------------------------------------------------
BANDS = {'low': (45.0, 170.0), 'mid': (1500.0, 4500.0), 'high': (5500.0, 7950.0),
         'full': (70.0, 7950.0)}


def band_flux(x_float, band='full'):
    """10 ms-frame half-wave rectified log-energy flux in a frequency band.

    x_float: 16 kHz mono float signal.  Frame = 512-sample Hann, hop 160 (10 ms).
    Returns (flux array length F, frame energy array)."""
    x = np.asarray(x_float, dtype=np.float64)
    F = max(0, (len(x) - NFFT_FRAME) // HOP + 1)
    if F == 0:
        return np.zeros(0), np.zeros(0)
    idx = np.arange(F)[:, None] * HOP + np.arange(NFFT_FRAME)[None, :]
    P = np.abs(np.fft.rfft(x[idx] * HANN[None, :], axis=1)) ** 2
    lo, hi = BANDS[band]
    m = (FREQ >= lo) & (FREQ <= hi)
    e = P[:, m].sum(axis=1)
    le = np.log1p(e * 1e2)
    fl = np.zeros(F)
    fl[1:] = np.maximum(0.0, le[1:] - le[:-1])
    return fl, e


def beat_fingerprint(x_float, win=400, lo=30, hi=100, step=5, z_thr=9.0, tol_frames=2.0):
    """Beat-grid drum fingerprint v3 (causal rolling comb z-statistic).

    Onset strength s[t] = low-band flux + mid-band flux + high-band flux
    (10 ms frames, 512/160 Hann).  For every rolling 4 s window [t-win, t):
      * autocorrelation over lags 30..100 frames (60..200 BPM) suggests candidate
        beat periods (local maxima >= 0.4*max, plus their /2, /3 sub-multiples);
      * each candidate period P (refined +/-0.75 frame, 0.25 step) and phase φ
        (0.5 frame step) is scored by the comb z-statistic
            z = (mean_on_grid - mean_all) * sqrt(K) / std_all
        (a matched filter for a periodic pulse train; peak at the true beat grid);
      * the best (P, φ) gives period, phase, z (confidence), bpm = 6000/P.
    active = z >= z_thr (drum mode); near_grid[t] = distance to the nearest
    8th-note grid point (φ + k*P/2) <= tol_frames.

    Returns dict of per-frame arrays: period, phase_abs (frame index mod P of a
    beat-grid point), z, bpm, active, dist_grid, near_grid, plus flux arrays.
    """
    fl_low, e_low = band_flux(x_float, 'low')
    fl_mid, e_mid = band_flux(x_float, 'mid')
    fl_high, e_high = band_flux(x_float, 'high')
    s = fl_low + fl_mid + fl_high
    T = len(s)
    period = np.zeros(T)
    z_arr = np.zeros(T)
    phase_abs = np.zeros(T)
    for t0 in range(step, T, step):
        a0 = max(0, t0 - win)
        e = s[a0:t0].astype(np.float64)
        if len(e) < 40:
            continue
        mu = float(e.mean())
        sd = float(e.std()) + 1e-9
        eo = e - mu
        den = float((eo * eo).sum()) + 1e-9
        wlen = len(e)
        rs = np.array([float((eo[:-l] * eo[l:]).sum()) / den for l in range(lo, min(hi, wlen - 2) + 1)])
        mx = float(rs.max())
        cands = set()
        if mx > 0.03:
            for i in range(1, len(rs) - 1):
                if rs[i] >= rs[i - 1] and rs[i] >= rs[i + 1] and rs[i] >= 0.4 * mx and rs[i] > 0.05:
                    L = float(lo + i)
                    cands.update([L, L / 2.0, L / 3.0])
            top = float(lo + int(np.argmax(rs)))
            cands.update([top, top / 2.0, top / 3.0])
        cands = [c for c in cands if lo - 0.5 <= c <= hi + 0.5]
        if not cands:
            continue
        best = (-1.0, 0.0, 0.0)
        for L in cands:
            for P in np.arange(max(lo, L - 0.75), min(hi, L + 0.75, wlen / 2.0) + 1e-9, 0.25):
                k = np.arange(0, wlen - 1, P)
                if len(k) < 2:
                    continue
                phis = np.arange(0, P, 0.5)
                idx = np.clip(np.round(phis[:, None] + k[None, :]).astype(int), 0, wlen - 1)
                mg = e[idx].mean(axis=1)
                z = (mg - mu) * math.sqrt(len(k)) / sd
                j = int(np.argmax(z))
                if z[j] > best[0]:
                    best = (float(z[j]), float(P), float(phis[j]))
        z, P, ph = best
        a = a0
        period[t0:t0 + step] = P
        z_arr[t0:t0 + step] = z
        phase_abs[t0:t0 + step] = (a + ph) % P if P > 0 else 0.0
    active = z_arr >= z_thr
    bpm = np.where(period > 0, 6000.0 / np.maximum(period, 1e-6), 0.0)
    # snare ratio: log10(energy 3000-4800 Hz / energy 1000-2500 Hz) per frame
    snare_ratio = spectral_band_ratio(x_float, 3000.0, 4800.0, 1000.0, 2500.0)
    # distance to nearest 8th-note grid point (P/2)
    dist = np.full(T, 999.0)
    have = period > 0
    idxs = np.flatnonzero(have)
    step8 = period[idxs] / 2.0
    k = np.round((idxs - phase_abs[idxs]) / np.maximum(step8, 1e-9))
    dist[idxs] = np.abs(idxs - (phase_abs[idxs] + k * step8))
    near_grid = dist <= tol_frames
    return {'period': period, 'phase_abs': phase_abs, 'z': z_arr, 'bpm': bpm,
            'active': active, 'dist_grid': dist, 'near_grid': near_grid,
            'fl_low': fl_low, 'fl_mid': fl_mid, 'fl_high': fl_high,
            'e_low': e_low, 'e_mid': e_mid, 'e_high': e_high,
            'snare_ratio': snare_ratio}


def spectral_band_ratio(x_float, hi_lo, hi_hi, lo_lo, lo_hi):
    """Per 10 ms frame: log10(sum power hi band / sum power lo band)."""
    x = np.asarray(x_float, dtype=np.float64)
    F = max(0, (len(x) - NFFT_FRAME) // HOP + 1)
    if F == 0:
        return np.zeros(0)
    idx = np.arange(F)[:, None] * HOP + np.arange(NFFT_FRAME)[None, :]
    P = np.abs(np.fft.rfft(x[idx] * HANN[None, :], axis=1)) ** 2
    mh = (FREQ >= hi_lo) & (FREQ <= hi_hi)
    ml = (FREQ >= lo_lo) & (FREQ <= lo_hi)
    return np.log10((P[:, mh].sum(axis=1) + 1e-9) / (P[:, ml].sum(axis=1) + 1e-9))


# backwards-compatible alias (earlier probe name)
drum_fingerprint = beat_fingerprint


def fit_grid(fp, t_start, t_end):
    """Consolidate the rolling fingerprint over [t_start, t_end) into one grid.
    Returns {period_frames, phase_abs, bpm, z_median, active_frac} or None."""
    a = max(0, int(t_start * 100))
    b = min(len(fp['period']), int(t_end * 100))
    per = fp['period'][a:b]
    zz = fp['z'][a:b]
    m = (per > 0) & (zz > 0)
    if m.sum() == 0:
        return None
    P = float(np.median(per[m]))
    # circular mean of phase_abs * 2pi/P
    ang = 2 * math.pi * fp['phase_abs'][a:b][m] / P
    c = float(np.mean(np.cos(ang)))
    s_ = float(np.mean(np.sin(ang)))
    ph = (math.atan2(s_, c) / (2 * math.pi) * P) % P
    return {'period_frames': P, 'phase_abs': ph, 'bpm': 6000.0 / P,
            'z_median': float(np.median(zz[m])), 'active_frac': float(np.mean(fp['active'][a:b]))}


def detect_drum_hits(fp, grid, t_start, t_end, low_thr=1.0, mid_thr=1.0, high_thr=1.0,
                     snare_ratio_thr=-0.8, frame_center_s=0.016):
    """Detect kick/snare/hi-hat hits on the 8th-note grid of `grid` (from fit_grid).

    For each 8th slot in [t_start, t_end): max band flux in [slot-1, slot+2) frames.
      kick  : low-band flux  >= low_thr
      hi-hat: high-band flux >= high_thr
      snare : on a beat slot, mid-band flux >= mid_thr AND beat parity == the
              backbeat parity (learned per section: the beat parity with the larger
              median mid-band flux) AND spectral ratio 3.0-4.8 kHz / 1.0-2.5 kHz
              >= snare_ratio_thr (snare noise is broadband; vocal consonants are not).
    Slot times are compensated for STFT framing (flux frame f is centred at
    f*10 ms + 16 ms; the energy jump peaks when the window centre meets the onset).
    Returns list of {time_s, instr, flux}.
    """
    P = grid['period_frames']
    ph = grid['phase_abs']
    half = P / 2.0
    n = len(fp['fl_low'])
    # backbeat parity (learned from beat-slot mid-band flux in [t_start, t_end))
    kb0 = int(math.floor((t_start * 100 - ph) / P))
    kb1 = int(math.ceil((t_end * 100 - ph) / P))
    par = {0: [], 1: []}
    for kb in range(kb0, kb1 + 1):
        fi = int(round(ph + kb * P))
        if 0 <= fi < n - 3:
            par[kb % 2].append(float(fp['fl_mid'][max(0, fi - 1):fi + 3].max()))
    snare_par = 0 if (np.median(par[0]) if par[0] else 0.0) >= (np.median(par[1]) if par[1] else 0.0) else 1
    hits = []
    k0 = int(math.floor((t_start * 100 - ph) / half)) - 1
    k1 = int(math.ceil((t_end * 100 - ph) / half)) + 1
    ratio = fp.get('snare_ratio')
    for k in range(k0, k1 + 1):
        f = ph + k * half
        t = f / 100.0 + frame_center_s
        if t < t_start - 0.015 or t >= t_end - 0.015:
            continue
        fi = int(round(f))
        a, b = max(0, fi - 1), min(n, fi + 3)
        if b <= a:
            continue
        lo = float(fp['fl_low'][a:b].max())
        mi = float(fp['fl_mid'][a:b].max())
        hi = float(fp['fl_high'][a:b].max())
        if lo >= low_thr:
            hits.append({'time_s': round(t, 3), 'instr': 0, 'flux': round(lo, 2)})
        if mi >= mid_thr and k % 2 == 0:
            kb = k // 2
            ok_par = (kb % 2 == snare_par)
            if ok_par:
                if ratio is not None:
                    ok_par = float(ratio[max(0, fi - 2):fi + 3].max()) >= snare_ratio_thr
            if ok_par:
                hits.append({'time_s': round(t, 3), 'instr': 1, 'flux': round(mi, 2)})
        if hi >= high_thr:
            hits.append({'time_s': round(t, 3), 'instr': 2, 'flux': round(hi, 2)})
    return hits


# ---------------------------------------------------------------------------
# chroma / chord & bass helpers
# ---------------------------------------------------------------------------
_HANN4 = np.array([.5 - .5 * math.cos(2 * math.pi * i / 4095.0) for i in range(4096)], dtype=np.float64)


def chroma_of_span(x_float, t0, t1, f_lo=80.0, f_hi=320.0, win=4096, hop=1024, nfft=8192):
    """12-bin chroma of [t0, t1): 4096-sample Hann windows (256 ms, 3.9 Hz bins
    after 8192-pad), median over frames.  Default band 80-320 Hz covers chord
    fundamentals (87-196 Hz) + bass harmonics while excluding vocal fundamentals."""
    a = int(t0 * SR)
    b = min(len(x_float), int(t1 * SR))
    seg = np.asarray(x_float[a:b], dtype=np.float64)
    if len(seg) < win:
        seg = np.concatenate([seg, np.zeros(win - len(seg))])
    F = (len(seg) - win) // hop + 1
    idx = np.arange(F)[:, None] * hop + np.arange(win)[None, :]
    P = np.abs(np.fft.rfft(seg[idx] * _HANN4[None, :], n=nfft, axis=1)) ** 2
    fq = np.arange(nfft // 2 + 1) * SR / float(nfft)
    m = (fq >= f_lo) & (fq <= f_hi)
    f = fq[m]
    P = P[:, m]
    mb = 69.0 + 12.0 * np.log2(f / 440.0)
    pf = np.mod(mb, 12.0)
    pc = np.mod(np.round(mb).astype(int), 12)
    near = np.minimum(np.abs(pf - np.round(pf)), 1.0 - np.abs(pf - np.round(pf))) < 0.4
    chmat = np.stack([P[:, (pc == k) & near].sum(axis=1) for k in range(12)], axis=1)
    ch = np.median(chmat, axis=0)
    s = ch.sum()
    return ch / s if s > 0 else ch


TRIADS = {}
for root in range(12):
    TRIADS[(root, 0)] = frozenset([root, (root + 4) % 12, (root + 7) % 12])   # major
    TRIADS[(root, 1)] = frozenset([root, (root + 3) % 12, (root + 7) % 12])   # minor


def match_chord(chroma):
    """Template match 24 major/minor triads -> (root_pc, quality, score)."""
    best = (0, 0, -1.0)
    ch = np.asarray(chroma, dtype=np.float64)
    for (root, q), tones in TRIADS.items():
        t = np.zeros(12)
        for k in tones:
            t[k] = 1.0
        t /= np.linalg.norm(t)
        cn = ch / (np.linalg.norm(ch) + 1e-12)
        s = float(np.dot(cn, t))
        # in-triad energy ratio tie-breaker
        ratio = float(sum(ch[k] for k in tones))
        sc = s + 0.25 * ratio
        if sc > best[2]:
            best = (root, q, sc)
    return best


def bass_f0_of_span(x_float, t0, t1, f_lo=35.0, f_hi=120.0, r0_min=0.45):
    """Low-register F0 (Hz) of [t0, t1) via 1024-sample autocorrelation."""
    import song_lib as S
    a = int(t0 * SR)
    b = min(len(x_float), int(t1 * SR))
    seg = np.asarray(x_float[a:b], dtype=np.float64)
    if len(seg) < 2048:
        return None, 0
    tr = S.f0_track(seg, hop=160, win=1024, f_lo=f_lo, f_hi=f_hi)
    f, n = S.f0_median_span(tr, 0.0, len(seg) / SR + 1e-3, r0_min=r0_min)
    return f, n


def lowpass_fft(x_float, cutoff=120.0):
    X = np.fft.rfft(np.asarray(x_float, dtype=np.float64))
    f = np.fft.rfftfreq(len(x_float), 1.0 / SR)
    X[f > cutoff] = 0.0
    return np.fft.irfft(X, n=len(x_float))
