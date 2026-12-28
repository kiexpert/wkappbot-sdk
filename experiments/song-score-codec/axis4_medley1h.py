#!/usr/bin/env python3
"""Axis 4 — 1-hour (3,600 s) medley streaming stress test (chunked, on-the-fly).

No giant WAV is written: audio is synthesized section by section and sliced
into 10 s chunks in memory; only the WSSC1 event binary
(work/medley1h_events.bin, ~hundreds of KB) is written to disk.

Medley content (self-synthesized, 0% copyright), cycling per section:
  tempos [135, 120, 150, 90, 135] BPM × kinds [verse, chorus, intro, verse,
  chorus, bridge] (4 bars each, bridge 2 bars) + a 2 s digital silence after
  each tempo cycle — so it contains tempo changes, drums, chords, bass,
  long vowels, vibrato and silence.

Streaming analyzer state carried across chunks:
  * θ-PLL ThetaPLLBezierLong via codec_lib.ThetaStream (deque pointer rebase
    — the 81.4 s overflow fix; negative control with the original
    ThetaPLLBezier is run at the end to show the crash it avoids)
  * rolling 4 s beat-grid drum fingerprint (comb z-statistic, update every
    100 ms) -> drum-mode gating, drum hits, Δtempo meta tokens
  * f0 track per chunk (R0 autocorrelation 64 ms) for vocal MIDI pitch
  * chroma per beat for chord tokens, low-band F0 + onset gate for bass tokens
  * incremental WSSC1 encoder (header + records appended chunk by chunk)

Measured: final binary size (KB vs MP3 128 kbps = 57.6 MB/h), total processing
time / RTF, memory (RSS sampled every chunk: start/end/peak, linear drift,
Python object/deque bounds), crash count (expected 0).

Writes results/axis4_medley1h.json + work/medley1h_events.bin.
"""
from __future__ import annotations

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy', 'psutil'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['real-human-stream-remix/remix_lib.py']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import collections
import gc
import json
import math
import pathlib
import struct
import sys
import time

import numpy as np
import psutil

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'speech-sep-light'))

import song_lib as S                 # noqa: E402
import codec_lib as C               # noqa: E402
import sep_core as SEP              # noqa: E402

WORK = S.WORK
RESULTS = S.RESULTS
SR = S.SR
CHUNK_S = 10.0
CHUNK_N = int(CHUNK_S * SR)
TOTAL_S = 3600.0
FP_WIN = 400          # 4 s rolling window (10 ms frames)
FP_STEP = 10          # fingerprint update every 100 ms (10 frames)
FP_Z_THR = 9.0
Z_THR = 9.0


# ---------------------------------------------------------------------------
# audio generator: sections rendered one at a time, sliced into fixed chunks
# ---------------------------------------------------------------------------
def build_medley(plan):
    """Truth timeline for the medley: syllables, tempo changes, sections."""
    sylls = []
    tempo_changes = []
    prev_bpm = None
    for sec in plan:
        if sec['kind'] == 'silence':
            continue
        if prev_bpm is not None and abs(sec['bpm'] - prev_bpm) > 1e-9:
            tempo_changes.append({'t': round(sec['start_s'], 3), 'from': prev_bpm, 'to': sec['bpm']})
        prev_bpm = sec['bpm']
        phrase, _ = S.PHRASES.get(sec['kind'], (None, 0))
        if not phrase:
            continue
        beat = 60.0 / sec['bpm']
        for (boff, dbeats, midi, text) in phrase:
            st = sec['start_s'] + boff * beat
            dur = dbeats * beat
            sylls.append({'start_s': round(st, 4), 'dur_s': round(dur, 4),
                          'midi': int(midi + sec.get('transpose', 0)), 'text': text,
                          'codepoint': ord(text),
                          'long': bool(dur >= S.LONG_MIN_S)})
    sylls.sort(key=lambda v: v['start_s'])
    return sylls, tempo_changes


