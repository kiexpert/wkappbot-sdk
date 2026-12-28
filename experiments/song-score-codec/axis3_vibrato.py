#!/usr/bin/env python3
"""Axis 3 — θ-PLL and R0-autocorrelation pitch stability: normal syllable vs
long vowel (0.6-1.2 s) with 5-6 Hz ±40 cent vibrato.

Test items (all self-synthesized: eSpeak-NG WASM ko syllable -> rubberband pitch
shift + time stretch -> autotune flatten -> optional vibrato resample):
  8 syllables × 3 notes (A4 440 Hz, C5 523.25 Hz, E5 659.25 Hz) × 5 conditions:
    normal_0.25s      : normal short syllable (0.25 s, no vibrato)
    long_0.80_novib   : long vowel control (0.80 s, no vibrato)
    long_0.60_vib     : 0.60 s, vibrato 5.0/5.5/6.0 Hz (rotating), ±40 cent
    long_0.90_vib     : 0.90 s, ±40 cent
    long_1.20_vib     : 1.20 s, ±40 cent

Measured per item:
  * θ-PLL (ThetaPLLBezierLong on the item PCM): n_boundaries, ghost splits
    (= max(0, n_boundaries - 1), one syllable is expected), gate-on frames.
  * R0 autocorr pitch (64 ms Hann window / 10 ms hop, vocal range 270-720 Hz;
    32 ms window variant for comparison): per-frame cents error, MIDI (semitone)
    accuracy = fraction of body frames rounding to the true note, flicker rate,
    semitone switches per second, and (for vibrato items) recovered rate/depth.

Writes results/axis3_vibrato.json.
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

import json
import math
import pathlib
import sys
import time

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import song_lib as S                 # noqa: E402
import codec_lib as C               # noqa: E402

WORK = S.WORK
RESULTS = S.RESULTS

SYLS = ['아', '오', '어', '우', '이', '애', '에', '위']   # long-vowel battery (pure vowels)
NOTES = [69, 72, 76]          # A4, C5, E5
VIB_HZ = [5.0, 5.5, 6.0]
VIB_DEPTH = 40.0

CONDITIONS = [
    ('normal_0.25s', 0.25, False),
    ('long_0.80s_novib', 0.80, False),
    ('long_0.60s_vib', 0.60, True),
    ('long_0.90s_vib', 0.90, True),
    ('long_1.20s_vib', 1.20, True),
]


LEAD_S = 0.5   # leading digital silence for the θ-PLL floor initialisation


def analyze_item(pcm, midi, is_vib, vib_hz, vib_depth, win=1024):
    dur = len(pcm) / S.SR
    # θ-PLL on the item inside a 0.5 s leading-silence context (floor starts at -90 dB)
    pcm_ctx = np.concatenate([np.zeros(int(LEAD_S * S.SR)), np.asarray(pcm, dtype=np.float64)])
    th = C.theta_run(pcm_ctx)
    nb = len(th['boundaries'])
    gate_on = int(th['gate'].sum()) if th['gate'] is not None else 0
    # pitch track
    tr = S.f0_track(pcm, hop=160, win=win, f_lo=270.0, f_hi=720.0)
    f_true = S.midi_to_hz(midi)
    if dur <= 0.3:
        t0b, t1b = 0.07, dur - 0.03
    else:
        t0b, t1b = 0.10, dur - 0.06
    m = (tr['t'] >= t0b) & (tr['t'] < t1b) & (tr['r0'] >= 0.45) & (tr['f0'] > 0)
    n = int(m.sum())
    out = {'dur_s': dur, 'n_boundaries': nb, 'ghost_splits': max(0, nb - 1),
           'gate_on_frames': gate_on, 'theta_frames': th['n_theta_frames'],
           'boundary_times_in_item': [round(b['time_s'] - LEAD_S, 2) for b in th['boundaries']],
           'boundary_rate_sps': round(nb / dur, 3) if dur > 0 else 0.0,
           'body_frames': n}
    if n == 0:
        out.update({'median_abs_cents': None, 'midi_frame_acc': 0.0, 'flicker_rate': 1.0})
        return out
    cents = 1200.0 * np.log2(tr['f0'][m] / f_true)
    cents0 = cents - np.median(cents)
    midi_frames = np.round(69.0 + 12.0 * np.log2(tr['f0'][m] / 440.0)).astype(int)
    midi_acc = float(np.mean(midi_frames == midi))
    switches = int(np.sum(midi_frames[1:] != midi_frames[:-1])) if n > 1 else 0
    f_med = float(np.exp(np.median(np.log(tr['f0'][m]))))
    item_midi = int(round(S.hz_to_midi(f_med)))
    out.update({
        'item_f0_median': round(f_med, 1),
        'item_midi': item_midi,
        'item_midi_ok': bool(item_midi == midi),
        'item_cents_err': round(S.cents_err(f_med, f_true), 2),
        'median_abs_cents': round(float(np.median(np.abs(cents))), 2),
        'mean_cents': round(float(np.mean(cents)), 2),
        'cents_std': round(float(np.std(cents0)), 2),
        'outlier_rate_gt100c': round(float(np.mean(np.abs(cents0) > 100.0)), 4),
        'frames_within_50c_pct': round(float(np.mean(np.abs(cents0) <= 50.0)), 4),
        'midi_frame_acc': round(midi_acc, 4),
        'flicker_rate': round(1.0 - midi_acc, 4),
        'midi_switches': switches,
        'switches_per_s': round(switches / max(1e-6, t1b - t0b), 3),
    })
    if is_vib:
        # sinusoid fit on the cents track in 3.5..7.0 Hz
        tt = tr['t'][m]
        c_fit = np.clip(cents0, -80.0, 80.0)   # outlier-robust (-1200 cent octave errors)
        best = (0.0, 0.0)
        for f in np.arange(3.5, 7.01, 0.1):
            amp = 2.0 * abs(np.mean(c_fit * np.exp(-2j * np.pi * f * tt)))
            if amp > best[0]:
                best = (float(amp), float(f))
        out['vib_amp_est_cents'] = round(best[0], 1)
        out['vib_hz_est'] = round(best[1], 2)
        out['vib_hz_true'] = round(vib_hz, 2)
        out['vib_depth_true_cents'] = vib_depth
    return out


def main():
    t_all = time.time()
    res = {'schema': 'song-score-codec-axis3-v1',
           'design': {'syllables': SYLS, 'notes_midi': NOTES,
                      'notes_hz': [round(S.midi_to_hz(m), 2) for m in NOTES],
                      'vibrato_hz_set': VIB_HZ, 'vibrato_depth_cents': VIB_DEPTH,
                      'conditions': [c[0] for c in CONDITIONS]}}
    rows = {}
    for cname, dur, is_vib in CONDITIONS:
        items = []
        idx = 0
        for note in NOTES:
            for syl in SYLS:
                vhz = VIB_HZ[idx % len(VIB_HZ)]
                phase = (idx * 0.87) % (2 * math.pi)
                pcm = S.vocal_note_pcm(syl, note, dur,
                                       vib_hz=vhz if is_vib else 0.0,
                                       depth_cents=VIB_DEPTH if is_vib else 0.0,
                                       phase=phase)
                it = analyze_item(pcm, note, is_vib, vhz, VIB_DEPTH, win=1024)
                it.update({'syllable': syl, 'midi': note, 'vib_hz': vhz if is_vib else 0.0})
                if is_vib:
                    it512 = analyze_item(pcm, note, is_vib, vhz, VIB_DEPTH, win=512)
                    it['win512'] = {k: it512.get(k) for k in
                                    ('median_abs_cents', 'midi_frame_acc', 'flicker_rate',
                                     'vib_amp_est_cents', 'vib_hz_est')}
                items.append(it)
                idx += 1
        rows[cname] = items

    def agg(items, is_vib, win_key=None):
        def get(it, k):
            return it[win_key].get(k) if win_key else it.get(k)
        def vals(k):
            return [get(it, k) for it in items if get(it, k) is not None]
        nb = np.array([it['n_boundaries'] for it in items])
        gs = np.array([it['ghost_splits'] for it in items])
        d = {
            'n_items': len(items), 'dur_s': items[0]['dur_s'],
            'n_boundaries_mean': round(float(nb.mean()), 2),
            'n_boundaries_dist': {str(int(k)): int(v) for k, v in zip(*np.unique(nb, return_counts=True))},
            'ghost_splits_total': int(gs.sum()),
            'ghost_splits_mean': round(float(gs.mean()), 2),
            'items_with_ghost_split': int((gs > 0).sum()),
            'items_with_ghost_split_pct': round(100.0 * float((gs > 0).mean()), 1),
            'median_abs_cents_median': round(float(np.median(vals('median_abs_cents'))), 2) if vals('median_abs_cents') else None,
            'midi_frame_acc_mean': round(float(np.mean(vals('midi_frame_acc'))), 4) if vals('midi_frame_acc') else None,
            'midi_frame_acc_min': round(float(np.min(vals('midi_frame_acc'))), 4) if vals('midi_frame_acc') else None,
            'item_midi_acc': round(float(np.mean([it['item_midi_ok'] for it in items])), 4),
            'item_cents_abs_median': round(float(np.median([abs(it['item_cents_err']) for it in items])), 2),
            'flicker_rate_mean': round(float(np.mean(vals('flicker_rate'))), 4) if vals('flicker_rate') else None,
            'switches_per_s_mean': round(float(np.mean(vals('switches_per_s'))), 3) if vals('switches_per_s') else None,
            'outlier_rate_gt100c_mean': round(float(np.mean(vals('outlier_rate_gt100c'))), 4) if vals('outlier_rate_gt100c') else None,
            'frames_within_50c_pct_mean': round(float(np.mean(vals('frames_within_50c_pct'))), 4) if vals('frames_within_50c_pct') else None,
        }
        if is_vib:
            d['vib_amp_est_mean'] = round(float(np.mean(vals('vib_amp_est_cents'))), 1) if vals('vib_amp_est_cents') else None
            d['vib_hz_est_mean'] = round(float(np.mean(vals('vib_hz_est'))), 2) if vals('vib_hz_est') else None
            d['vib_hz_abs_err_mean'] = round(float(np.mean([abs(it['vib_hz_est'] - it['vib_hz'])
                                                             for it in items if 'vib_hz_est' in it])), 2)
        return d

    summary = {}
    for cname, dur, is_vib in CONDITIONS:
        s = agg(rows[cname], is_vib)
        if is_vib:
            s['win512'] = agg(rows[cname], is_vib, win_key='win512')
        summary[cname] = s

    res['summary'] = summary
    res['items'] = rows
    res['elapsed_s'] = round(time.time() - t_all, 1)
    (RESULTS / 'axis3_vibrato.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
