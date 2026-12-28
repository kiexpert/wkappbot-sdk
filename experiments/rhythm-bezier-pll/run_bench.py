#!/usr/bin/env python3
"""Benchmark: energy-gated theta-PLL + cubic-Bezier period curve (module 1) and
2D cubic-Bezier trajectory filter / L2 prefilter (module 2), against the existing
WordBeatBoundaryDetector port and the PR #1454 refined rhythm estimator.

Same synthetic stress panel as PR #1454 (eSpeak-NG WASM ko / ko+whisper, FFmpeg
atempo 1..3x, synthetic noise) plus a non-uniform rate-change stream (slow -> fast
-> stop -> resume), sudden impacts, and a 3,256-syllable energy-shape gallery from
rank15-round8 r8_base.sqlite (read-only).

Outputs:
  results-rhythm-bezier-pll.json   full numbers
  work/rhythm_samples.sqlite       generated PCM samples for pool ingestion (ingest_pool.py)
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
        _wk_missing += [f for f in ['rank15-expansion/node_modules/espeak-ng', 'rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import hashlib
import json
import math
import os
import random
import sqlite3
import statistics
import sys
import time
import zlib
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(EXP / 'audio-tokens-v2'))

import audio_tokens_v2 as AT          # noqa: E402  (PR #1454 branch, read-only import)
import theta_pll_bezier as TH         # noqa: E402
import bezier2d_prefilter as BZ       # noqa: E402

NODE = os.environ.get('NODE', 'node')
HELPER = str(EXP / 'rank15-expansion' / 'espeak_wasm.mjs')
FFMPEG = '/usr/local/bin/ffmpeg'
R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
R8_GEN2 = str(EXP / 'rank15-round8' / 'work' / 'r8_gen2.sqlite')
SEED = 20261228
FRAME = 320
SR = 16000
SENT = AT.SENTENCES
VOICES = ('ko', 'ko+whisper')
RATES = ('1', '1.5', '2', '3')
SECOND_RATES = ('1.5', '2')


def sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def frame_feats(pcm):
    """20 ms frame RMS (linear) and zero-crossing rate (cheap wind guard)."""
    x = pcm.astype(np.float64) / 32768.0
    n = len(x) // FRAME
    fr = x[: n * FRAME].reshape(n, FRAME)
    rms = np.sqrt((fr ** 2).mean(axis=1))
    zcr = (np.diff(np.signbit(fr).astype(np.int8), axis=1) != 0).sum(axis=1) / float(FRAME - 1) \
        if n else np.zeros(0)
    d = np.diff(fr, axis=1) if n else np.zeros((0, FRAME - 1))
    hf = (d ** 2).mean(axis=1) / ((fr ** 2).mean(axis=1) + 1e-12) if n else np.zeros(0)
    return rms, zcr, hf


def active_sec(pcm):
    voiced, _ = AT._energy_vad(pcm)
    return float(voiced.sum()) * FRAME / SR


def true_rate(text, pcm):
    a = active_sec(pcm)
    return AT.syll_count(text) / a if a > 0 else None


def run_theta(pcm, smooth_period=True, **kw):
    rms, zcr, hf = frame_feats(pcm)
    det = TH.ThetaPLLBezier(smooth_period=smooth_period, **kw)
    t = time.perf_counter()
    out = [det.step(float(r), float(z), float(h)) for r, z, h in zip(rms, zcr, hf)]
    ms = (time.perf_counter() - t) * 1000.0
    bs = [i - 1 for i, o in enumerate(out) if o[0]]  # confirmed peak frame
    return det, out, bs, ms, rms, zcr


def boundary_rate(bs, frame_ms=20.0):
    if len(bs) < 2:
        return None
    return (len(bs) - 1) / ((bs[-1] - bs[0]) * frame_ms / 1000.0)


def mape(pairs):
    pairs = [(x, t) for x, t in pairs if x is not None and t is not None
             and math.isfinite(x) and math.isfinite(t)]
    if not pairs:
        return None
    return round(statistics.fmean(abs(x / t - 1.0) for x, t in pairs), 3)


# ---------------------------------------------------------------------------
# sample store for pool ingestion
# ---------------------------------------------------------------------------
def samples_db():
    WORK.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(str(WORK / 'rhythm_samples.sqlite'), timeout=30)
    c.execute('PRAGMA journal_mode=WAL')
    c.execute('''CREATE TABLE IF NOT EXISTS samples(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        kind TEXT, label TEXT, codepoint INTEGER, mode TEXT, noise TEXT,
        speed TEXT, stretch_kind TEXT, tags TEXT, pcm_z BLOB,
        pcm_sha256 TEXT, samples INTEGER, extra TEXT)''')
    c.commit()
    return c


def store_sample(c, kind, label, codepoint, mode, noise, speed, stretch_kind, tags, pcm, extra):
    raw = pcm.astype('<i2').tobytes()
    c.execute('INSERT INTO samples(kind,label,codepoint,mode,noise,speed,stretch_kind,tags,pcm_z,'
              'pcm_sha256,samples,extra) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)',
              (kind, label, codepoint, mode, noise, speed, stretch_kind,
               json.dumps(tags, ensure_ascii=False), zlib.compress(raw, 6), sha256(raw),
               len(pcm), json.dumps(extra, ensure_ascii=False)))


# ---------------------------------------------------------------------------
# 1) constant-rate panel  (MAPE, boundary count, latency source)
# ---------------------------------------------------------------------------
def bench_constant(synth, store):
    rows = []
    clips = {}
    for voice in VOICES:
        for sent in ('A', 'B', 'C', 'D'):
            for rate in RATES:
                pcm = synth.pcm(voice, SENT[sent], rate)
                clips[(voice, sent, rate)] = pcm
                truth = true_rate(SENT[sent], pcm)
                wb = AT.wordbeat_rate(pcm)
                t0 = time.perf_counter()
                ra = AT.rhythm_analyze(pcm)
                ra_ms = (time.perf_counter() - t0) * 1000.0
                det, out, bs, th_ms, rms, zcr = run_theta(pcm)
                det_fx, out_fx, bs_fx, _, _, _ = run_theta(pcm, smooth_period=False)
                det_w, out_w, bs_w, _, _, _ = run_theta(pcm, f_max_hz=16.0, refractory_ms=60.0)
                r_b = boundary_rate(bs)
                r_int_pll = 50.0 / det.t_ema_frames  # EMA boundary-interval period
                row = {
                    'voice': voice, 'sentence': sent, 'rate': rate,
                    'syllables': AT.syll_count(SENT[sent]),
                    'active_sec': round(active_sec(pcm), 3),
                    'duration_sec': round(len(pcm) / SR, 3),
                    'true_rate_sps': round(truth, 3),
                    'wordbeat': {**wb, 'rate_sps': round(wb['rate_sps'], 3) if wb['rate_sps'] else None},
                    'pr1454': {'valid': bool(ra.get('valid')), 'rate_sps': ra.get('rate_sps'),
                               'method': ra.get('method'), 'ms': round(ra_ms, 2)},
                    'theta_pll': {
                        'boundaries': len(bs), 'rate_interval': round(r_b, 3) if r_b else None,
                        'rate_pll_ema': round(r_int_pll, 3), 'rate_pll_out': round(out[-1][1], 3),
                        'gate_fraction': round(float(np.mean([o[3] for o in out])), 3),
                        'locked': bool(out[-1][5]), 'ms': round(th_ms, 2),
                    },
                    'theta_pll_fixed': {
                        'boundaries': len(bs_fx), 'rate_interval': round(boundary_rate(bs_fx), 3)
                        if boundary_rate(bs_fx) else None,
                        'rate_pll_out': round(out_fx[-1][1], 3),
                    },
                    'theta_wide_diag': {
                        'boundaries': len(bs_w),
                        'rate_interval': round(boundary_rate(bs_w), 3) if boundary_rate(bs_w) else None,
                        'note': 'DIAGNOSTIC ONLY f 2..16 Hz, refractory 60 ms (not the brief config)',
                    },
                }
                rows.append(row)
                # store clean constant-rate clip for the pool (once per (voice,sent,rate))
                store('const_rate', SENT[sent], None,
                      'normal' if voice == 'ko' else 'whisper', 'clean', rate,
                      'atempo' if rate != '1' else 'none',
                      ['무노이즈', 'rhythm-stress', 'sentence', f'rate:{rate}'],
                      pcm, {'voice': voice, 'sentence': sent, 'rate': rate,
                            'syllables': AT.syll_count(SENT[sent])})

    summary = {}
    for voice in VOICES:
        for rate in RATES:
            rr = [r for r in rows if r['voice'] == voice and r['rate'] == rate]
            def _m(field):
                return mape([(r[field], r['true_rate_sps']) for r in rr if r[field] is not None])
            summary[f'{voice}|{rate}x'] = {
                'n': len(rr),
                'wordbeat_valid': sum(1 for r in rr if r['wordbeat']['rate_sps'] is not None),
                'wordbeat_MAPE': mape([(r['wordbeat']['rate_sps'], r['true_rate_sps']) for r in rr
                                       if r['wordbeat']['rate_sps'] is not None]),
                'pr1454_valid': sum(1 for r in rr if r['pr1454']['valid'] and r['pr1454']['rate_sps']),
                'pr1454_MAPE': mape([(r['pr1454']['rate_sps'], r['true_rate_sps']) for r in rr
                                     if r['pr1454']['valid'] and r['pr1454']['rate_sps']]),
                'theta_valid': sum(1 for r in rr if r['theta_pll']['rate_interval'] is not None),
                'theta_interval_MAPE': mape([(r['theta_pll']['rate_interval'], r['true_rate_sps'])
                                             for r in rr if r['theta_pll']['rate_interval'] is not None]),
                'theta_pll_ema_MAPE': mape([(r['theta_pll']['rate_pll_ema'], r['true_rate_sps'])
                                            for r in rr]),
                'theta_pll_out_MAPE': mape([(r['theta_pll']['rate_pll_out'], r['true_rate_sps'])
                                            for r in rr]),
                'theta_boundaries': [r['theta_pll']['boundaries'] for r in rr],
                'theta_fixed_out_MAPE': mape([(r['theta_pll_fixed']['rate_pll_out'], r['true_rate_sps'])
                                              for r in rr]),
                'theta_wide_interval_MAPE': mape([(r['theta_wide_diag']['rate_interval'], r['true_rate_sps'])
                                                  for r in rr if r['theta_wide_diag']['rate_interval'] is not None]),
                'theta_wide_valid': sum(1 for r in rr if r['theta_wide_diag']['rate_interval'] is not None),
            }
    return rows, summary, clips


# ---------------------------------------------------------------------------
# 2) non-uniform speed-change stream (slow -> fast -> stop -> resume)
# ---------------------------------------------------------------------------
def make_stream(clips, voice, sent, second, pause_ms=1000):
    a = clips[(voice, sent, '1')]
    b = clips[(voice, sent, second)]
    pause = np.zeros(int(pause_ms * SR / 1000), dtype=np.int16)
    seg1 = np.tile(a, 2)
    seg2 = np.tile(b, 3)
    seg3 = np.tile(a, 2)
    pcm = np.concatenate([seg1, seg2, pause, seg3])
    f1 = len(seg1) // FRAME
    f2 = (len(seg1) + len(seg2)) // FRAME
    f3 = (len(seg1) + len(seg2) + len(pause)) // FRAME
    return pcm, f1, f2, f3


def _settle(series, start, target, tol=0.15, need=3):
    """first frame index >= start where |rate/target-1|<=tol for `need` frames."""
    n = len(series)
    for i in range(start, n - need + 1):
        ok = True
        for j in range(i, i + need):
            v = series[j]
            if v is None or abs(v / target - 1.0) > tol:
                ok = False
                break
        if ok:
            return i - start
    return None


def _max_step(series, a=0, b=None):
    b = len(series) if b is None else b
    mx = 0.0
    for i in range(max(1, a), b):
        if series[i] is not None and series[i - 1] is not None:
            d = abs(series[i] - series[i - 1])
            if d > mx:
                mx = d
    return mx


def bench_varwarp(clips, store):
    rows = []
    for voice in VOICES:
        for sent in ('B', 'D'):
            for second in SECOND_RATES:
                a = clips[(voice, sent, '1')]
                b = clips[(voice, sent, second)]
                tr1 = true_rate(SENT[sent], a)
                tr2 = true_rate(SENT[sent], b)
                pcm, f1, f2, f3 = make_stream(clips, voice, sent, second)
                # theta-PLL smooth vs fixed
                res = {}
                for name, smooth in (('theta_smooth', True), ('theta_fixed', False)):
                    det, out, bs, _, rms, zcr = run_theta(pcm, smooth_period=smooth)
                    series = [o[1] for o in out]
                    pause_ghost = sum(1 for f in bs if f2 <= f < f3)
                    fast_b = [f for f in bs if f1 + 10 <= f < f2]
                    d = np.diff(fast_b) * 0.02
                    jitter = float(np.mean(np.abs(d - 1.0 / tr2)) / (1.0 / tr2)) if len(d) else None
                    cv = float(np.std(d) / np.mean(d)) if len(d) > 1 else None
                    # rate-change settling: fast target only reachable when <= 8 Hz clamp
                    reachable = tr2 <= 8.0
                    res[name] = {
                        'boundaries': len(bs), 'pause_ghost': pause_ghost,
                        'fast_jitter_rel': round(jitter, 3) if jitter is not None else None,
                        'fast_interval_cv': round(cv, 3) if cv is not None else None,
                        'settle_fast_s': round(_settle(series, f1, tr2) * 0.02, 2)
                        if reachable and _settle(series, f1, tr2) is not None else None,
                        'settle_resume_s': round(_settle(series, f3, tr1) * 0.02, 2)
                        if _settle(series, f3, tr1) is not None else None,
                        'max_step_hz': round(_max_step(series), 3),
                        'max_step_near_splice_hz': round(_max_step(series, max(0, f1 - 10), f1 + 40), 3),
                        'rate_at_fast': round(statistics.median(series[f1 + 20:f2]), 3) if f2 > f1 + 20 else None,
                        'rate_at_resume': round(statistics.median(series[f3 + 20:f3 + 60]), 3)
                        if len(series) > f3 + 60 else None,
                        'fast_rate_reachable_under_8Hz': bool(reachable),
                    }
                # WordBeat baseline over the same stream
                voiced, _ = AT._energy_vad(pcm)
                x = pcm.astype(np.int32)
                wb = AT.WordBeatPort()
                wb_rate_series = []
                wb_cues = []
                for i in range(len(pcm) // FRAME):
                    fr = x[i * FRAME:(i + 1) * FRAME].tolist()
                    if wb.observe(fr, bool(voiced[i])):
                        wb_cues.append(i)
                    est = wb.estimated_syllable_frames
                    wb_rate_series.append((50.0 / est) if est else None)
                pause_cues = sum(1 for c in wb_cues if f2 <= c < f3)
                fast_cues = [c for c in wb_cues if f1 + 10 <= c < f2]
                dc = np.diff(fast_cues) * 0.02
                wb_res = {
                    'cues': len(wb_cues), 'pause_ghost': pause_cues,
                    'fast_jitter_rel': round(float(np.mean(np.abs(dc - 1.0 / tr2)) / (1.0 / tr2)), 3)
                    if len(dc) else None,
                    'fast_cue_count': len(fast_cues),
                    'settle_fast_s': round(_settle(wb_rate_series, f1, tr2) * 0.02, 2)
                    if tr2 <= 10.0 and _settle(wb_rate_series, f1, tr2) is not None else None,
                    'settle_resume_s': round(_settle(wb_rate_series, f3, tr1) * 0.02, 2)
                    if _settle(wb_rate_series, f3, tr1) is not None else None,
                    'rate_end': wb_rate_series[-1],
                }
                # PR #1454 sliding-window improved estimator (2 s window, 0.25 s hop)
                W = 2.0
                hop = 0.25
                win_centers = []
                win_rates = []
                win_valid = []
                for st in range(0, int((len(pcm) / SR - W) * SR), int(hop * SR)):
                    ra = AT.rhythm_analyze(pcm[st:st + int(W * SR)])
                    c = st / SR + W / 2.0
                    win_centers.append(c)
                    win_valid.append(bool(ra.get('valid')))
                    win_rates.append(ra.get('rate_sps') if ra.get('valid') and ra.get('rate_sps') else None)
                pause_windows = [i for i, c in enumerate(win_centers) if (f2 * 0.02) <= c <= (f3 * 0.02)]
                pr_res = {
                    'pause_windows': len(pause_windows),
                    'pause_valid_ghost_windows': sum(1 for i in pause_windows if win_valid[i]),
                    'rates_series': [round(v, 2) if v else None for v in win_rates],
                    'centers': [round(c, 2) for c in win_centers],
                    'splice_fast_s': round(f1 * 0.02, 2), 'pause_s': round(f2 * 0.02, 2),
                    'resume_s': round(f3 * 0.02, 2),
                }
                # settle from window series
                def _settle_win(t_cut, target):
                    for i, c in enumerate(win_centers):
                        if c < t_cut:
                            continue
                        if all(win_rates[j] is not None and abs(win_rates[j] / target - 1) <= 0.15
                               for j in range(i, min(i + 3, len(win_rates)))):
                            return round(c - t_cut, 2)
                    return None
                pr_res['settle_fast_s'] = _settle_win(f1 * 0.02, tr2) if tr2 <= 8.0 else None
                pr_res['settle_resume_s'] = _settle_win(f3 * 0.02, tr1)
                rows.append({
                    'voice': voice, 'sentence': sent, 'second_rate': second,
                    'true_slow_sps': round(tr1, 3), 'true_fast_sps': round(tr2, 3),
                    'cuts_frames': [f1, f2, f3], 'duration_sec': round(len(pcm) / SR, 2),
                    **{k: res[k] for k in ('theta_smooth', 'theta_fixed')},
                    'wordbeat': wb_res, 'pr1454': pr_res,
                })
                store('varwarp_stream', SENT[sent], None,
                      'normal' if voice == 'ko' else 'whisper', 'clean', 'warp',
                      f'warp:1to{second}+stop+resume',
                      ['무노이즈', 'rhythm-varwarp', 'sentence'],
                      pcm, {'voice': voice, 'sentence': sent, 'second_rate': second,
                            'cuts_frames': [f1, f2, f3]})
    return rows


# ---------------------------------------------------------------------------
# 3) ghost syllables: silence / pause / white / wind (+ extras)
# ---------------------------------------------------------------------------
def bench_ghost(clips, varwarp_rows):
    out = {}
    # pure noise / silence 3 s, 3 seeds, scaled 0.3 like PR #1454
    cats = ('silence', 'white', 'wind', 'pink', 'hum', 'impulse')
    for kind in cats:
        clips_res = []
        for seed in (7, 17, 27):
            is_sil = kind == 'silence'
            if is_sil:
                pcm = np.zeros(3 * SR, dtype=np.int16)
            else:
                nz = AT.make_noise(kind, 3 * SR, np.random.RandomState(AT.SEED + seed)).astype(np.float64)
                nz = nz / (np.abs(nz).max() + 1e-9) * 0.3
                pcm = AT.to_pcm(nz)
            det, o, bs, _, rms, zcr = run_theta(pcm)
            wb = AT.wordbeat_rate(pcm)
            ra = AT.rhythm_analyze(pcm)
            clips_res.append({
                'seed': seed, 'theta_boundaries': len(bs), 'theta_gate_frac': round(float(np.mean([x[3] for x in o])), 3),
                'theta_rate_end': round(o[-1][1], 2),
                'wordbeat_cues': wb['cues'], 'wordbeat_rate': round(wb['rate_sps'], 2) if wb['rate_sps'] else None,
                'pr1454_valid': bool(ra.get('valid')),
                'pr1454_rate': ra.get('rate_sps') if ra.get('valid') else None,
            })
        out[kind] = {
            'n_clips': len(clips_res),
            'theta_ghost_total': sum(c['theta_boundaries'] for c in clips_res),
            'theta_ghost_clips': sum(1 for c in clips_res if c['theta_boundaries'] > 0),
            'wordbeat_ghost_clips': sum(1 for c in clips_res if c['wordbeat_rate'] is not None),
            'wordbeat_cues_total': sum(c['wordbeat_cues'] for c in clips_res),
            'wordbeat_rates': [c['wordbeat_rate'] for c in clips_res],
            'pr1454_valid_clips': sum(1 for c in clips_res if c['pr1454_valid']),
            'pr1454_rates': [c['pr1454_rate'] for c in clips_res],
            'per_clip': clips_res,
        }
    # speech pause region ghosts counted inside varwarp streams (pause 1.0 s, 8 streams)
    pause_pcm = np.zeros(1 * SR, dtype=np.int16)
    ra_pause = AT.rhythm_analyze(pause_pcm)
    out['speech_pause'] = {
        'n_pause_segments': len(varwarp_rows),
        'theta_smooth_ghost': sum(r['theta_smooth']['pause_ghost'] for r in varwarp_rows),
        'theta_fixed_ghost': sum(r['theta_fixed']['pause_ghost'] for r in varwarp_rows),
        'wordbeat_ghost': sum(r['wordbeat']['pause_ghost'] for r in varwarp_rows),
        'pr1454_valid_on_1s_pause_clip': bool(ra_pause.get('valid')),
        'pr1454_note': 'PR1454 has no boundary output; its 2 s sliding windows centred in a 1 s pause overlap speech, so only the pure 1 s pause clip is the ghost check',
    }
    return out


# ---------------------------------------------------------------------------
# 4) sudden impact panel
# ---------------------------------------------------------------------------
def make_impact_clip(rng, kind, dur=1.2):
    n = int(dur * SR)
    x = np.zeros(n, dtype=np.float64)
    pos = int(rng.uniform(0.15, 0.9) * SR)
    if kind == 'click1':
        x[pos:pos + FRAME] = rng.normal(0, 0.5, FRAME)
    elif kind == 'click2':
        x[pos:pos + 2 * FRAME] = rng.normal(0, 0.5, 2 * FRAME)
    elif kind == 'clap60':
        L = int(0.06 * SR)
        t = np.arange(L) / SR
        x[pos:pos + L] = rng.normal(0, 0.5, L) * np.exp(-t / 0.012)
    elif kind == 'clap120':
        L = int(0.12 * SR)
        t = np.arange(L) / SR
        x[pos:pos + L] = rng.normal(0, 0.5, L) * np.exp(-t / 0.025)
    pcm = (np.clip(x, -1, 1) * 32767).astype(np.int16)
    return pcm, pos


def trajectory_from_pcm(pcm, thr=0.08):
    """Extract the active burst trajectory (for module-2 continuity filter)."""
    rms, _, _ = frame_feats(pcm)
    if len(rms) == 0 or float(rms.max()) <= 0:
        return None, 0
    e = rms.tolist()
    mx = max(e)
    idx = [i for i, v in enumerate(e) if v > thr * mx]
    if len(idx) < 1:
        return None, 0
    y = BZ.normalize_energy(e[idx[0]:idx[-1] + 1])
    dur = (idx[-1] - idx[0] + 1) * 20
    return y, dur


def eval_continuity(pcm):
    y, dur = trajectory_from_pcm(pcm)
    if y is None:
        return {'score': None, 'dur_ms': dur, 'is_impact': False}
    fit = BZ.fit_bezier2d(y)
    tm = BZ.tangent_metrics(fit)
    poly = BZ.polyline_tangent_metrics(y)
    score, comp = BZ.impact_score(fit, tm, poly, dur)
    return {'score': round(score, 3), 'flagged': score >= 0.5, 'dur_ms': dur,
            'max_turn_deg': round(poly['max_turn_deg'], 2),
            'fit_rmse': round(fit['rmse'], 3),
            'components': {k: (round(v, 3) if isinstance(v, float) else v) for k, v in comp.items()}}


def bench_impact(synth, clips):
    out = {}
    # 4a) isolated impacts in 1.2 s silence, 40 per kind (cal 20 + test 20)
    kinds = ('click1', 'click2', 'clap60', 'clap120')
    per = {}
    for kind in kinds:
        rng = np.random.RandomState(SEED + 400 + kinds.index(kind))
        cal = []
        test_res = []
        for i in range(40):
            pcm, pos = make_impact_clip(rng, kind)
            det, o, bs, _, rms, zcr = run_theta(pcm)
            wb = AT.wordbeat_rate(pcm)
            cont = eval_continuity(pcm)
            rec = {'theta_boundaries': len(bs), 'theta_gate_frac': round(float(np.mean([x[3] for x in o])), 3),
                   'wordbeat_cues': wb['cues'], 'wordbeat_rate': round(wb['rate_sps'], 2) if wb['rate_sps'] else None,
                   'pr1454_valid': bool(AT.rhythm_analyze(pcm).get('valid')),
                   'continuity': cont}
            if i < 20:
                cal.append(rec)
            else:
                test_res.append(rec)
        per[kind] = {
            'n_test': len(test_res),
            'theta_ghost_clips': sum(1 for r in test_res if r['theta_boundaries'] > 0),
            'theta_ghost_events': sum(r['theta_boundaries'] for r in test_res),
            'wordbeat_ghost_clips': sum(1 for r in test_res if r['wordbeat_rate'] is not None),
            'pr1454_valid_clips': sum(1 for r in test_res if r['pr1454_valid']),
            'continuity_flagged': sum(1 for r in test_res if r['continuity'].get('flagged')),
            'continuity_flagged_cal': sum(1 for r in cal if r['continuity'].get('flagged')),
            'dur_ms': [r['continuity']['dur_ms'] for r in test_res],
        }
    out['isolated'] = per
    # 4b) impulse train noise (AT make_noise impulse) 3 seeds
    imp_train = []
    for seed in (7, 17, 27):
        nz = AT.make_noise('impulse', 3 * SR, np.random.RandomState(AT.SEED + seed)).astype(np.float64)
        nz = nz / (np.abs(nz).max() + 1e-9) * 0.3
        pcm = AT.to_pcm(nz)
        det, o, bs, _, rms, zcr = run_theta(pcm)
        wb = AT.wordbeat_rate(pcm)
        ra = AT.rhythm_analyze(pcm)
        imp_train.append({'seed': seed, 'theta_boundaries': len(bs),
                          'theta_gate_frac': round(float(np.mean([x[3] for x in o])), 3),
                          'wordbeat_cues': wb['cues'], 'wordbeat_rate': round(wb['rate_sps'], 2) if wb['rate_sps'] else None,
                          'pr1454_valid': bool(ra.get('valid'))})
    out['impulse_train'] = imp_train
    # 4c) impacts inserted mid-speech: A-D x rate 1/1.5 ko, 3 impacts each
    mixed = []
    rng = np.random.RandomState(SEED + 900)
    for sent in ('A', 'B', 'C', 'D'):
        for rate in ('1', '1.5'):
            clean = clips[('ko', sent, rate)]
            det0, o0, bs0, _, _, _ = run_theta(clean)
            tr = true_rate(SENT[sent], clean)
            r0 = boundary_rate(bs0)
            x = clean.astype(np.float64) / 32768.0
            positions = sorted(rng.uniform(0.15, 0.85, 3) * len(x) / SR)
            for p in positions:
                pos = int(p * SR)
                if rng.rand() < 0.5:
                    x[pos:pos + FRAME] += rng.normal(0, 0.35, FRAME)
                else:
                    L = int(0.06 * SR)
                    t = np.arange(L) / SR
                    x[pos:pos + L] += rng.normal(0, 0.35, L) * np.exp(-t / 0.012)
            mixed_pcm = (np.clip(x, -1, 1) * 32767).astype(np.int16)
            det1, o1, bs1, _, _, _ = run_theta(mixed_pcm)
            extra = [f for f in bs1 if all(abs(f - b) > 4 for b in bs0)]
            impact_induced = sum(1 for f in extra if any(abs(f * 0.02 - p) <= 0.08 for p in positions))
            r1 = boundary_rate(bs1)
            wb0 = AT.wordbeat_rate(clean)
            wb1 = AT.wordbeat_rate(mixed_pcm)
            mixed.append({
                'sentence': sent, 'rate': rate, 'true_rate': round(tr, 3),
                'theta_boundaries_clean': len(bs0), 'theta_boundaries_mixed': len(bs1),
                'theta_extra_boundaries_unmatched': len(extra),
                'theta_impact_induced_boundaries': impact_induced,
                'theta_rate_clean': round(r0, 3) if r0 else None,
                'theta_rate_mixed': round(r1, 3) if r1 else None,
                'wordbeat_rate_clean': round(wb0['rate_sps'], 2) if wb0['rate_sps'] else None,
                'wordbeat_rate_mixed': round(wb1['rate_sps'], 2) if wb1['rate_sps'] else None,
            })
            store_impact = mixed_pcm
            if _IMPACT_STORE is not None:
                _IMPACT_STORE('impact_mixed', SENT[sent], None, 'normal', 'noisy', rate,
                              'impact-mixed', ['잡음포함', 'noise:impulse', 'rhythm-impact', 'sentence'],
                              store_impact,
                              {'sentence': sent, 'rate': rate, 'impact_positions_s': [round(p, 2) for p in positions]})
    out['speech_with_impacts'] = mixed
    return out


def store_dummy(*a, **k):
    pass


_IMPACT_STORE = None


# ---------------------------------------------------------------------------
# 5) module-2 gallery: Bezier 4-CP L2 prefilter vs flat resampled L2 baseline
# ---------------------------------------------------------------------------
def env_from_pcm(pcm, trim=True, thr=0.08):
    rms, _, _ = frame_feats(pcm)
    if len(rms) < 3:
        return []
    e = rms.tolist()
    if trim:
        mx = max(e)
        idx = [i for i, v in enumerate(e) if v > thr * mx]
        if len(idx) >= 2:
            e = e[idx[0]:idx[-1] + 1]
    return e


def sigs_of(pcm):
    e = env_from_pcm(pcm)
    y = BZ.normalize_energy(e)
    fit = BZ.fit_bezier2d(y)
    ctrl = BZ.bezier_signature(fit)
    samp = [BZ.bezier_energy(fit['cps'], i / 15.0) for i in range(16)]
    return {'ctrl': ctrl, 'bez16': samp, 'flat16': BZ.resample_n(y, 16),
            'flat8': BZ.resample_n(y, 8), 'rmse': fit['rmse'], 'fit': fit, 'y': y}


def _rank_pos(gallery, query, cp):
    # count gallery vectors strictly closer than (or equal-and-earlier than) the true label's best
    # the gallery has one row per label (normal mode); find its index
    gi = _label_index[cp]
    dq = BZ.l2_sq(gallery[gi], query)
    pos = 0
    for i, v in enumerate(gallery):
        d = BZ.l2_sq(v, query)
        if d < dq or (d == dq and i < gi):
            pos += 1
    return pos


_label_index = {}


def bench_prefilter(store):
    c = sqlite3.connect(f'file:{R8_BASE}?mode=ro', uri=True)
    base = {}
    for cp, mode, z in c.execute("SELECT codepoint, mode, pcm_z FROM base WHERE speed=160"):
        base[(cp, mode)] = np.frombuffer(zlib.decompress(z), dtype='<i2')
    c.close()
    labels = sorted({cp for (cp, m) in base if m == 'normal'})
    _label_index.clear()
    _label_index.update({cp: i for i, cp in enumerate(labels)})
    t0 = time.perf_counter()
    gal = {k: [] for k in ('ctrl', 'bez16', 'flat16', 'flat8')}
    for cp in labels:
        s = sigs_of(base[(cp, 'normal')])
        for k in gal:
            gal[k].append(s[k])
    gallery_build_s = time.perf_counter() - t0
    rng = random.Random(SEED)
    qlabels = rng.sample(labels, 200)

    # gen2 (other speaking rates, independent eSpeak realisation)
    c2 = sqlite3.connect(f'file:{R8_GEN2}?mode=ro', uri=True)
    gen2 = {}
    try:
        for cp, mode, speed, z in c2.execute("SELECT codepoint, mode, speed, pcm_z FROM obs"):
            gen2[(cp, mode, speed)] = np.frombuffer(zlib.decompress(z), dtype='<i2')
    except Exception:
        gen2 = {}
    c2.close()

    def tscale(pcm, f):
        x = pcm.astype(np.float32)
        n = len(x)
        newn = int(n / f)
        old = np.linspace(0, n - 1, newn)
        i0 = old.astype(int)
        i1 = np.minimum(i0 + 1, n - 1)
        w = old - i0
        return (x[i0] * (1 - w) + x[i1] * w).astype(np.int16)

    rng_noise = np.random.RandomState(SEED)
    conditions = {
        'timescale_1.5x': lambda cp: tscale(base[(cp, 'normal')], 1.5),
        'white_10dB': lambda cp: AT.to_pcm(AT.mix_snr(base[(cp, 'normal')],
                                                      AT.make_noise('white', len(base[(cp, 'normal')]),
                                                                    np.random.RandomState(cp)),
                                                      10.0, rng_noise)[0]),
        'whisper_1x': lambda cp: base.get((cp, 'whisper')),
        'gen2_120wpm': lambda cp: gen2.get((cp, 'normal', '120')),
        'gen2_200wpm': lambda cp: gen2.get((cp, 'normal', '200')),
    }
    ks = (16, 32, 64, 128, 256)
    cond_out = {}
    for cond, get_pcm in conditions.items():
        res = {k: {K: 0 for K in ks} for k in gal}
        rmse_list = []
        n = 0
        for cp in qlabels:
            pcm = get_pcm(cp)
            if pcm is None or len(pcm) < 3 * FRAME:
                continue
            s = sigs_of(pcm)
            rmse_list.append(s['rmse'])
            n += 1
            for k in gal:
                pos = _rank_pos(gal[k], s[k], cp)
                for K in ks:
                    if pos < K:
                        res[k][K] += 1
        cond_out[cond] = {
            'n_queries': n,
            'fit_rmse_median': round(float(np.median(rmse_list)), 3) if rmse_list else None,
            'recall': {k: {str(K): round(res[k][K] / max(1, n), 3) for K in ks} for k in gal},
        }
        print('prefilter', cond, 'n', n, flush=True)
    # store a 200-query subset of timescale + white10dB mixes for pool ingestion
    rng2 = np.random.RandomState(SEED)
    for cp in qlabels:
        pm = base[(cp, 'normal')]
        ts = tscale(pm, 1.5)
        store('prefilter_timescale', chr(cp), cp, 'normal', 'clean', '1.5',
              'rhythm-timeresample', ['무노이즈', 'rhythm-prefilter', 'syllable'], ts,
              {'codepoint': cp, 'condition': 'timescale_1.5x'})
        nz = AT.make_noise('white', len(pm), np.random.RandomState(cp))
        mix, _ = AT.mix_snr(pm, nz, 10.0, rng2)
        store('prefilter_noisy', chr(cp), cp, 'normal', 'noisy', '1',
              'noise:white10dB', ['잡음포함', 'noise:white', 'snr:10dB', 'rhythm-prefilter', 'syllable'],
              AT.to_pcm(mix), {'codepoint': cp, 'condition': 'white_10dB', 'snr': 10.0})
    N = len(labels)
    return {
        'gallery_labels': N, 'query_labels': len(qlabels), 'ks': list(ks),
        'candidate_reduction': {str(K): round(1.0 - K / N, 4) for K in ks},
        'candidate_fraction': {str(K): round(K / N, 4) for K in ks},
        'gallery_build_sec': round(gallery_build_s, 2),
        'conditions': cond_out,
        'note': 'gallery = 3,256 normal 1x isolated-syllable energy Bezier signatures (r8_base.sqlite); '
                'queries = 200 labels sampled with seed 20261228; timescale = linear resample (not atempo); '
                'gen2 = independent eSpeak realisation at 120/200 wpm.',
    }


# ---------------------------------------------------------------------------
# trajectory continuity filter stats on speech vs wind vs impacts (module 2)
# ---------------------------------------------------------------------------
def bench_continuity_panel(synth):
    per = {'speech_syllable': [], 'speech_segment': [], 'wind': [], 'impact': []}
    c = sqlite3.connect(f'file:{R8_BASE}?mode=ro', uri=True)
    rows = c.execute("SELECT codepoint, pcm_z FROM base WHERE speed=160 AND mode='normal' ORDER BY codepoint LIMIT 400").fetchall()
    c.close()
    for cp, z in rows:
        pcm = np.frombuffer(zlib.decompress(z), dtype='<i2')
        rec = eval_continuity(pcm)
        per['speech_syllable'].append(rec)
    # sentence segments between theta-PLL boundaries
    for voice in VOICES:
        for sent in ('A', 'B', 'C', 'D'):
            for rate in ('1', '1.5'):
                pcm = synth.pcm(voice, SENT[sent], rate)
                det, o, bs, _, rms, zcr = run_theta(pcm)
                for a, b in zip(bs[:-1], bs[1:]):
                    if b - a < 2:
                        continue
                    seg = rms[a:b + 1].tolist()
                    y = BZ.normalize_energy(seg)
                    fit = BZ.fit_bezier2d(y)
                    tm = BZ.tangent_metrics(fit)
                    poly = BZ.polyline_tangent_metrics(y)
                    score, comp = BZ.impact_score(fit, tm, poly, (b - a) * 20)
                    per['speech_segment'].append({'score': round(score, 3), 'flagged': score >= 0.5,
                                                  'dur_ms': (b - a) * 20,
                                                  'max_turn_deg': round(poly['max_turn_deg'], 2),
                                                  'fit_rmse': round(fit['rmse'], 3)})
    # wind 200 ms pseudo-segments (10 frames) across 10 seeds
    for seed in range(10):
        nz = AT.make_noise('wind', 3 * SR, np.random.RandomState(seed + 100)).astype(np.float64)
        nz = nz / (np.abs(nz).max() + 1e-9) * 0.3
        pcm = AT.to_pcm(nz)
        rms, _, _ = frame_feats(pcm)
        e = rms.tolist()
        for st in range(0, len(e) - 8, 8):
            y = BZ.normalize_energy(e[st:st + 10])
            fit = BZ.fit_bezier2d(y)
            tm = BZ.tangent_metrics(fit)
            poly = BZ.polyline_tangent_metrics(y)
            score, comp = BZ.impact_score(fit, tm, poly, 200.0)
            per['wind'].append({'score': round(score, 3), 'flagged': score >= 0.5,
                                'max_turn_deg': round(poly['max_turn_deg'], 2),
                                'fit_rmse': round(fit['rmse'], 3)})
    # impacts: use the same generator (20 per kind, cal split)
    kinds = ('click1', 'click2', 'clap60', 'clap120')
    for ki, kind in enumerate(kinds):
        rng = np.random.RandomState(SEED + 400 + ki)
        for i in range(20):
            pcm, _ = make_impact_clip(rng, kind)
            per['impact'].append(eval_continuity(pcm))
    out = {}
    for group, recs in per.items():
        valid = [r for r in recs if r.get('score') is not None]
        out[group] = {
            'n': len(valid),
            'flagged': sum(1 for r in valid if r.get('flagged')),
            'flagged_rate': round(sum(1 for r in valid if r.get('flagged')) / max(1, len(valid)), 3),
            'score_p50': round(float(np.median([r['score'] for r in valid])), 3) if valid else None,
            'score_p90': round(float(np.percentile([r['score'] for r in valid], 90)), 3) if valid else None,
            'max_turn_deg_p50': round(float(np.median([r.get('max_turn_deg', 0) for r in valid])), 2) if valid else None,
            'max_turn_deg_p90': round(float(np.percentile([r.get('max_turn_deg', 0) for r in valid], 90)), 2) if valid else None,
            'dur_ms_p50': round(float(np.median([r.get('dur_ms', 0) for r in valid])), 1) if valid else None,
        }
    # impact kinds individually
    out['impact_by_kind'] = {}
    idx = 0
    for ki, kind in enumerate(kinds):
        rng = np.random.RandomState(SEED + 400 + ki)
        sub = per['impact'][idx:idx + 20]
        idx += 20
        out['impact_by_kind'][kind] = {
            'n': len(sub), 'flagged_rate': round(sum(1 for r in sub if r.get('flagged')) / max(1, len(sub)), 3),
            'dur_ms_p50': round(float(np.median([r.get('dur_ms', 0) for r in sub])), 1) if sub else None,
        }
    return out


# ---------------------------------------------------------------------------
# 6) host latency (µs per frame / per call, CPython host, NOT phone)
# ---------------------------------------------------------------------------
def bench_latency(clips):
    # theta-PLL step
    steps_ns = []
    total_frames = 0
    for voice, sent, rate in list(clips.keys()):
        pass
    for key, pcm in clips.items():
        rms, zcr, hf = frame_feats(pcm)
        det = TH.ThetaPLLBezier()
        # warm
        for r, z, h in zip(rms[:20], zcr[:20], hf[:20]):
            det.step(float(r), float(z), float(h))
        det = TH.ThetaPLLBezier()
        for r, z, h in zip(rms, zcr, hf):
            t = time.perf_counter_ns()
            det.step(float(r), float(z), float(h))
            steps_ns.append(time.perf_counter_ns() - t)
        total_frames += len(rms)
    steps_ns.sort()
    def pct(ns, q):
        return round(ns[min(len(ns) - 1, int(q * len(ns)))] / 1000.0, 2)
    # WordBeatPort observe (prebuilt frame lists)
    wb_ns = []
    for key, pcm in list(clips.items())[:8]:
        x = pcm.astype(np.int32)
        n = len(x) // FRAME
        frames = [x[i * FRAME:(i + 1) * FRAME].tolist() for i in range(n)]
        voiced, _ = AT._energy_vad(pcm)
        wb = AT.WordBeatPort()
        for i in range(n):
            t = time.perf_counter_ns()
            wb.observe(frames[i], bool(voiced[i]))
            wb_ns.append(time.perf_counter_ns() - t)
    wb_ns.sort()
    # numpy front-end rms+zcr per 20ms frame
    fe_ns = []
    for key, pcm in list(clips.items())[:8]:
        t = time.perf_counter_ns()
        frame_feats(pcm)
        dt = time.perf_counter_ns() - t
        n = len(pcm) // FRAME
        fe_ns.append(dt / max(1, n))
    # Bezier 2D fit + tangent + polyline per syllable
    c = sqlite3.connect(f'file:{R8_BASE}?mode=ro', uri=True)
    rows = c.execute("SELECT pcm_z FROM base WHERE speed=160 AND mode='normal' LIMIT 200").fetchall()
    c.close()
    trs = []
    for (z,) in rows:
        pcm = np.frombuffer(zlib.decompress(z), dtype='<i2')
        y = BZ.normalize_energy(env_from_pcm(pcm))
        t = time.perf_counter_ns()
        fit = BZ.fit_bezier2d(y)
        tm = BZ.tangent_metrics(fit)
        poly = BZ.polyline_tangent_metrics(y)
        sc, _ = BZ.impact_score(fit, tm, poly, 300.0)
        trs.append(time.perf_counter_ns() - t)
    trs.sort()
    # L2 rank per candidate (one distance against 4-d or 16-d signature)
    g4 = [[random.random() for _ in range(4)] for _ in range(3256)]
    q4 = [0.1, 0.2, 0.3, 0.4]
    t = time.perf_counter_ns()
    for _ in range(10):
        for v in g4:
            BZ.l2_sq(v, q4)
    l2_4_ns = (time.perf_counter_ns() - t) / (10 * len(g4))
    g16 = [[random.random() for _ in range(16)] for _ in range(3256)]
    q16 = [0.1] * 16
    t = time.perf_counter_ns()
    for _ in range(5):
        for v in g16:
            BZ.l2_sq(v, q16)
    l2_16_ns = (time.perf_counter_ns() - t) / (5 * len(g16))
    return {
        'theta_step_us': {'n': len(steps_ns), 'p50': pct(steps_ns, 0.5), 'p90': pct(steps_ns, 0.9),
                          'mean': round(statistics.fmean(steps_ns) / 1000.0, 2)},
        'wordbeat_observe_us': {'n': len(wb_ns), 'p50': round(wb_ns[len(wb_ns) // 2] / 1000.0, 2),
                                'p90': round(wb_ns[int(0.9 * len(wb_ns))] / 1000.0, 2),
                                'mean': round(statistics.fmean(wb_ns) / 1000.0, 2)},
        'numpy_frontend_rms_zcr_us_per_frame': round(statistics.fmean(fe_ns) / 1000.0, 2),
        'bezier2d_fit_tangent_us': {'p50': round(trs[len(trs) // 2] / 1000.0, 2),
                                    'p90': round(trs[int(0.9 * len(trs))] / 1000.0, 2),
                                    'mean': round(statistics.fmean(trs) / 1000.0, 2)},
        'l2_distance_us_per_candidate': {'bezier4': round(l2_4_ns / 1000.0, 3),
                                         'flat16': round(l2_16_ns / 1000.0, 3)},
        'note': 'CPython 3.12 host on shared 4-core; NOT Android ART and NOT phone latency',
    }


# ---------------------------------------------------------------------------
# extra: noisy speech rate check (white/wind 10 dB) — does the rhythm survive?
# ---------------------------------------------------------------------------
def bench_noisy_speech(synth, store_fn):
    rows = []
    rng = np.random.RandomState(SEED + 55)
    for voice in VOICES:
        for sent in ('A', 'C'):
            pcm = synth.pcm(voice, SENT[sent], '1')
            tr = true_rate(SENT[sent], pcm)
            for nk in ('white', 'wind'):
                nz = AT.make_noise(nk, len(pcm), np.random.RandomState(SEED + (3 if nk == 'white' else 5)))
                mix, _ = AT.mix_snr(pcm, nz, 10.0, rng)
                mp = AT.to_pcm(mix)
                det, o, bs, _, _, _ = run_theta(mp)
                wb = AT.wordbeat_rate(mp)
                ra = AT.rhythm_analyze(mp)
                r_b = boundary_rate(bs)
                rows.append({
                    'voice': voice, 'sentence': sent, 'noise': nk, 'snr_db': 10.0,
                    'true_rate': round(tr, 3),
                    'theta_boundaries': len(bs),
                    'theta_rate_interval': round(r_b, 3) if r_b else None,
                    'theta_rate_pll': round(o[-1][1], 3),
                    'theta_gate_frac': round(float(np.mean([x[3] for x in o])), 3),
                    'wordbeat_rate': round(wb['rate_sps'], 2) if wb['rate_sps'] else None,
                    'pr1454_valid': bool(ra.get('valid')), 'pr1454_rate': ra.get('rate_sps'),
                })
                store_fn('noisy_speech', SENT[sent], None,
                         'normal' if voice == 'ko' else 'whisper', 'noisy', '1',
                         f'noise:{nk}10dB', ['잡음포함', f'noise:{nk}', 'snr:10dB', 'rhythm-stress', 'sentence'],
                         mp, {'voice': voice, 'sentence': sent, 'noise': nk, 'snr_db': 10.0})
    return rows


# ---------------------------------------------------------------------------
def main():
    t_start = time.time()
    WORK.mkdir(parents=True, exist_ok=True)
    db = samples_db()
    db.execute('DELETE FROM samples')  # regenerate our own sample cache cleanly (not the pool!)
    db.commit()

    def store_fn(*a, **k):
        store_sample(db, *a, **k)

    synth = AT.Synth(NODE, HELPER, FFMPEG)
    print('== constant-rate panel', flush=True)
    const_rows, const_summary, clips = bench_constant(synth, store_fn)
    db.commit()
    print('== varwarp streams', flush=True)
    vw_rows = bench_varwarp(clips, store_fn)
    db.commit()
    print('== ghost panel', flush=True)
    ghost = bench_ghost(clips, vw_rows)
    print('== impact panel', flush=True)
    # bench_impact uses global store hook for mixed clips
    global _IMPACT_STORE
    _IMPACT_STORE = store_fn
    impact = bench_impact(synth, clips)
    db.commit()
    print('== prefilter panel', flush=True)
    prefilter = bench_prefilter(store_fn)
    db.commit()
    print('== continuity panel', flush=True)
    continuity = bench_continuity_panel(synth)
    print('== noisy speech', flush=True)
    noisy = bench_noisy_speech(synth, store_fn)
    db.commit()
    print('== latency', flush=True)
    latency = bench_latency(clips)
    elapsed = round(time.time() - t_start, 1)

    out = {
        'schema': 'rhythm-bezier-pll-1',
        'scope': 'SYNTHETIC eSpeak-NG WASM ko/ko+whisper only; host CPython; not human speech, not phone latency',
        'seed': SEED,
        'config': {
            'theta_pll': {'frame_ms': 20, 'f_min_hz': 2.0, 'f_max_hz': 8.0, 'refractory_ms': 100,
                          'gate_on_db': 8.0, 'gate_off_db': 3.0, 'floor_win_ms': 2500, 'hang_ms': 80,
                          'relock_gap_ms': 140, 'min_gate_run_ms': 80, 'env_smooth_frames': 3,
                          'peak_ratio': 0.12, 'zcr_min': 0.030, 'hf_min': 0.014, 'kp': 0.5, 'period_ema_alpha': 0.35,
                          'bezier_span_ms': 320, 'spike_median': True},
            'bezier2d': {'control_points': 4, 'x_fixed': [0, 1 / 3, 2 / 3, 1],
                         'impact_score_threshold': 0.5, 'tan_turn_deg': 50, 'short_dur_ms': 90},
        },
        'constant_rate': {'rows': const_rows, 'summary': const_summary},
        'varwarp': {'rows': vw_rows},
        'ghost': ghost,
        'impact': impact,
        'prefilter': prefilter,
        'continuity': continuity,
        'noisy_speech': noisy,
        'latency': latency,
        'elapsed_sec': elapsed,
    }
    out_path = HERE / 'results-rhythm-bezier-pll.json'
    out_path.write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding='utf-8')
    db.execute('PRAGMA wal_checkpoint(TRUNCATE)')
    db.commit()
    db.close()
    print('wrote', out_path, 'elapsed', elapsed, 's')
    return 0


if __name__ == '__main__':
    sys.exit(main())
