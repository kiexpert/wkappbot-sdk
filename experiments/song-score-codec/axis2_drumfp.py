#!/usr/bin/env python3
"""Axis 2 — drum/percussion beat-grid fingerprint for Δtempo false-alarm suppression.

Inputs (reused, read-only):
  * experiments/real-human-stream-remix/work/remix_stream.wav  (290.8 s)
  * experiments/real-human-stream-remix/results/stream_events.json
    (950 θ-PLL boundaries, 35 sections, 76 baseline tempo hints)
  * the self-synthesized song (work/song.wav, work/song_truth.json) + its sepB front-end

Fingerprint (codec_lib.beat_fingerprint, v3):
  onset strength = low+mid+high band log-flux (10 ms frames, 512/160 Hann)
  -> rolling 4 s window -> lag autocorrelation candidates (30..100 frames,
  60..200 BPM) -> per (period, phase) comb matched-filter z-statistic
  z = (mean_on_grid - mean_all)*sqrt(K)/std -> best (P, φ, z)
  active (drum mode) = z >= 9.0 ; bpm = 6000/P ; 8th grid = φ + k*P/2.

Gate ("drum fingerprint gate", causal):
  boundary at θ frame f (10 ms frame idx 2f+1) whose fingerprint frame is active
  -> it is NOT passed to TempoHinter (drum-mode boundaries are not treated as
  syllable-tempo evidence; the beat grid itself carries the tempo). The first
  boundary after a drum-mode stretch is passed with interval_frames=None so
  the hinter's interval ring restarts.

Writes results/axis2_drumfp.json.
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

import collections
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
REMIX = str(pathlib.Path(__file__).resolve().parent.parent / 'real-human-stream-remix')


def score_hints(hints, trans, sections, match_lo=-0.1, match_hi=3.0):
    used = set()
    hits = 0
    lat = []
    for tr in trans:
        cand = [(h['time_s'] - tr['t'], k) for k, h in enumerate(hints)
                if tr['t'] + match_lo <= h['time_s'] <= tr['t'] + match_hi and k not in used]
        if cand:
            cand.sort()
            used.add(cand[0][1])
            hits += 1
            lat.append(cand[0][0])
    fps = [h for k, h in enumerate(hints) if k not in used]

    def kind_at(t):
        for s in sections:
            if s['start_s'] <= t < s['end_s']:
                return 'beat' if s['kind'] == 'beat' else ('silence' if s['kind'] == 'silence' else 'speech')
        return '?'
    fp_kinds = dict(collections.Counter(kind_at(f['time_s']) for f in fps))
    return {
        'n_hints': len(hints), 'hits': hits, 'false_hints': len(fps),
        'recall': round(hits / len(trans), 3) if trans else 0.0,
        'precision': round(hits / len(hints), 3) if hints else 0.0,
        'false_by_section_kind': fp_kinds,
        'latency_median_s': round(float(np.median(lat)), 3) if lat else None,
        'latency_p90_s': round(float(np.percentile(lat, 90)), 3) if lat else None,
    }


def run_hinter(stream):
    h = C.TempoHinter(w=3, ratio_thr=1.40, sustain=1)
    out = []
    for e in stream:
        r = h.on_boundary(e['time_s'], e.get('interval_frames'))
        if r is not None:
            out.append(r)
    return out


def gate_boundaries(boundaries, fp, z_thr=9.0):
    """Causal drum-fingerprint gate: drop boundaries in drum-mode frames; the
    first kept boundary after drum mode gets interval_frames=None (ring reset)."""
    active = fp['z'] >= z_thr
    kept = []
    dropped_prev = False
    n_drop = 0
    for e in boundaries:
        fi = min(len(active) - 1, int(e['frame']) * 2 + 1)
        if active[fi]:
            dropped_prev = True
            n_drop += 1
            continue
        if dropped_prev:
            kept.append(dict(e, interval_frames=None))
            dropped_prev = False
        else:
            kept.append(e)
    return kept, n_drop


def main():
    t_all = time.time()
    res = {'schema': 'song-score-codec-axis2-v1'}

    # ---------------- remix stream (the prior 290.8 s benchmark stream) ----------------
    ev = json.load(open(f'{REMIX}/results/stream_events.json'))
    secs = ev['sections']
    bnd = ev['boundaries']
    pcm, _ = S.read_wav(f'{REMIX}/work/remix_stream.wav')
    x = S.to_float(pcm)
    dur = len(x) / S.SR

    # verify our θ-PLL re-run reproduces the saved boundaries exactly
    th = C.theta_run(x)
    reproduce = (th['boundaries'] == bnd)

    # true speed transitions (same definition as the prior report)
    trans = []
    for i in range(1, len(secs)):
        a, b = secs[i - 1], secs[i]
        if a['kind'] != 'silence' and b['kind'] != 'silence' and a['speed'] != b['speed']:
            trans.append({'t': secs[i]['onset_s'], 'from': a['speed'], 'to': b['speed']})

    t0 = time.time()
    fp = C.beat_fingerprint(x)
    fp_time = time.time() - t0

    def sec_kind(s):
        return 'beat' if s['kind'] == 'beat' else ('silence' if s['kind'] == 'silence' else 'speech')

    kind_agg = collections.defaultdict(list)
    bpm_beat = []
    grid_err = []
    for s in secs:
        a = int(s['start_s'] * 100)
        b = int(s['end_s'] * 100)
        k = sec_kind(s)
        kind_agg[k].append(round(float(fp['active'][a:b].mean()), 3))
        if k == 'beat':
            m = fp['active'][a:b]
            if m.any():
                bpm_beat.append(float(np.median(fp['bpm'][a:b][m])))
            g = C.fit_grid(fp, s['start_s'] + 0.5, s['end_s'])
            if g is not None:
                # beat grid vs the true 135 BPM beat times (beat noise starts at section start)
                P = g['period_frames']
                ph = g['phase_abs']
                beat_s = 60.0 / 135.0
                errs = []
                for kk in range(0, int((s['duration_s'] - 1.0) / beat_s)):
                    tb = s['start_s'] + kk * beat_s
                    # predicted grid time nearest tb
                    fps_ = (tb - 0.016) * 100
                    kk2 = round((fps_ - ph) / P)
                    t_pred = (ph + kk2 * P) / 100.0 + 0.016
                    errs.append(abs(t_pred - tb))
                grid_err.append(float(np.median(errs)))

    # baseline hints (reproduce prior 76 hints / 14 hits / 62 fp)
    base_hints = run_hinter(bnd)
    base_score = score_hints(base_hints, trans, secs)

    # threshold sweep (operating point z_thr = 9.0)
    sweep = []
    for zthr in (6.0, 7.0, 8.0, 9.0, 10.0, 11.0, 12.0):
        kept, n_drop = gate_boundaries(bnd, fp, z_thr=zthr)
        sc = score_hints(run_hinter(kept), trans, secs)
        sc['z_thr'] = zthr
        sc['boundaries_kept'] = len(kept)
        sc['boundaries_dropped'] = n_drop
        sweep.append(sc)

    op_z = 9.0
    kept, n_drop = gate_boundaries(bnd, fp, z_thr=op_z)
    masked_hints = run_hinter(kept)
    masked_score = score_hints(masked_hints, trans, secs)

    # ablation: near-grid-only masking (keep drum-mode boundaries that are not on the 8th grid)
    ng_kept = []
    dropped_prev = False
    for e in bnd:
        fi = min(len(fp['z']) - 1, int(e['frame']) * 2 + 1)
        near = (fp['z'][fi] >= op_z) and (fp['dist_grid'][fi] <= 2.0)
        if near:
            dropped_prev = True
            continue
        if dropped_prev:
            ng_kept.append(dict(e, interval_frames=None))
            dropped_prev = False
        else:
            ng_kept.append(e)
    ng_score = score_hints(run_hinter(ng_kept), trans, secs)
    ng_score['boundaries_kept'] = len(ng_kept)

    res['remix_stream'] = {
        'duration_s': round(dur, 3), 'n_boundaries': len(bnd),
        'theta_boundaries_reproduced_identical': bool(reproduce),
        'fingerprint_host_time_s': round(fp_time, 2),
        'fingerprint': {
            'active_fraction_by_section_kind': {k: {'mean': round(float(np.mean(v)), 3),
                                                    'min': round(float(np.min(v)), 3),
                                                    'max': round(float(np.max(v)), 3), 'n_sections': len(v)}
                                                for k, v in kind_agg.items()},
            'beat_section_bpm_median': round(float(np.median(bpm_beat)), 2) if bpm_beat else None,
            'beat_section_bpm_range': [round(min(bpm_beat), 2), round(max(bpm_beat), 2)] if bpm_beat else None,
            'beat_grid_phase_error_median_ms': round(float(np.median(grid_err)) * 1000, 1) if grid_err else None,
            'true_bpm': 135.0,
            'z_threshold': op_z,
        },
        'baseline': base_score,
        'masked_op_z9': masked_score,
        'ablation_near_grid_only_z9': ng_score,
        'sweep_z_threshold': sweep,
        'false_alarm_reduction': {
            'total_false_alarms': [base_score['false_hints'], masked_score['false_hints']],
            'beat_origin_false_alarms': [base_score['false_by_section_kind'].get('beat', 0),
                                         masked_score['false_by_section_kind'].get('beat', 0)],
            'beat_origin_reduction_percent': round(
                100.0 * (1 - masked_score['false_by_section_kind'].get('beat', 0) /
                         max(1, base_score['false_by_section_kind'].get('beat', 0))), 1),
            'total_false_reduction_percent': round(
                100.0 * (1 - masked_score['false_hints'] / max(1, base_score['false_hints'])), 1),
            'true_hits_kept': [base_score['hits'], masked_score['hits']],
            'recall': [base_score['recall'], masked_score['recall']],
            'precision': [base_score['precision'], masked_score['precision']],
            'boundaries_dropped': n_drop,
        },
    }

    # ---------------- self-synthesized song (constant 135 BPM -> zero true tempo changes) ----------------
    sc_song = json.load(open(WORK / 'song_truth.json'))
    sepB = S.to_float(S.read_wav(WORK / 'sepB.wav')[0])
    mix = S.to_float(S.read_wav(WORK / 'song.wav')[0])
    th_song = C.theta_run(sepB)
    sb = th_song['boundaries']
    fp_song = C.beat_fingerprint(mix)
    base_song = run_hinter(sb)
    kept_song, drop_song = gate_boundaries(sb, fp_song, z_thr=op_z)
    masked_song = run_hinter(kept_song)
    # section-kind stats of song fingerprint
    song_kind = collections.defaultdict(list)
    for s in sc_song['sections']:
        a = int(s['start_s'] * 100)
        b = int(s['end_s'] * 100)
        song_kind[s['name']].append(round(float(fp_song['active'][a:b].mean()), 3))
    m_active = fp_song['active']
    res['song'] = {
        'duration_s': sc_song['duration_s'], 'bpm': sc_song['bpm'],
        'true_tempo_changes': 0,
        'n_theta_boundaries_sepB': len(sb),
        'fingerprint_active_by_section': {k: round(float(np.mean(v)), 3) for k, v in song_kind.items()},
        'fingerprint_bpm_active_median': round(float(np.median(fp_song['bpm'][m_active])), 2) if m_active.any() else None,
        'baseline_hints': len(base_song),
        'masked_hints_z9': len(masked_song),
        'boundaries_kept': len(kept_song), 'boundaries_dropped': drop_song,
        'baseline_hint_rate_per_min': round(len(base_song) / (sc_song['duration_s'] / 60.0), 2),
        'masked_hint_rate_per_min': round(len(masked_song) / (sc_song['duration_s'] / 60.0), 2),
        'note': 'constant-tempo song: every tempo hint is a false alarm (no true tempo change)',
    }

    res['elapsed_s'] = round(time.time() - t_all, 1)
    (RESULTS / 'axis2_drumfp.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(res['remix_stream']['baseline'], ensure_ascii=False))
    print(json.dumps(res['remix_stream']['masked_op_z9'], ensure_ascii=False))
    print(json.dumps(res['remix_stream']['false_alarm_reduction'], ensure_ascii=False))
    print(json.dumps(res['remix_stream']['fingerprint'], ensure_ascii=False))
    print(json.dumps(res['song'], ensure_ascii=False))
    print('sweep:')
    for s in sweep:
        print(' z', s['z_thr'], 'kept', s['boundaries_kept'], 'hints', s['n_hints'], 'hits', s['hits'],
              'fp', s['false_hints'], s['false_by_section_kind'], 'rec', s['recall'], 'prec', s['precision'])


if __name__ == '__main__':
    main()
