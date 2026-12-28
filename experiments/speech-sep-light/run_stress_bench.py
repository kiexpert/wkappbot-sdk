#!/usr/bin/env python3
"""Run the sentence stress benchmark (SI-SDR / clean distortion / theta-PLL ghosts / latency).

Reads work/stress.sqlite (built by build_stress.py), processes every clean clip
and every mixture with baseline / A_hpss / B_fluxgate / C_combined, writes
work/outputs (processed PCMs) back to stress.sqlite and results-stress.json.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['speech-sep-light/work/stress.sqlite', 'speech-sep-light/work/stress_meta.json']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import math
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent / 'rhythm-bezier-pll'))
import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402
import theta_pll_bezier as TH  # noqa: E402

SR = 16000
FRAME = 320
METHODS = SEP.METHODS


def frame_feats(pcm):
    x = pcm.astype(np.float64) / 32768.0
    n = len(x) // FRAME
    fr = x[: n * FRAME].reshape(n, FRAME)
    rms = np.sqrt((fr ** 2).mean(axis=1))
    zcr = (np.diff(np.signbit(fr).astype(np.int8), axis=1) != 0).sum(axis=1) / float(FRAME - 1) \
        if n else np.zeros(0)
    d = np.diff(fr, axis=1) if n else np.zeros((0, FRAME - 1))
    hf = (d ** 2).mean(axis=1) / ((fr ** 2).mean(axis=1) + 1e-12) if n else np.zeros(0)
    return rms, zcr, hf


def theta_boundaries(pcm):
    rms, zcr, hf = frame_feats(pcm)
    det = TH.ThetaPLLBezier()
    out = [det.step(float(r), float(z), float(h)) for r, z, h in zip(rms, zcr, hf)]
    bs = [i - 1 for i, o in enumerate(out) if o[0]]
    gate_frac = float(np.mean([o[3] for o in out])) if out else 0.0
    return len(bs), gate_frac


def process_float(x, method):
    y = SEP.process_batch(x, method)
    return y


def main():
    conn = sqlite3.connect(str(WORK / 'stress.sqlite'))
    conn.execute('DELETE FROM outputs')
    clips = {r[0]: r for r in conn.execute('SELECT clip_id,sentence,text,voice,mode,speed,stretch_kind,syllables,samples,pcm_z FROM clips')}
    mixes = conn.execute('SELECT mix_id,clip_id,interference,snr,samples,mix_z,noise_z,scale FROM mixes').fetchall()
    print('clips', len(clips), 'mixes', len(mixes), flush=True)

    # ---------------- clean-clip distortion ----------------
    clean_dist = {}
    clean_theta = {}
    for cid, r in clips.items():
        pcm = np.frombuffer(zlib.decompress(r[9]), dtype='<i2')
        x = pcm.astype(np.float64) / 32768.0
        nb, gf = theta_boundaries(pcm)
        clean_theta[cid] = {'boundaries': nb, 'gate_frac': round(gf, 3)}
        for m in METHODS:
            if m == 'baseline':
                y = x
            else:
                y = process_float(x, m)
            sdr = IF.si_sdr(x, y)
            clean_dist.setdefault(m, []).append(sdr)

    # ---------------- mixtures ----------------
    per_mix = []
    for (mix_id, clip_id, kind, snr, samples, mix_z, noise_z, scale) in mixes:
        r = clips[clip_id]
        x = np.frombuffer(zlib.decompress(r[9]), dtype='<i2').astype(np.float64) / 32768.0
        mix = np.frombuffer(zlib.decompress(mix_z), dtype='<i2')
        xm = mix.astype(np.float64) / 32768.0
        nz = np.frombuffer(zlib.decompress(noise_z), dtype='<i2')
        entry = {'mix_id': mix_id, 'clip_id': clip_id, 'sentence': r[1], 'cond': None,
                 'mode': r[4], 'speed': r[5], 'interference': kind, 'snr': snr}
        entry['ghost_noise'] = {}
        entry['gate_noise'] = {}
        entry['theta_mix'] = {}
        entry['si_sdr'] = {}
        entry['noise_supp_db'] = {}
        xn = nz.astype(np.float64) / 32768.0
        for m in METHODS:
            if m == 'baseline':
                y = xm
                yn = xn
            else:
                y = process_float(xm, m)
                conn.execute('INSERT INTO outputs(mix_id, method, samples, pcm_z) VALUES (?,?,?,?)',
                             (mix_id, m, len(y), zlib.compress(IF.to_pcm(y).astype('<i2').tobytes(), 6)))
                yn = process_float(xn, m)
            sdr = IF.si_sdr(x, y)
            entry['si_sdr'][m] = round(sdr, 3)
            # interference suppression: residual energy outside the scaled clean speech
            alpha = float(np.dot(y, x) / (np.dot(x, x) + 1e-12))
            resid = y - alpha * x
            entry['noise_supp_db'][m] = round(10.0 * math.log10((float(np.dot(xm - x, xm - x)) + 1e-12) /
                                                                (float(np.dot(resid, resid)) + 1e-12)), 3)
            nb, gf = theta_boundaries(IF.to_pcm(yn))
            entry['ghost_noise'][m] = nb
            entry['gate_noise'][m] = round(gf, 3)
            nb2, _ = theta_boundaries(IF.to_pcm(y))
            entry['theta_mix'][m] = nb2
        per_mix.append(entry)
        conn.commit()
    print('mixes processed', len(per_mix), flush=True)

    # ---------------- aggregate ----------------
    conds = sorted({(e['cond']) for e in per_mix}) if all('cond' in e for e in per_mix) else None
    # attach cond via clip meta file
    meta = json.loads((WORK / 'stress_meta.json').read_text())
    clip_meta = meta['clip_meta']
    for e in per_mix:
        e['cond'] = clip_meta[str(e['clip_id'])]['cond']

    def agg(subset):
        out = {}
        for m in METHODS:
            vals = [e['si_sdr'][m] for e in subset]
            supp = [e['noise_supp_db'][m] for e in subset]
            out[m] = {'si_sdr_mean': round(float(np.mean(vals)), 3),
                      'si_sdr_median': round(float(np.median(vals)), 3),
                      'delta_si_sdr_mean': round(float(np.mean([v - e['si_sdr']['baseline'] for v, e in zip(vals, subset)])), 3),
                      'noise_supp_db_mean': round(float(np.mean(supp)), 3)}
        return out

    summary = {'by_all': agg(per_mix), 'by_interference': {}, 'by_snr': {}, 'by_mode': {}, 'by_cond': {}}
    for kind in IF.INTERFERENCES:
        summary['by_interference'][kind] = agg([e for e in per_mix if e['interference'] == kind])
    for snr in IF.SNRS:
        summary['by_snr'][str(snr)] = agg([e for e in per_mix if e['snr'] == snr])
    for mode in ('normal', 'whisper'):
        summary['by_mode'][mode] = agg([e for e in per_mix if e['mode'] == mode])
    for cd in sorted({e['cond'] for e in per_mix}):
        summary['by_cond'][cd] = agg([e for e in per_mix if e['cond'] == cd])
    summary['interference_x_snr'] = {}
    for kind in IF.INTERFERENCES:
        for snr in IF.SNRS:
            summary['interference_x_snr'][f'{kind}@{snr:g}dB'] = agg(
                [e for e in per_mix if e['interference'] == kind and e['snr'] == snr])
    summary['interference_x_mode'] = {}
    for kind in IF.INTERFERENCES:
        for mode in ('normal', 'whisper'):
            summary['interference_x_mode'][f'{kind}|{mode}'] = agg(
                [e for e in per_mix if e['interference'] == kind and e['mode'] == mode])

    # clean distortion table
    dist_out = {}
    for m in METHODS:
        vals = clean_dist[m]
        dist_out[m] = round(float(np.mean(vals)), 3)

    # per-clip clean SI-SDR (distortion) + theta on clean
    clean_out = {}
    for cid, r in clips.items():
        pcm = np.frombuffer(zlib.decompress(r[9]), dtype='<i2')
        x = pcm.astype(np.float64) / 32768.0
        d = {}
        for m in METHODS:
            y = x if m == 'baseline' else process_float(x, m)
            d[m] = round(IF.si_sdr(x, y), 3)
        clean_out[cid] = {'sentence': r[1], 'cond': clip_meta[str(cid)]['cond'], 'si_sdr': d,
                          'theta': clean_theta[cid]}

    # theta-PLL ghost summary
    ghost = {}
    for m in METHODS:
        ghost[m] = {
            'noise_only_boundaries_total': int(sum(e['ghost_noise'][m] for e in per_mix)),
            'noise_only_clips_with_ghost': int(sum(1 for e in per_mix if e['ghost_noise'][m] > 0)),
            'mix_boundaries_total': int(sum(e['theta_mix'][m] for e in per_mix)),
        }
    ghost_by_kind = {}
    for kind in IF.INTERFERENCES:
        sub = [e for e in per_mix if e['interference'] == kind]
        ghost_by_kind[kind] = {}
        for m in METHODS:
            ghost_by_kind[kind][m] = {
                'noise_only_boundaries': int(sum(e['ghost_noise'][m] for e in sub)),
                'clips_with_ghost': int(sum(1 for e in sub if e['ghost_noise'][m] > 0)),
                'n': len(sub),
                'mix_boundaries': int(sum(e['theta_mix'][m] for e in sub)),
            }
    ghost_by_snr = {}
    for snr in IF.SNRS:
        sub = [e for e in per_mix if e['snr'] == snr]
        ghost_by_snr[str(snr)] = {m: int(sum(e['ghost_noise'][m] for e in sub)) for m in METHODS}

    # ---------------- latency microbench ----------------
    # use a real mixed clip (ko_1x sentence A + beat 0 dB)
    mix_row = conn.execute("SELECT m.mix_z FROM mixes m JOIN clips c ON m.clip_id=c.clip_id "
                           "WHERE c.sentence='A' AND c.mode='normal' AND c.speed='1' "
                           "AND m.interference='percussive_135bpm' AND m.snr=0 LIMIT 1").fetchone()
    if mix_row is None:
        mix_row = conn.execute('SELECT mix_z FROM mixes LIMIT 1').fetchone()
    pcm = np.frombuffer(zlib.decompress(mix_row[0]), dtype='<i2')
    xf = pcm.astype(np.float64) / 32768.0
    T = SEP.frame_count(len(xf))
    xp = np.concatenate([np.zeros(SEP.N // 2), xf, np.zeros(SEP.N + SEP.HOP)])
    frames = [xp[i * SEP.HOP:i * SEP.HOP + SEP.N] for i in range(T)]
    lat = {}
    for m in METHODS[1:]:
        st = SEP.SepStream(m)
        for i in range(min(30, T)):
            st.process_frame(frames[i])
        runs = []
        for rep in range(5):
            st2 = SEP.SepStream(m)
            for i in range(min(30, T)):
                st2.process_frame(frames[i])
            t0 = time.perf_counter()
            for i in range(T):
                st2.process_frame(frames[i % T])
            runs.append((time.perf_counter() - t0) / T * 1e6)
        runs = np.array(runs)
        lat[m] = {'us_per_frame_mean': round(float(runs.mean()), 1),
                  'us_per_frame_min': round(float(runs.min()), 1),
                  'frames': int(T), 'realtime_budget_us_per_frame': 10000}
    # batch-time whole-clip latency as cross-check
    for m in METHODS[1:]:
        t0 = time.perf_counter()
        for _ in range(3):
            SEP.process_batch(xf, m)
        lat[m]['batch_us_per_frame'] = round((time.perf_counter() - t0) / 3 / T * 1e6, 1)
    lat['baseline'] = {'us_per_frame_mean': 0.0, 'note': 'no processing'}

    results = {
        'schema': 'speech-sep-light-stress-v1',
        'scope': ('SYNTHETIC ONLY: eSpeak-NG WASM ko / ko+whisper sentences + synthetic 135 BPM beat, '
                  'irregular taps, wind gust; host CPython 3.12 / numpy, not phone timing, not human speech'),
        'seed': 20261228,
        'methods': list(METHODS),
        'hpss_config': SEP.DEFAULT_HPSS,
        'flux_config': SEP.DEFAULT_FLUX,
        'stft': {'N': SEP.N, 'HOP': SEP.HOP, 'window': 'Hann N-1'},
        'clean_distortion_si_sdr_db': dist_out,
        'clean_per_clip': clean_out,
        'summary': summary,
        'ghost': ghost,
        'ghost_by_kind': ghost_by_kind,
        'ghost_by_snr': ghost_by_snr,
        'latency_us_per_frame': lat,
        'per_mix': per_mix,
    }
    (HERE / 'results-stress.json').write_text(json.dumps(results, ensure_ascii=False, indent=1))
    print('wrote results-stress.json')
    # console summary
    print('clean distortion SI-SDR (dB):', dist_out)
    for k, v in summary['by_interference'].items():
        print(k, {m: (v[m]['si_sdr_mean'], v[m]['delta_si_sdr_mean'], v[m]['noise_supp_db_mean']) for m in METHODS})
    for k, v in summary['by_mode'].items():
        print('mode', k, {m: (v[m]['si_sdr_mean'], v[m]['delta_si_sdr_mean']) for m in METHODS})
    print('ghost total (noise-only):', {m: ghost[m]['noise_only_boundaries_total'] for m in METHODS})
    print('latency:', lat)
    conn.close()


if __name__ == '__main__':
    main()