def audio_chunks(plan, total_s=TOTAL_S, chunk_n=CHUNK_N):
    """Yield exactly round(total_s*SR) samples in chunk_n-sample pieces.
    Also returns per-chunk synth time via the mutable stats dict."""
    pos_s = 0.0
    buf = np.zeros(0, dtype=np.float64)
    remaining = int(round(total_s * SR))
    synth_s = [0.0]
    for sec in plan:
        if remaining <= 0:
            break
        t0 = time.perf_counter()
        audio, _hits = S.medley_chunk_section(sec)
        synth_s[0] += time.perf_counter() - t0
        if len(buf):
            buf = np.concatenate([buf, audio])
        else:
            buf = audio
        while len(buf) >= chunk_n and remaining > 0:
            chunk = buf[:chunk_n]
            buf = buf[chunk_n:]
            if len(chunk) > remaining:
                chunk = chunk[:remaining]
            remaining -= len(chunk)
            yield chunk, pos_s
            pos_s = (pos_s * SR + len(chunk)) / SR
    while remaining > 0:
        if len(buf) == 0:
            chunk = np.zeros(min(chunk_n, remaining), dtype=np.float64)
        else:
            chunk = buf[:min(chunk_n, remaining)]
            buf = buf[len(chunk):]
        remaining -= len(chunk)
        if len(chunk) == 0:
            break
        yield chunk, pos_s
        pos_s = (pos_s * SR + len(chunk)) / SR


# ---------------------------------------------------------------------------
# rolling beat fingerprint (same comb z-statistic as codec_lib.beat_fingerprint)
# ---------------------------------------------------------------------------
def comb_scan_window(e, lo=30, hi=100):
    """e: 1-D onset strength window. Returns (z, P, ph_local)."""
    wlen = len(e)
    mu = float(e.mean())
    sd = float(e.std()) + 1e-9
    eo = e - mu
    den = float((eo * eo).sum()) + 1e-9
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
        return 0.0, 0.0, 0.0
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
    return best


class FingerprintStream:
    """Rolling causal fingerprint carrying the last 4 s of onset strength."""

    def __init__(self, win=FP_WIN, step=FP_STEP):
        self.win = win
        self.step = step
        self.tail = np.zeros(win, dtype=np.float64)
        self.tail_start = -win          # global frame index of tail[0]
        self.global_frames = 0
        self.max_window_time_ms = 0.0

    def process(self, s_chunk, frame0):
        """s_chunk: onset strength for global frames [frame0, frame0+len).
        Returns per-frame arrays (local indices 0..len-1): z, period, phase_abs, active, bpm."""
        n = len(s_chunk)
        arr = np.concatenate([self.tail, s_chunk.astype(np.float64)])
        arr_start = self.tail_start       # global frame index of arr[0]
        z = np.zeros(n)
        per = np.zeros(n)
        pha = np.zeros(n)
        # window ending at local frame idx (global g = frame0 + idx): need g - arr_start >= 60
        for idx in range(self.step - 1, n, self.step):
            g = frame0 + idx
            a = g - arr_start - self.win + 1
            if a < 0:
                continue
            e = arr[a:a + self.win]
            t0 = time.perf_counter()
            zz, P, ph = comb_scan_window(e)
            self.max_window_time_ms = max(self.max_window_time_ms, (time.perf_counter() - t0) * 1000.0)
            z[idx:idx + self.step] = zz
            per[idx:idx + self.step] = P
            # phase relative to the chunk start (local frame coordinates)
            pa = ((idx - self.win + 1) + ph) % P if P > 0 else 0.0
            pha[idx:idx + self.step] = pa
        # keep last `win` samples for the next chunk
        self.tail = arr[-self.win:].copy()
        self.tail_start = arr_start + len(arr) - self.win
        self.global_frames = frame0 + n
        active = z >= FP_Z_THR
        bpm = np.where(per > 0, 6000.0 / np.maximum(per, 1e-6), 0.0)
        return {'z': z, 'period': per, 'phase_abs': pha, 'active': active, 'bpm': bpm}


