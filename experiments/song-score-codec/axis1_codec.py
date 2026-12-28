#!/usr/bin/env python3
"""Axis 1 — ultra-compressed song/score event token codec (WSSC1, real binary serialization).

Pipeline (audio -> tokens -> bytes -> decode):
  mix (self-synthesized 135 BPM song, 50 bars = 88.9 s, 0% copyright)
    -> vocal front-end  : speech-sep-light B_fluxgate (reused unchanged)
    -> θ-PLL boundaries : ThetaPLLBezierLong (81.4 s fix)   -> vocal syllable events
    -> R0 autocorrelation F0 (64 ms Hann, first-peak lag)   -> vocal MIDI pitch + flags
    -> beat-grid drum fingerprint (comb z on band flux)     -> kick / snare / hi-hat events
    -> low-band autocorr per beat                           -> bass events
    -> chroma triad match per beat                          -> chord events
    -> WSSC1 binary (16 B header + 4 B/event + 0/1 B flags/Δtempo, rest tokens for time)
    -> decode & verify; compare with truth (cents, semitone hit rate, P/R).

Writes results/axis1_codec.json, work/song_events.bin (+ oracle_score.bin), work/sepB.wav.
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
import struct
import sys
import time

import numpy as np

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'speech-sep-light'))

import song_lib as S                 # noqa: E402
import codec_lib as C               # noqa: E402
import sep_core as SEP              # noqa: E402

SR = S.SR
HERE = S.HERE
WORK = S.WORK
RESULTS = S.RESULTS


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------
def vibrato_fit(track, t0, t1, f_center):
    """Fit a sinusoid on the cents track in [t0,t1): returns (best_hz, amp_cents, n)."""
    t = track['t']
    m = (t >= t0) & (t < t1) & (track['r0'] >= 0.40) & (track['f0'] > 0)
    n = int(m.sum())
    if n < 8:
        return 0.0, 0.0, n
    tt = t[m]
    c = 1200.0 * np.log2(track['f0'][m] / f_center)
    c = c - np.median(c)
    best = (0.0, 0.0)
    for f in np.arange(4.3, 6.71, 0.1):
        e = np.exp(-2j * np.pi * f * tt)
        amp = 2.0 * abs(np.mean(c * e))
        if amp > best[0]:
            best = (float(amp), float(f))
    return best[1], best[0], n


def map_note(t, vocal, lo=0.02, hi=0.02):
    for v in vocal:
        if v['start_s'] - lo <= t < v['start_s'] + v['dur_s'] - hi:
            return v
    return None


def active_runs(active, min_len=60, merge_gap=40):
    """Contiguous True runs in a boolean array (merge short gaps)."""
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
    sc = json.load(open(WORK / 'song_truth.json'))
    mix_i16, _ = S.read_wav(WORK / 'song.wav')
    mix = S.to_float(mix_i16)
    vocal_stem = S.to_float(S.read_wav(WORK / 'stem_vocal.wav')[0])
    dur_s = len(mix) / SR
    dur_ms = int(round(dur_s * 1000))
    vocal = sc['vocal']
    res = {'schema': 'song-score-codec-axis1-v1',
           'song': {'duration_s': round(dur_s, 3), 'bpm': sc['bpm'], 'bars': sc['total_bars'],
                    'n_vocal_truth': len(vocal), 'n_drum_truth': len(sc['drums']),
                    'n_bass_truth': len(sc['bass']), 'n_chord_truth': len(sc['chords']),
                    'copyright': '0% — original melody/lyrics/chords/drums, all synthesized'}}

    # ------------------------------------------------------------------ 1. vocal front-end
    t0 = time.time()
    sepB = SEP.process_batch(mix, 'B_fluxgate')
    S.write_wav(WORK / 'sepB.wav', S.to_int16(sepB))
    res['frontend'] = {'method': 'sep_core.process_batch(B_fluxgate) — reused unchanged',
                       'host_time_s': round(time.time() - t0, 2)}

    # θ-PLL boundaries on three front-ends (ablation)
    th_abl = {}
    for name, sig in (('sepB', sepB), ('mix', mix), ('oracle_vocal', vocal_stem)):
        r = C.theta_run(sig)
        b = r['boundaries']
        mapped = [e for e in b if map_note(e['time_s'], vocal) is not None]
        per_note = {}
        for e in mapped:
            v = map_note(e['time_s'], vocal)
            per_note.setdefault(id(v), []).append(e['time_s'])
        th_abl[name] = {
            'n_boundaries': len(b), 'boundary_rate_sps': round(len(b) / dur_s, 3),
            'mapped_to_truth_notes': len(mapped), 'unmapped': len(b) - len(mapped),
            'notes_with_ge1_boundary': len(per_note), 'notes_total': len(vocal),
            'notes_with_gt1_boundary': sum(1 for v in per_note.values() if len(v) > 1),
            'ghost_splits': sum(len(v) - 1 for v in per_note.values()),
        }
    res['theta_frontends'] = th_abl

    # chosen front-end stats reused below
    th = C.theta_run(sepB)
    boundaries = th['boundaries']
    gate = th['gate']

    # ------------------------------------------------------------------ 2. pitch (R0 autocorr)
    trB = S.f0_track(sepB, hop=160, win=1024, f_lo=270.0, f_hi=720.0)
    trB512 = S.f0_track(sepB, hop=160, win=512, f_lo=270.0, f_hi=720.0)
    trMix = S.f0_track(mix, hop=160, win=1024, f_lo=270.0, f_hi=720.0)
    trVoc = S.f0_track(vocal_stem, hop=160, win=1024, f_lo=270.0, f_hi=720.0)

    # note-level pitch accuracy ablation (truth note body span)
    def note_level(tr, tr_fallback=None):
        errs = []
        hits = 0
        within1 = 0
        n = 0
        none = 0
        for v in vocal:
            a = v['start_s'] + min(0.04, v['dur_s'] * 0.2)
            b = v['start_s'] + v['dur_s'] - min(0.03, v['dur_s'] * 0.15)
            f, nf = S.f0_median_span(tr, a, b, r0_min=0.45)
            if f is None and tr_fallback is not None:
                f, nf = S.f0_median_span(tr_fallback, a, b, r0_min=0.45)
            if f is None:
                none += 1
                continue
            e = S.cents_err(f, S.midi_to_hz(v['midi']))
            errs.append(e)
            n += 1
            m = int(round(S.hz_to_midi(f)))
            hits += int(m == v['midi'])
            within1 += int(abs(m - v['midi']) <= 1)
        errs = np.array(errs)
        return {'n': n, 'none': none,
                'median_abs_cents': round(float(np.median(np.abs(errs))), 2),
                'p90_abs_cents': round(float(np.percentile(np.abs(errs), 90)), 2),
                'mean_cents': round(float(errs.mean()), 2),
                'semitone_hit_rate': round(hits / max(1, n), 4),
                'within_1_semitone_rate': round(within1 / max(1, n), 4)}

    res['pitch_note_level'] = {
        'sepB_win1024': note_level(trB, trB512),
        'sepB_win512': note_level(trB512),
        'mix_raw_win1024': note_level(trMix),
        'oracle_vocal_win1024': note_level(trVoc),
        'method': 'R0 64 ms Hann autocorr (vocoder_feats design), normalized by window AC, '
                  'first strong peak (shortest lag) + parabolic lag refinement, vocal range '
                  '270-720 Hz (D4..E5 ±1 semitone); per-note log-F0 median over voiced frames.',
    }

    # ------------------------------------------------------------------ 3. vocal tokens from boundaries
    # true note start times sorted for fast lookup
    times = [v['start_s'] for v in vocal]
    vocal_tokens = []
    tok_eval = {'n_tokens': 0, 'unmapped_boundaries': 0}
    cents_errs = []
    midi_hits = 0
    midi_n = 0
    flags_long_ok = 0
    flags_long_n = 0
    flags_vib_ok = 0
    flags_vib_n = 0
    vib_detected = 0
    long_detected = 0
    for i, e in enumerate(boundaries):
        t = e['time_s']
        v = map_note(t, vocal)
        if v is None:
            tok_eval['unmapped_boundaries'] += 1
            continue
        note_end = v['start_s'] + v['dur_s']
        next_t = boundaries[i + 1]['time_s'] if i + 1 < len(boundaries) else None
        seg_end = note_end - 0.005
        if next_t is not None:
            seg_end = min(seg_end, next_t - 0.01)
        seg_end = min(seg_end, t + 0.45)
        if seg_end < t + 0.05:
            seg_end = min(note_end, t + 0.05)
        f, nf = S.f0_median_span(trB, t + 0.01, seg_end, r0_min=0.45)
        if f is None:
            f, nf = S.f0_median_span(trB512, t + 0.01, seg_end, r0_min=0.40)
        if f is None:
            midi = 0
        else:
            mf = S.hz_to_midi(f)
            midi = int(round(mf))
            cents_errs.append(S.cents_err(f, S.midi_to_hz(v['midi'])))
            midi_n += 1
            midi_hits += int(midi == v['midi'])
        # flags: long = lyric note duration >= 0.6 s (lyric-aligned timing);
        #        vibrato = audio f0 sinusoid fit 4.5-6.5 Hz, amplitude >= 15 cents
        span_dur = v['dur_s']
        is_long = span_dur >= 0.6
        vib_hz, vib_amp, vib_n = 0.0, 0.0, 0
        if span_dur >= 0.5:
            f_cen = S.midi_to_hz(midi if midi > 0 else v['midi'])
            vib_hz, vib_amp, vib_n = vibrato_fit(trB512, min(t + 0.06, v['start_s'] + 0.06),
                                                 note_end - 0.04, f_cen)
        is_vib = bool(span_dur >= 0.5 and vib_n >= 8 and 4.5 <= vib_hz <= 6.5 and vib_amp >= 15.0)
        flags = (C.FLAG_LONG if is_long else 0) | (C.FLAG_VIB if is_vib else 0)
        vocal_tokens.append({'t_ms': int(round(t * 1000)), 'source': C.SRC_VOCAL,
                             'id': int(v['codepoint']), 'midi': int(midi),
                             'flags': flags if flags else None,
                             '_truth_midi': v['midi'], '_truth_long': v['long'],
                             '_truth_vib': v['vibrato'], '_vib_hz_est': round(vib_hz, 2),
                             '_vib_amp_est': round(vib_amp, 1), '_seg_dur_s': round(span_dur, 3)})
        tok_eval['n_tokens'] += 1
        long_detected += int(is_long)
        vib_detected += int(is_vib)
        flags_long_n += 1
        flags_long_ok += int(is_long == bool(v['long']))
        flags_vib_n += 1
        flags_vib_ok += int(is_vib == bool(v['vibrato']))

    cents_errs = np.array(cents_errs) if cents_errs else np.array([0.0])
    tok_eval.update({
        'pitch_tokens_scored': midi_n,
        'median_abs_cents': round(float(np.median(np.abs(cents_errs))), 2),
        'p90_abs_cents': round(float(np.percentile(np.abs(cents_errs), 90)), 2),
        'mean_cents': round(float(cents_errs.mean()), 2),
        'semitone_hit_rate': round(midi_hits / max(1, midi_n), 4),
        'long_flag_acc': round(flags_long_ok / max(1, flags_long_n), 4),
        'vibrato_flag_acc': round(flags_vib_ok / max(1, flags_vib_n), 4),
        'long_detected': long_detected, 'vibrato_detected': vib_detected,
        'vibrato_false_neg': sum(1 for x in vocal_tokens if x['_truth_vib'] and not (x['flags'] or 0) & C.FLAG_VIB),
        'vibrato_false_pos': sum(1 for x in vocal_tokens if (not x['_truth_vib']) and (x['flags'] or 0) & C.FLAG_VIB),
        'long_false_neg': sum(1 for x in vocal_tokens if x['_truth_long'] and not (x['flags'] or 0) & C.FLAG_LONG),
        'long_false_pos': sum(1 for x in vocal_tokens if (not x['_truth_long']) and (x['flags'] or 0) & C.FLAG_LONG),
    })
    res['vocal_tokens'] = tok_eval

    # ------------------------------------------------------------------ 4. drum fingerprint + hits
    t0 = time.time()
    fp = C.beat_fingerprint(mix)
    fp_time = time.time() - t0
    runs = active_runs(fp['active'], min_len=60, merge_gap=40)
    drum_tokens = []
    bass_tokens = []
    chord_tokens = []
    lowpass = C.lowpass_fft(mix, 120.0)
    beat_span_notes = []   # for per-beat accuracy evaluation (bass / chord)
    prev_chord = None
    prev_bass = None
    grid_dbg = []
    BLOCK_F = 800      # 8 s block: refit the beat grid (tempo drift compensation)
    for (a, b) in runs:
        prev_chord = None
        prev_bass = None
        last_drum_t = {}
        last_beat_t = -1.0
        for bs in range(a, b, BLOCK_F):
            be = min(b, bs + BLOCK_F)
            if be - bs < 80:
                continue
            ts, te = bs / 100.0, be / 100.0
            g = C.fit_grid(fp, ts, te)
            if g is None or g['z_median'] < 9.0:
                continue
            grid_dbg.append({'start_s': round(ts, 2), 'end_s': round(te, 2),
                             'bpm': round(g['bpm'], 2), 'period_frames': round(g['period_frames'], 2),
                             'z_median': round(g['z_median'], 1)})
            hits = C.detect_drum_hits(fp, g, ts, te)
            for h in hits:
                if h['time_s'] < ts or h['time_s'] >= te:
                    continue
                lt = last_drum_t.get(h['instr'], -1.0)
                if h['time_s'] - lt < 0.03:
                    continue
                last_drum_t[h['instr']] = h['time_s']
                drum_tokens.append({'t_ms': int(round(h['time_s'] * 1000)), 'source': C.SRC_DRUM,
                                    'id': int(h['instr']), 'midi': 0})
            # per-beat bass & chord over the block's beat grid
            P = g['period_frames']
            ph = g['phase_abs']
            kb0 = int(math.floor((ts * 100 - ph) / P))
            kb1 = int(math.floor((te * 100 - ph) / P))
            for kb in range(kb0, kb1 + 1):
                tb = (ph + kb * P) / 100.0 + 0.016
                te_b = tb + P * 0.01
                if tb < ts - 0.02 or tb >= te - 0.02:
                    continue
                if tb - last_beat_t < 0.05:
                    continue
                last_beat_t = tb
                # chord: chroma of the beat span
                ch = C.chroma_of_span(mix, tb + 0.01, te_b - 0.01, 80.0, 320.0)
                root_pc, qual, cscore = C.match_chord(ch)
                root_midi = 48 + ((root_pc + 6) % 12) - 6
                # bass: sustained low-band energy gate (bass note onset) then low-band F0
                a_s = int((tb + 0.25) * SR)
                b_s = min(len(lowpass), int(min(te_b, tb + 0.40) * SR))
                sus = float(np.sqrt((lowpass[a_s:b_s] ** 2).mean())) if b_s > a_s else 0.0
                bmidi = 0
                if sus >= 0.04:
                    bf, bn = C.bass_f0_of_span(lowpass, tb + 0.01, min(te_b, tb + 0.41), f_lo=32.0, f_hi=120.0)
                    bmidi = int(round(S.hz_to_midi(bf))) if bf is not None else 0
                    if not (24 <= bmidi <= 55):
                        bmidi = 0
                tc = None
                for c in sc['chords']:
                    if c['start_s'] - 0.02 <= tb < c['start_s'] + c['dur_s'] - 0.02:
                        tc = c
                        break
                beat_span_notes.append({'t': round(tb, 3), 'chord_det': (root_pc, qual),
                                        'chord_true': (tc['root'] % 12, tc['quality']) if tc else None,
                                        'chord_name': tc['name'] if tc else None,
                                        'bass_det': bmidi, 'bass_sus': round(sus, 4),
                                        'bass_true': tc['bass_midi'] if tc else None})
                if (root_pc, qual) != prev_chord:
                    chord_tokens.append({'t_ms': int(round(tb * 1000)), 'source': C.SRC_CHORD,
                                         'id': int(qual), 'midi': int(root_midi)})
                    prev_chord = (root_pc, qual)
                if bmidi > 0:
                    bass_tokens.append({'t_ms': int(round(tb * 1000)), 'source': C.SRC_BASS,
                                        'id': 0, 'midi': int(bmidi)})

    res['drum_fingerprint'] = {
        'host_time_s': round(fp_time, 2),
        'active_fraction_overall': round(float(fp['active'].mean()), 4),
        'n_active_runs': len(runs), 'grids_used': len(grid_dbg),
        'grids_sample': grid_dbg[:10],
        'bpm_median': round(float(np.median([g['bpm'] for g in grid_dbg])), 2) if grid_dbg else 0.0,
    }

    # drum accuracy
    truth_drums = sc['drums']
    def match_drums(det, truth_list, tol=0.055):
        out = {}
        used_all = set()
        for instr in (0, 1, 2):
            d = [x for x in det if x['id'] == instr]
            T = [h for h in truth_list if h['instr'] == instr]
            used = set()
            errs = []
            for x in d:
                ts_ = x['t_ms'] / 1000.0
                cand = [(abs(ts_ - t['time_s']), k) for k, t in enumerate(T)
                        if k not in used and abs(ts_ - t['time_s']) <= tol]
                if cand:
                    cand.sort()
                    used.add(cand[0][1])
                    used_all.add((instr, cand[0][1]))
                    errs.append(cand[0][0])
            tp = len(used)
            out[C.DRUM_NAMES[instr]] = {
                'detected': len(d), 'truth': len(T), 'tp': tp,
                'precision': round(tp / max(1, len(d)), 3),
                'recall': round(tp / max(1, len(T)), 3),
                'timing_median_abs_ms': round(float(np.median(errs)) * 1000, 1) if errs else None}
        tot_det = sum(v['detected'] for v in out.values())
        tot_tp = sum(v['tp'] for v in out.values())
        tot_truth = sum(v['truth'] for v in out.values())
        out['overall'] = {'detected': tot_det, 'truth': tot_truth, 'tp': tot_tp,
                          'precision': round(tot_tp / max(1, tot_det), 3),
                          'recall': round(tot_tp / max(1, tot_truth), 3),
                          'f1': round(2 * tot_tp / max(1, tot_det + tot_truth), 3)}
        return out
    res['drum_tokens_eval'] = match_drums(drum_tokens, truth_drums)
    res['drum_tokens_eval']['n_tokens'] = len(drum_tokens)

    # chord/bass per-beat accuracy (only beats where truth has a chord)
    chord_tot = sum(1 for x in beat_span_notes if x['chord_true'] is not None)
    chord_ok = sum(1 for x in beat_span_notes if x['chord_true'] is not None
                   and x['chord_det'] == x['chord_true'])
    # bass token evaluation against truth bass notes (time +-0.1 s, same midi)
    used_b = set()
    bass_tp = 0
    for b in bass_tokens:
        t = b['t_ms'] / 1000.0
        cand = [(abs(t - tb_['start_s']), i) for i, tb_ in enumerate(sc['bass'])
                if i not in used_b and abs(t - tb_['start_s']) <= 0.10]
        if cand:
            cand.sort()
            i = cand[0][1]
            used_b.add(i)
            if sc['bass'][i]['midi'] == b['midi']:
                bass_tp += 1
    res['chord_bass_beat_level'] = {
        'n_beats_with_truth': chord_tot,
        'chord_beat_accuracy': round(chord_ok / max(1, chord_tot), 4),
        'n_chord_tokens': len(chord_tokens),
        'oracle_chord_tokens': len(sc['chords']),
        'n_bass_tokens': len(bass_tokens),
        'bass_truth_notes': len(sc['bass']),
        'bass_tp_time_and_pitch': bass_tp,
        'bass_precision': round(bass_tp / max(1, len(bass_tokens)), 3),
        'bass_recall': round(bass_tp / max(1, len(sc['bass'])), 3),
        'note': 'chord/bass detected per detected beat (fingerprint beat grid); chord token on change; '
                'bass token on onset (sustained low-band RMS >= 0.04 gate) with low-band F0 (32-120 Hz)',
    }

    # ------------------------------------------------------------------ 5. serialize (WSSC1)
    all_events = drum_tokens + bass_tokens + chord_tokens + vocal_tokens
    # strip private _ keys before encoding (encoder ignores them anyway)
    blob, enc_stats = C.encode_stream(all_events, dur_ms, bpm=sc['bpm'])
    (WORK / 'song_events.bin').write_bytes(blob)

    # oracle (truth) score stream — codec lower bound with exact events
    oracle_events = []
    for h in sc['drums']:
        oracle_events.append({'t_ms': int(round(h['time_s'] * 1000)), 'source': C.SRC_DRUM,
                              'id': h['instr'], 'midi': 0})
    prev_c = None
    for c in sc['chords']:
        key = (c['root'] % 12, c['quality'])
        if key != prev_c:
            root_midi = 48 + ((c['root'] % 12 + 6) % 12) - 6
            oracle_events.append({'t_ms': int(round(c['start_s'] * 1000)), 'source': C.SRC_CHORD,
                                  'id': c['quality'], 'midi': root_midi})
            prev_c = key
    prev_b = None
    for b in sc['bass']:
        if b['midi'] != prev_b:
            oracle_events.append({'t_ms': int(round(b['start_s'] * 1000)), 'source': C.SRC_BASS,
                                  'id': 0, 'midi': b['midi']})
            prev_b = b['midi']
    for v in vocal:
        fl = (C.FLAG_LONG if v['long'] else 0) | (C.FLAG_VIB if v['vibrato'] else 0)
        oracle_events.append({'t_ms': int(round(v['start_s'] * 1000)), 'source': C.SRC_VOCAL,
                              'id': v['codepoint'], 'midi': v['midi'], 'flags': fl or None})
    ob, oenc = C.encode_stream(oracle_events, dur_ms, bpm=sc['bpm'])
    (WORK / 'oracle_score.bin').write_bytes(ob)

    # decode & verify round-trip
    hdr, dec_events, metas = C.decode_stream(blob)
    re_events = [e for e in dec_events]
    n_dec = len(re_events)
    # consistency: decoded times match quantised encoded event times after sorting
    enc_sorted = sorted(all_events, key=lambda e: (int(e['_tick']), C.SRC_ORDER[int(e['source'])],
                                                   int(e.get('id', 0)), int(e.get('midi', 0))))
    time_ok = all(d['time_ms'] == int(e['_tick']) * 10 for d, e in zip(re_events, enc_sorted))
    src_ok = all(d['source'] == e['source'] and d['id'] == int(e['id']) and d['midi'] == int(e['midi'])
                 for d, e in zip(re_events, enc_sorted))
    # pitch reconstruction from the DECODED vocal tokens vs truth
    dec_voc = [d for d in re_events if d['source'] == C.SRC_VOCAL]
    dec_voc_ok = 0
    dec_voc_n = 0
    for d in dec_voc:
        v = map_note(d['time_ms'] / 1000.0, vocal)
        if v is None:
            continue
        dec_voc_n += 1
        dec_voc_ok += int(d['midi'] == v['midi'])

    kb_per_min = (len(blob) / 1024.0) / (dur_s / 60.0)        # KiB/min (1024)
    kb_dec_per_min = (len(blob) / 1000.0) / (dur_s / 60.0)    # KB/min (1000)
    mp3_128 = 960.0  # KB/min (16 kB/s * 60)
    # actual mp3 of the same song
    mp3_path = WORK / 'song_128k.mp3'
    import subprocess
    subprocess.run(['ffmpeg', '-nostdin', '-y', '-v', 'error', '-i', str(WORK / 'song.wav'),
                    '-c:a', 'libmp3lame', '-b:a', '128k', str(mp3_path)], check=True)
    mp3_bytes = mp3_path.stat().st_size

    res['codec'] = {
        'format': 'WSSC1: 16 B header + 4 B/event (id u16, source_id u8, midi u8) '
                  '+ optional 1 B flags/Δtempo; rest tokens (id=ticks*10ms) carry timing',
        'duration_s': round(dur_s, 3),
        'analyzer_stream': {'bytes': len(blob), 'kb_1000_per_min': round(kb_dec_per_min, 3),
                            'KiB_per_min': round(kb_per_min, 3),
                            'kbps_equivalent': round(len(blob) * 8 / dur_s / 1000.0, 4),
                            'compression_vs_mp3_128kbps_nominal': round(mp3_128 / kb_dec_per_min, 1),
                            'compression_vs_mp3_128kbps_actual_file': round(mp3_bytes / len(blob), 1),
                            'mp3_128k_actual_bytes': mp3_bytes,
                            'bytes_per_event': round(len(blob) / max(1, len(all_events)), 2),
                            **enc_stats,
                            'per_source_tokens': {
                                'vocal': len(vocal_tokens), 'drum': len(drum_tokens),
                                'bass': len(bass_tokens), 'chord': len(chord_tokens)}},
        'oracle_score_stream': {'bytes': len(ob), 'kb_1000_per_min': round((len(ob) / 1000.0) / (dur_s / 60.0), 3),
                                'KiB_per_min': round((len(ob) / 1024.0) / (dur_s / 60.0), 3),
                                'compression_vs_mp3_128kbps_nominal': round(mp3_128 / ((len(ob) / 1000.0) / (dur_s / 60.0)), 1),
                                **oenc},
        'decode': {'header': hdr, 'n_decoded_events': n_dec, 'n_metas': len(metas),
                   'times_match_encoded': time_ok, 'fields_match_encoded': src_ok,
                   'decoded_vocal_tokens': len(dec_voc), 'decoded_vocal_scored': dec_voc_n,
                   'decoded_semitone_hit_rate': round(dec_voc_ok / max(1, dec_voc_n), 4)},
    }

    # summary numbers
    res['summary'] = {
        'kb_per_min_1000': res['codec']['analyzer_stream']['kb_1000_per_min'],
        'compression_vs_mp3_128_nominal': res['codec']['analyzer_stream']['compression_vs_mp3_128kbps_nominal'],
        'vocal_token_median_abs_cents': tok_eval['median_abs_cents'],
        'vocal_token_semitone_hit_rate': tok_eval['semitone_hit_rate'],
        'note_level_semitone_hit_rate_sepB': res['pitch_note_level']['sepB_win1024']['semitone_hit_rate'],
        'drum_overall_f1': res['drum_tokens_eval']['overall']['f1'],
        'chord_beat_acc': res['chord_bass_beat_level']['chord_beat_accuracy'],
        'bass_precision': res['chord_bass_beat_level']['bass_precision'],
        'bass_recall': res['chord_bass_beat_level']['bass_recall'],
    }
    res['elapsed_s'] = round(time.time() - t_all, 1)
    (RESULTS / 'axis1_codec.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print(json.dumps(res['summary'], ensure_ascii=False, indent=1))
    print('codec:', json.dumps(res['codec']['analyzer_stream'], ensure_ascii=False))
    print('oracle:', json.dumps(res['codec']['oracle_score_stream'], ensure_ascii=False))
    print('theta:', json.dumps(res['theta_frontends'], ensure_ascii=False))
    print('pitch:', json.dumps(res['pitch_note_level'], ensure_ascii=False))
    print('vocal tokens:', json.dumps(res['vocal_tokens'], ensure_ascii=False))
    print('drums:', json.dumps(res['drum_tokens_eval'], ensure_ascii=False))
    print('chord/bass:', json.dumps(res['chord_bass_beat_level'], ensure_ascii=False))
    print('decode:', json.dumps(res['codec']['decode'], ensure_ascii=False))


if __name__ == '__main__':
    main()
