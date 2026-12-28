#!/usr/bin/env python3
"""Dev-subset config sweep (sentence A: ko_1x, ko_3x, whisper_1x x 3 noise x {0,10 dB}).

Documents how the method configs were picked (results-tune.json):
  * HPSS (centred time median wt / freq median wf / mask power p)
  * flux gate variants: scalar frame gate vs per-bin spectral-flux gate
  * HPF-only vs HPF+gate  (basis for method B)
  * baseline (no processing)
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['speech-sep-light/work/stress.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import math
import pathlib
import sqlite3
import sys
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402

WORK = HERE / 'work'


def load_dev():
    conn = sqlite3.connect(str(WORK / 'stress.sqlite'))
    clean = {cid: np.frombuffer(zlib.decompress(conn.execute(
        'SELECT pcm_z FROM clips WHERE clip_id=?', (cid,)).fetchone()[0]), dtype='<i2') / 32768.0
        for cid in (0, 2, 3)}
    mixes = {}
    for cid in (0, 2, 3):
        for kind in IF.INTERFERENCES:
            for snr in (0.0, 10.0):
                r = conn.execute('SELECT mix_z FROM mixes WHERE clip_id=? AND interference=? AND snr=?',
                                 (cid, kind, snr)).fetchone()
                mixes[(cid, kind, snr)] = np.frombuffer(zlib.decompress(r[0]), dtype='<i2') / 32768.0
    conn.close()
    return clean, mixes


def hpss_centered(x, wt, wf, p):
    S = SEP.stft(x)
    M = np.abs(S)
    h = wt // 2
    Mp = np.pad(M, ((h, h), (0, 0)), mode='edge')
    sw = np.lib.stride_tricks.sliding_window_view(Mp, wt, axis=0)
    H = np.median(sw, axis=-1)
    P = SEP._freq_median_all(M, wf)
    mask = (H ** p) / (H ** p + P ** p + 1e-18)
    return SEP.istft(S * mask, len(x))


def hpf_only(x, hz=125.0):
    S = SEP.stft(x)
    return SEP.istft(S * SEP._hpf_mask(hz)[None, :], len(x))


def scalar_flux_gate(x, hz=125.0, win=64, k=4.0, floor=0.30, abs_min=0.25, g_min=0.12, rel_ms=15.0):
    S = SEP.stft(x)
    M = np.abs(S)
    T = len(M)
    hf = SEP._hpf_mask(hz)
    Mh = M * hf[None, :]
    tot = Mh.sum(1) + 1e-9
    flux = np.zeros(T)
    flux[1:] = np.maximum(0, Mh[1:] - Mh[:-1]).sum(1) / tot[1:]
    a = math.exp(-1.0 / (rel_ms / 10.0))
    g = 1.0
    ga = np.ones(T)
    for t in range(T):
        w = flux[t - win:t] if t >= win else flux[:t]
        if len(w) >= 8:
            med = np.median(w)
            thr = max(med + k * np.median(np.abs(w - med)) * 1.4826, floor, abs_min)
        else:
            thr = 1e9
        if flux[t] > thr:
            g = min(g, g_min)
        else:
            g = 1.0 - (1.0 - g) * a
        ga[t] = g
    return SEP.istft(S * (hf[None, :] * ga[:, None]), len(x))


def ev(clean, mixes, fn):
    per = {}
    for kind in IF.INTERFERENCES:
        ds = []
        for cid in clean:
            for snr in (0.0, 10.0):
                xm = mixes[(cid, kind, snr)]
                y = fn(xm)
                ds.append(IF.si_sdr(clean[cid], y) - IF.si_sdr(clean[cid], xm))
        per[kind] = round(float(np.mean(ds)), 2)
    per['mean'] = round(float(np.mean(list(per.values()))), 2)
    per['clean_sisdr'] = {str(cid): round(float(IF.si_sdr(clean[cid], fn(clean[cid]))), 1) for cid in clean}
    return per


def main():
    clean, mixes = load_dev()
    out = {'dev': 'sentence A clips 0(ko_1x),2(ko_3x),3(whisper_1x) x 3 noise x {0,10 dB} = 18 mixes',
           'configs': {}}
    for wt in (5, 7, 9, 15):
        for wf in (9, 17, 25):
            out['configs'][f'hpss wt{wt} wf{wf} p2'] = ev(
                clean, mixes, lambda x, wt=wt, wf=wf: hpss_centered(x, wt, wf, 2.0))
    for wt, wf in ((7, 13), (9, 17)):
        out['configs'][f'hpss wt{wt} wf{wf} p1'] = ev(
            clean, mixes, lambda x, wt=wt, wf=wf: hpss_centered(x, wt, wf, 1.0))
    out['configs']['hpf125_only'] = ev(clean, mixes, lambda x: hpf_only(x))
    out['configs']['hpf125+scalar_gate'] = ev(clean, mixes, lambda x: scalar_flux_gate(x))
    out['configs']['B_fluxgate(hpf+perbin)'] = ev(clean, mixes, lambda x: SEP.process_batch(x, 'B_fluxgate'))
    out['configs']['A_hpss(wt5,wf25,p2)'] = ev(clean, mixes, lambda x: SEP.process_batch(x, 'A_hpss'))
    out['configs']['C_combined'] = ev(clean, mixes, lambda x: SEP.process_batch(x, 'C_combined'))
    out['configs']['baseline'] = ev(clean, mixes, lambda x: x)
    (HERE / 'results-tune.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    for k, v in out['configs'].items():
        print(f'{k:28s} mean {v["mean"]:+.2f}  beat {v["percussive_135bpm"]:+.2f} '
              f'tap {v["tap_irregular"]:+.2f} wind {v["wind_gust"]:+.2f}  clean {v["clean_sisdr"]}')


if __name__ == '__main__':
    main()
