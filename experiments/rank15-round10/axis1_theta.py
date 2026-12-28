#!/usr/bin/env python3
"""Round-10 axis 1 — theta-PLL ghost-syllable check for the VAD gate.

Uses the round-9 sentence stress set (work/stress.sqlite of speech-sep-light):
  * 135 interference-only clips (noise_z of every mix: 15 clips x 3 kinds x 3 SNR)
  * 135 mixtures (mix_z)
  * 15 clean clips (clips.pcm_z)
ThetaPLLBezier from experiments/rhythm-bezier-pll/theta_pll_bezier.py
is reused unchanged (same 20 ms frame front-end as run_stress_bench.py).

Audio-domain VAD gate = vad_gate.audio_gate (zero every 10 ms hop block whose
VAD mask frame is inactive).  Reports ghost boundary counts baseline vs gated,
plus clean-clip boundary preservation and gate duty cycle.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round10/work/vad_model.json', 'speech-sep-light/work/stress.sqlite', 'rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import pathlib
import sqlite3
import sys
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(EXP / 'rhythm-bezier-pll'))
import theta_pll_bezier as TH  # noqa: E402
import vad_gate as VG  # noqa: E402

SR = 16000
FRAME = 320
STRESS = str(EXP / 'speech-sep-light' / 'work' / 'stress.sqlite')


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
    nb = sum(1 for o in out if o[0])
    gate_frac = float(np.mean([o[3] for o in out])) if out else 0.0
    return nb, gate_frac


def main():
    model = VG.load_model()
    conn = sqlite3.connect(STRESS)
    clips = conn.execute('SELECT clip_id, sentence, mode, speed, stretch_kind, pcm_z FROM clips ORDER BY clip_id').fetchall()
    mixes = conn.execute('SELECT mix_id, clip_id, interference, snr, mix_z, noise_z FROM mixes ORDER BY mix_id').fetchall()
    meta = json.loads((pathlib.Path(STRESS).parent / 'stress_meta.json').read_text())
    cmeta = meta['clip_meta']
    res = {'schema': 'rank15-r10-theta-v1',
           'scope': 'theta_pll_bezier.ThetaPLLBezier unchanged; VAD audio gate = zero inactive 10 ms hop blocks (vad_model.json)',
           'clean': {}, 'noise_only': {}, 'mix': {}}
    # clean clips
    clean_rows = []
    for cid, sent, mode, speed, skind, pz in clips:
        pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
        nb0, gf0 = theta_boundaries(pcm)
        feat = VG.frame_features(pcm.astype(np.float64) / 32768.0)
        mask, _, _ = VG.gate_frames(feat, model)
        gated = VG.audio_gate(pcm, model, feat=feat, mask=mask)
        nb1, gf1 = theta_boundaries(gated)
        clean_rows.append({'clip_id': int(cid), 'sentence': sent, 'mode': mode, 'speed': speed,
                           'cond': cmeta[str(cid)]['cond'], 'syllables': int(conn.execute(
                               'SELECT syllables FROM clips WHERE clip_id=?', (cid,)).fetchone()[0]),
                           'boundaries_baseline': nb0, 'boundaries_gated': nb1,
                           'gate_frac': round(float(mask.mean()), 3), 'gate_frac_baseline': round(gf0, 3),
                           'gate_frac_gated': round(gf1, 3)})
    res['clean']['per_clip'] = clean_rows
    res['clean']['total_baseline'] = int(sum(r['boundaries_baseline'] for r in clean_rows))
    res['clean']['total_gated'] = int(sum(r['boundaries_gated'] for r in clean_rows))
    res['clean']['syllable_count'] = int(sum(r['syllables'] for r in clean_rows))

    # noise-only + mixes
    per_mix = []
    for mid, cid, kind, snr, mz, nz in mixes:
        pcm_n = np.frombuffer(zlib.decompress(nz), dtype='<i2')
        nb0, gf0 = theta_boundaries(pcm_n)
        feat = VG.frame_features(pcm_n.astype(np.float64) / 32768.0)
        mask, _, _ = VG.gate_frames(feat, model)
        gated_n = VG.audio_gate(pcm_n, model, feat=feat, mask=mask)
        nb1, gf1 = theta_boundaries(gated_n)
        pcm_m = np.frombuffer(zlib.decompress(mz), dtype='<i2')
        mb0, mg0 = theta_boundaries(pcm_m)
        featm = VG.frame_features(pcm_m.astype(np.float64) / 32768.0)
        maskm, _, _ = VG.gate_frames(featm, model)
        gated_m = VG.audio_gate(pcm_m, model, feat=featm, mask=maskm)
        mb1, mg1 = theta_boundaries(gated_m)
        mode = cmeta[str(cid)]['mode']
        cond = cmeta[str(cid)]['cond']
        per_mix.append({'mix_id': int(mid), 'clip_id': int(cid), 'interference': kind, 'snr': float(snr),
                        'mode': mode, 'cond': cond,
                        'noise_boundaries_baseline': nb0, 'noise_boundaries_gated': nb1,
                        'noise_gate_frac': round(float(mask.mean()), 3),
                        'noise_pll_gate_baseline': round(gf0, 3), 'noise_pll_gate_gated': round(gf1, 3),
                        'mix_boundaries_baseline': mb0, 'mix_boundaries_gated': mb1,
                        'mix_gate_frac': round(float(maskm.mean()), 3)})
    res['per_mix'] = per_mix

    def agg_noise(rows):
        return {'n': len(rows),
                'boundaries_baseline': int(sum(r['noise_boundaries_baseline'] for r in rows)),
                'boundaries_gated': int(sum(r['noise_boundaries_gated'] for r in rows)),
                'clips_with_ghost_baseline': int(sum(1 for r in rows if r['noise_boundaries_baseline'] > 0)),
                'clips_with_ghost_gated': int(sum(1 for r in rows if r['noise_boundaries_gated'] > 0)),
                'gate_frac_mean': round(float(np.mean([r['noise_gate_frac'] for r in rows])), 3),
                'pll_gate_baseline': round(float(np.mean([r['noise_pll_gate_baseline'] for r in rows])), 3),
                'pll_gate_gated': round(float(np.mean([r['noise_pll_gate_gated'] for r in rows])), 3)}
    res['noise_only']['all'] = agg_noise(per_mix)
    for kind in ('percussive_135bpm', 'tap_irregular', 'wind_gust'):
        res['noise_only'][kind] = agg_noise([r for r in per_mix if r['interference'] == kind])
    for snr in (0.0, 5.0, 10.0):
        res['noise_only'][f'snr_{snr:g}'] = agg_noise([r for r in per_mix if r['snr'] == snr])
    res['mix']['all'] = {'n': len(per_mix),
                         'boundaries_baseline': int(sum(r['mix_boundaries_baseline'] for r in per_mix)),
                         'boundaries_gated': int(sum(r['mix_boundaries_gated'] for r in per_mix))}
    for kind in ('percussive_135bpm', 'tap_irregular', 'wind_gust'):
        rows = [r for r in per_mix if r['interference'] == kind]
        res['mix'][kind] = {'n': len(rows),
                            'boundaries_baseline': int(sum(r['mix_boundaries_baseline'] for r in rows)),
                            'boundaries_gated': int(sum(r['mix_boundaries_gated'] for r in rows))}
    (HERE / 'results-axis1-theta.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print('clean boundaries baseline/gated', res['clean']['total_baseline'], res['clean']['total_gated'],
          '(syllables', res['clean']['syllable_count'], ')')
    for k in ('all', 'percussive_135bpm', 'tap_irregular', 'wind_gust', 'snr_0', 'snr_5', 'snr_10'):
        v = res['noise_only'][k]
        print(f'noise-only {k:18s} n={v["n"]:3d} baseline {v["boundaries_baseline"]:4d} -> gated {v["boundaries_gated"]:4d} '
              f'clips_with_ghost {v["clips_with_ghost_baseline"]}->{v["clips_with_ghost_gated"]} '
              f'gate_frac {v["gate_frac_mean"]} pll_gate {v["pll_gate_baseline"]}->{v["pll_gate_gated"]}')
    print('mix boundaries baseline/gated', res['mix']['all']['boundaries_baseline'], res['mix']['all']['boundaries_gated'])


if __name__ == '__main__':
    main()