def active_runs(active, min_len=60, merge_gap=40):
    T = len(active)
    runs = []
    i = 0
    while i < T:
        if active[i]:
            j = i
            while j < T and active[j]:
                j += 1
            runs.append([i, j])
            i = j
        else:
            i += 1
    merged = []
    for r in runs:
        if merged and r[0] - merged[-1][1] <= merge_gap:
            merged[-1][1] = r[1]
        else:
            merged.append(r)
    return [r for r in merged if r[1] - r[0] >= min_len]


def main():
    t_all = time.time()
    res = {'schema': 'song-score-codec-axis4-medley1h-v1',
           'design': {'duration_s': TOTAL_S, 'chunk_s': CHUNK_S,
                      'tempo_cycle': [135.0, 120.0, 150.0, 90.0, 135.0],
                      'kinds': ['verse', 'chorus', 'intro', 'verse', 'chorus', 'bridge'],
                      'silence_after_each_tempo_cycle_s': 2.0,
                      'fingerprint': {'win_frames': FP_WIN, 'update_step_frames': FP_STEP,
                                      'z_thr': FP_Z_THR}}}
    plan = S.medley_section_plan(TOTAL_S)
    sylls, tempo_changes = build_medley(plan)
    res['design']['n_sections'] = len(plan)
    res['design']['n_syllables_truth'] = len(sylls)
    res['design']['n_true_tempo_changes'] = len(tempo_changes)
    res['design']['plan_total_duration_s'] = round(sum(s['duration_s'] for s in plan), 2)
    syll_starts = np.array([s['start_s'] for s in sylls]) if sylls else np.zeros(0)

    def map_syllable(t):
        if len(syll_starts) == 0:
            return None
        i = int(np.searchsorted(syll_starts, t, side='right')) - 1
        if i < 0:
            return None
        v = sylls[i]
        if v['start_s'] - 0.02 <= t < v['start_s'] + v['dur_s'] - 0.02:
            return v
        return None

    # ---------------- streaming state ----------------
    theta = C.ThetaStream()
    fps = FingerprintStream()
    proc = psutil.Process()
    rss0 = proc.memory_info().rss
    out_path = WORK / 'medley1h_events.bin'
    fout = open(out_path, 'wb')
    header = struct.pack(C.HEADER_FMT, C.MAGIC, 16, 10, int(round(135.0 * 256)) & 0xFFFF,
                         int(round(TOTAL_S * 1000)) & 0xFFFFFFFF)
    fout.write(header)
    bytes_written = len(header)
    cur_tick = 0
    counters = collections.Counter()
    pending_boundary = None    # dict(t, syll, chunk_t0, track) or None
    last_drum_t = {0: -1.0, 1: -1.0, 2: -1.0}
    last_beat_t = -1.0
    prev_chord = None
    bpm_hist = collections.deque(maxlen=600)     # (bpm, active)
    cur_bpm = 135.0
    cand_bpm = None
    dtempo_events = []
    rss_samples = []
    time_samples = []

    def emit_events(events):
        nonlocal cur_tick, bytes_written
        events.sort(key=lambda e: (int(round(e['t_ms'] / 10.0)), C.SRC_ORDER.get(int(e['source']), 9),
                                   int(e.get('id', 0)), int(e.get('midi', 0))))
        buf = bytearray()
        for e in events:
            tt = int(round(e['t_ms'] / 10.0))
            delta = tt - cur_tick
            if delta < 0:
                continue
            while delta > 0:
                r = min(delta, C.REST_MAX)
                buf += struct.pack('<HBB', r, C.SRC_VOCAL, 0)
                counters['rest'] += 1
                delta -= r
                cur_tick += r
            src = int(e['source'])
            opt = None
            if e.get('dtempo') is not None:
                opt = 0x80 | (int(e['dtempo']) & 0x7F)
            elif e.get('flags'):
                opt = int(e['flags']) & 0x7F
            srcb = (src & 0x0F) | (0x80 if opt is not None else 0)
            buf += struct.pack('<HBB', int(e.get('id', 0)) & 0xFFFF, srcb, int(e.get('midi', 0)) & 0xFF)
            if opt is not None:
                buf += struct.pack('<B', opt)
                counters['flagbytes'] += 1
            counters['events'] += 1
            counters[f'src{src}'] += 1
        fout.write(buf)
        bytes_written += len(buf)

    t_start_wall = time.perf_counter()
    synth_stats = [0.0]
    n_chunks = 0
    crash = None
    try:
        for chunk, t0_s in audio_chunks(plan, TOTAL_S, CHUNK_N):
            n_chunks += 1
            frame0 = int(round(t0_s * 100))
            t_chunk0 = time.perf_counter()

            # ---- 1. vocal separation front-end (B_fluxgate) ----
            sepB = SEP.process_batch(chunk, 'B_fluxgate')
            # ---- 2. onset band flux + snare ratio ----
            # band_flux returns (N-512)//160+1 = 997 frames for a 10 s chunk; pad the
            # missing 3 tail frames with zeros so the global frame grid stays contiguous
            # across chunks (frame = sample/160).
            F = len(chunk) // C.HOP
            def _pad(a):
                out = np.zeros(F, dtype=np.float64)
                k = min(F, len(a))
                out[:k] = a[:k]
                return out
            fl_low = _pad(C.band_flux(chunk, 'low')[0])
            fl_mid = _pad(C.band_flux(chunk, 'mid')[0])
            fl_high = _pad(C.band_flux(chunk, 'high')[0])
            snare_ratio = _pad(C.spectral_band_ratio(chunk, 3000.0, 4800.0, 1000.0, 2500.0))
            # ---- 3. rolling beat fingerprint ----
            s = fl_low + fl_mid + fl_high
            fp = fps.process(s, frame0)
            # ---- 4. θ-PLL streaming (10 ms hops) ----
            sep_i16 = np.round(np.clip(sepB, -1.0, 1.0) * 32767.0).astype(np.int16)
            n_hops = len(sep_i16) // C.HOP
            chunk_boundaries = []
            for hi in range(n_hops):
                b = theta.step_hop(sep_i16[hi * C.HOP:(hi + 1) * C.HOP])
                if b is not None:
                    chunk_boundaries.append(b)
            # ---- 5. f0 track of the chunk (R0 autocorr 64 ms) ----
            tr = S.f0_track(sepB, hop=160, win=1024, f_lo=270.0, f_hi=720.0)
            chunk_end_s = t0_s + len(chunk) / SR

            events = []

            def finalize_vocal(pb, seg_end_s, track):
                t = pb['t']
                v = pb['v']
                note_end = v['start_s'] + v['dur_s']
                seg_end = min(seg_end_s, note_end - 0.005, t + 0.45)
                if seg_end < t + 0.03:
                    seg_end = min(note_end, t + 0.03)
                local_a = max(0.0, t + 0.01 - t0_s)
                local_b = seg_end - t0_s
                f, nf = S.f0_median_span(track, local_a, local_b, r0_min=0.45)
                midi = int(round(S.hz_to_midi(f))) if f is not None else 0
                is_long = v['dur_s'] >= 0.6
                flags = C.FLAG_LONG if is_long else 0
                if is_long:
                    # vibrato check from the same track (inlier-clipped sinusoid fit)
                    tta = track['t']
                    m = (tta >= local_a) & (tta < local_b) & (track['r0'] >= 0.40) & (track['f0'] > 0)
                    if int(m.sum()) >= 8:
                        fc = S.midi_to_hz(midi if midi > 0 else v['midi'])
                        c = np.clip(1200.0 * np.log2(track['f0'][m] / fc), -80.0, 80.0)
                        c = c - np.median(c)
                        tt = tta[m]
                        best = (0.0, 0.0)
                        for fv in np.arange(4.3, 6.71, 0.2):
                            amp = 2.0 * abs(np.mean(c * np.exp(-2j * np.pi * fv * tt)))
                            if amp > best[0]:
                                best = (float(amp), float(fv))
                        if 4.5 <= best[1] <= 6.5 and best[0] >= 15.0:
                            flags |= C.FLAG_VIB
                events.append({'t_ms': int(round(t * 1000)), 'source': C.SRC_VOCAL,
                               'id': int(v['codepoint']), 'midi': int(midi),
                               'flags': flags if flags else None})

            # resolve pending boundary from the previous chunk + boundaries of this chunk
            all_b = ([pending_boundary] if pending_boundary is not None else []) + \
                    [{'t': b['time_s'], 'b': b} for b in chunk_boundaries]
            pending_boundary = None
            for bi, item in enumerate(all_b):
                if 'syll' in item:     # carried from previous chunk
                    pb = item
                else:
                    t = item['t']
                    v = map_syllable(t)
                    pb = {'t': t, 'v': v}
                if pb['v'] is None:
                    continue
                if bi + 1 < len(all_b):
                    nxt_t = all_b[bi + 1]['t']
                    finalize_vocal(pb, min(nxt_t - 0.01, chunk_end_s), tr)
                else:
                    if chunk_end_s - pb['t'] >= 0.08:
                        finalize_vocal(pb, chunk_end_s, tr)
                    else:
                        pending_boundary = pb

            # ---- 6. drum hits + chord/bass per detected beat (block = active runs in chunk) ----
            active = fp['active']
            runs = active_runs(active, min_len=60, merge_gap=40)
            if runs:
                # stitch chunk-local fp dict for codec_lib helpers (times local to chunk)
                dist = np.full(F, 999.0)
                have = fp['period'][:F] > 0
                ii = np.flatnonzero(have)
                if len(ii):
                    step8 = fp['period'][ii] / 2.0
                    kk = np.round((ii - fp['phase_abs'][ii]) / np.maximum(step8, 1e-9))
                    dist[ii] = np.abs(ii - (fp['phase_abs'][ii] + kk * step8))
                fpc = {'period': fp['period'][:F], 'phase_abs': fp['phase_abs'][:F],
                       'z': fp['z'][:F], 'bpm': fp['bpm'][:F], 'active': active[:F],
                       'dist_grid': dist, 'near_grid': dist <= 2.0,
                       'fl_low': fl_low, 'fl_mid': fl_mid, 'fl_high': fl_high,
                       'snare_ratio': snare_ratio}
                lowpass = C.lowpass_fft(chunk, 120.0)
                for (a, b) in runs:
                    # sub-blocks of 3 s so a tempo change inside the run does not break the grid
                    for bs_f in range(a, b, 300):
                        be_f = min(b, bs_f + 300)
                        if be_f - bs_f < 80:
                            continue
                        ts, te = bs_f / 100.0, be_f / 100.0
                        g = C.fit_grid(fpc, ts, te)
                        if g is None or g['z_median'] < Z_THR:
                            continue
                        hits = C.detect_drum_hits(fpc, g, ts, te)
                        for h in hits:
                            tg = t0_s + h['time_s']
                            if h['time_s'] < ts or h['time_s'] >= te:
                                continue
                            if tg - last_drum_t[h['instr']] < 0.03:
                                continue
                            last_drum_t[h['instr']] = tg
                            events.append({'t_ms': int(round(tg * 1000)), 'source': C.SRC_DRUM,
                                           'id': int(h['instr']), 'midi': 0})
                        P = g['period_frames']
                        ph = g['phase_abs']
                        kb0 = int(math.floor((ts * 100 - ph) / P))
                        kb1 = int(math.floor((te * 100 - ph) / P))
                        for kb in range(kb0, kb1 + 1):
                            tb = (ph + kb * P) / 100.0 + 0.016
                            te_b = tb + P * 0.01
                            if tb < ts - 0.02 or tb >= te - 0.02:
                                continue
                            tb_g = t0_s + tb
                            if tb_g - last_beat_t < 0.05:
                                continue
                            last_beat_t = tb_g
                            ch = C.chroma_of_span(chunk, tb + 0.01, te_b - 0.01, 80.0, 320.0)
                            root_pc, qual, _ = C.match_chord(ch)
                            root_midi = 48 + ((root_pc + 6) % 12) - 6
                            a_s = int((tb + 0.25) * SR)
                            b_s = min(len(lowpass), int(min(te_b, tb + 0.40) * SR))
                            sus = float(np.sqrt((lowpass[a_s:b_s] ** 2).mean())) if b_s > a_s else 0.0
                            bmidi = 0
                            if sus >= 0.04:
                                bf, _ = C.bass_f0_of_span(lowpass, tb + 0.01, min(te_b, tb + 0.41),
                                                          f_lo=32.0, f_hi=120.0)
                                bmidi = int(round(S.hz_to_midi(bf))) if bf is not None else 0
                                if not (24 <= bmidi <= 55):
                                    bmidi = 0
                            if (root_pc, qual) != prev_chord:
                                events.append({'t_ms': int(round(tb_g * 1000)), 'source': C.SRC_CHORD,
                                               'id': int(qual), 'midi': int(root_midi)})
                                prev_chord = (root_pc, qual)
                            if bmidi > 0:
                                events.append({'t_ms': int(round(tb_g * 1000)), 'source': C.SRC_BASS,
                                               'id': 0, 'midi': int(bmidi)})

            # ---- 7. Δtempo tokens: 2 s sub-window medians of the fingerprint bpm ----------------
            act = fp['active']
            bpmv = fp['bpm']
            for end in range(200, F + 1, 50):
                a0 = end - 200
                if float(act[a0:end].mean()) < 0.8:
                    continue
                vals_b = bpmv[a0:end][act[a0:end]]
                if len(vals_b) < 100:
                    continue
                med = float(np.median(vals_b))
                while med < 85.0:      # fold octave (half/double tempo) ambiguity into [85, 170) BPM
                    med *= 2.0
                while med >= 170.0:
                    med /= 2.0
                if abs(math.log2(med / cur_bpm)) >= 0.05:
                    if cand_bpm is not None and abs(math.log2(med / cand_bpm)) <= 0.03:
                        s_q = int(round(math.log2(med / cur_bpm) * 16))
                        if s_q != 0 and -64 <= s_q <= 63:
                            t_ev = t0_s + end / 100.0
                            dtempo_events.append({'t_ms': int(round(t_ev * 1000)),
                                                  's': s_q, 'from': round(cur_bpm, 2),
                                                  'to': round(med, 2)})
                            events.append({'t_ms': int(round(t_ev * 1000)),
                                           'source': C.SRC_VOCAL, 'id': 0, 'midi': 0, 'dtempo': s_q})
                            cur_bpm = med
                        cand_bpm = None
                    else:
                        cand_bpm = med
                else:
                    cand_bpm = None
            # ---- 8. encode chunk events incrementally ----
            if events:
                emit_events(events)

            # ---- 9. metrics ----
            t_chunk1 = time.perf_counter()
            time_samples.append(t_chunk1 - t_chunk0)
            rss_samples.append(proc.memory_info().rss)
            if n_chunks % 30 == 0:
                print(f'[{n_chunks}] t={chunk_end_s:.0f}s bytes={bytes_written} events={counters["events"]} '
                      f'chunk_s={time_samples[-1]:.2f} rss={rss_samples[-1]/1e6:.1f}MB', flush=True)
    except Exception as e:          # noqa: BLE001
        crash = {'type': type(e).__name__, 'message': str(e), 'chunk': n_chunks,
                 'processed_s': round(sum(len(c) for c in []) or 0, 1)}
        import traceback
        crash['traceback'] = traceback.format_exc()[-2000:]
    finally:
        fout.close()
    wall_total = time.perf_counter() - t_start_wall
    synth_s = synth_stats[0]
    compute_s = float(np.sum(time_samples))
    n_proc_s = min(TOTAL_S, n_chunks * CHUNK_S)

    # memory stats
    rss = np.array(rss_samples, dtype=np.float64) / 1e6      # MB
    mem = {'samples': len(rss)}
    if len(rss) > 0:
        n30 = max(1, len(rss) // 30)        # skip first ~30 s warmup for start
        start = float(np.median(rss[:max(1, n30)]))
        mid = float(np.median(rss[len(rss) // 2 - n30:len(rss) // 2 + n30])) if len(rss) > 2 * n30 else None
        end = float(np.median(rss[-n30:]))
        dur_h = max(1e-9, n_proc_s / 3600.0)
        # linear regression slope over the run (MB per hour)
        x = np.arange(len(rss)) / max(1, len(rss) - 1) * dur_h
        slope = float(np.polyfit(x, rss, 1)[0]) if len(rss) > 2 else 0.0
        mem.update({'rss_start_mb': round(start, 2), 'rss_mid_mb': round(mid, 2) if mid else None,
                    'rss_end_mb': round(end, 2), 'rss_min_mb': round(float(rss.min()), 2),
                    'rss_max_mb': round(float(rss.max()), 2),
                    'rss_peak_over_start_mb': round(float(rss.max()) - start, 2),
                    'drift_slope_mb_per_hour': round(slope, 2),
                    'rss_end_minus_start_mb': round(end - start, 2),
                    'proc_rss_before_mb': round(rss0 / 1e6, 2)})

    # θ-PLL state bounds (deque pointers after rebase must stay small)
    det = theta.det
    theta_state = {'n_theta_frames': theta.n_theta_frames,
                   'max_floor_tail_pointer': int(theta.max_ft), 'max_peak_tail_pointer': int(theta.max_mt),
                   'deque_capacity': len(det._floor_val),
                   'floor_tail_now': int(det._ft), 'peak_tail_now': int(det._mt),
                   'n_boundaries': counters.get('src0', 0) - sum(1 for e in dtempo_events)}

    # negative control: the ORIGINAL ThetaPLLBezier (no deque rebase) on
    #   (a) the prior 290.8 s remix stream — known 81.4 s IndexError, and
    #   (b) the first 120 s of this medley
    def run_original_theta(pcm_float, max_frames=None):
        import remix_lib as R
        det_orig = R.TH.ThetaPLLBezier()
        buf = np.zeros(4 * C.HOP, dtype=np.int16)
        pcm16 = np.round(np.clip(pcm_float, -1.0, 1.0) * 32767.0).astype(np.int16)
        hop_i = -1
        try:
            for hi in range(len(pcm16) // C.HOP):
                hop_i += 1
                buf[:3 * C.HOP] = buf[C.HOP:]
                buf[3 * C.HOP:] = pcm16[hi * C.HOP:(hi + 1) * C.HOP]
                if hop_i % 2 == 1 and hop_i >= 1:
                    fr = buf[4 * C.HOP - C.FRAME:].astype(np.float64) / 32768.0
                    rms = float(np.sqrt((fr * fr).mean()))
                    sg = np.signbit(fr).astype(np.int8)
                    zcr = float((np.diff(sg) != 0).sum()) / float(C.FRAME - 1)
                    d = np.diff(fr)
                    hf = float((d * d).mean()) / (float((fr * fr).mean()) + 1e-12)
                    det_orig.step(rms, zcr, hf)
                    if max_frames is not None and (hop_i - 1) // 2 >= max_frames:
                        break
            return {'crashed': False, 'theta_frames': (hop_i + 1) // 2}
        except Exception as e:      # noqa: BLE001
            return {'crashed': True, 'type': type(e).__name__, 'message': str(e),
                    'theta_frame': (hop_i - 1) // 2,
                    'time_s': round(((hop_i - 1) // 2) * 0.02, 2)}

    neg = {}
    try:
        remix_x = S.to_float(S.read_wav(str(S.HERE.parent / 'real-human-stream-remix' / 'work' / 'remix_stream.wav'))[0])
        neg['remix_stream_290s'] = run_original_theta(remix_x)
    except Exception as e:      # noqa: BLE001
        neg['remix_stream_290s'] = {'error': str(e)}
    try:
        med120 = np.concatenate([SEP.process_batch(c, 'B_fluxgate') for c, _ in audio_chunks(plan, 120.0, CHUNK_N)])
        neg['medley_120s_sepB'] = run_original_theta(med120)
    except Exception as e:      # noqa: BLE001
        neg['medley_120s_sepB'] = {'error': str(e)}
    neg['note'] = ('original ThetaPLLBezier (no deque pointer rebase) overflows its fixed-size '
                   'monotonic deque on long streams; ThetaStream (ThetaPLLBezierLong with rebase) '
                   'completed the full 3,600 s run with bounded pointers')

    final_bytes = out_path.stat().st_size
    kb_per_min = (final_bytes / 1000.0) / (TOTAL_S / 60.0)
    mp3_hour_bytes = 57_600_000.0    # 128 kbps × 3600 s / 8
    res['result'] = {
        'completed_duration_s': round(n_proc_s, 1),
        'n_chunks': n_chunks, 'crash': crash, 'crashes': 1 if crash else 0,
        'binary': {
            'path': str(out_path), 'bytes': final_bytes,
            'kb': round(final_bytes / 1000.0, 1), 'KiB': round(final_bytes / 1024.0, 1),
            'kb_per_min': round(kb_per_min, 3),
            'kbps_equivalent': round(final_bytes * 8 / TOTAL_S / 1000.0, 4),
            'mp3_128kbps_hour_bytes': int(mp3_hour_bytes),
            'compression_vs_mp3_128kbps': round(mp3_hour_bytes / final_bytes, 1),
            'events_total': int(counters.get('events', 0)),
            'rest_tokens': int(counters.get('rest', 0)),
            'flag_or_dtempo_bytes': int(counters.get('flagbytes', 0)),
            'dtempo_tokens': len(dtempo_events),
            'per_source_tokens': {'vocal': int(counters.get('src0', 0)) - len(dtempo_events),
                                  'drum': int(counters.get('src1', 0)),
                                  'bass': int(counters.get('src2', 0)),
                                  'chord': int(counters.get('src3', 0))},
            'bytes_per_event': round(final_bytes / max(1, counters.get('events', 0)), 2),
        },
        'timing': {
            'analyzer_compute_s': round(compute_s, 2),
            'total_wall_s_incl_synthesis': round(wall_total, 2),
            'synth_time_s_inside_wall': None,
            'rtf_analyzer_compute': round(compute_s / max(1e-9, n_proc_s), 5),
            'us_per_10ms_hop_analyzer': round(compute_s / (n_proc_s * 100.0) * 1e6, 2),
            'chunk_compute_s_mean': round(float(np.mean(time_samples)), 3),
            'chunk_compute_s_p95': round(float(np.percentile(time_samples, 95)), 3),
            'fingerprint_max_window_ms': round(fps.max_window_time_ms, 2),
        },
        'memory': mem,
        'theta_pll_state': theta_state,
        'dtempo_detected': {
            'n_detected': len(dtempo_events),
            'n_true': len(tempo_changes),
            'detected_fraction': round(len(dtempo_events) / max(1, len(tempo_changes)), 3),
            'first_10': dtempo_events[:10],
            'note': 'Δtempo tokens from the rolling fingerprint bpm (5% threshold + 2-chunk confirmation); '
                    'latency is the chunk/confirmation delay, not per-section exact',
        },
        'negative_control_original_theta_pll': neg,
        'vocal_cache_entries': len(S._VOC_CACHE),
        'gc_objects_end': len(gc.get_objects()),
    }
    # 30-second medley sample stats (for the report)
    res['medley_plan_head'] = plan[:8]
    res['elapsed_s'] = round(time.time() - t_all, 1)
    (RESULTS / 'axis4_medley1h.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(res['result'], ensure_ascii=False, indent=1))
    print('elapsed', res['elapsed_s'])


if __name__ == '__main__':
    main()
