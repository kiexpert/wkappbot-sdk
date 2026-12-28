#!/usr/bin/env python3
"""Supplementary Rank15 survival check: ORACLE speech-span trim before sketch.

Same as eval_rank15.py (rate 1x, first 30 primary labels, both modes) but the
query PCM (mixture / processed output) is cropped to the clean speech span
(+/- 15 ms) that an ideal VAD would delimit - i.e. it removes the frame-
selection confound (noise-only pad frames flooding the sketch).  This isolates
the masking/code-corruption effect of each separation method.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round8/work/feat_meta.json', 'rank15-round8/work/r8_base.sqlite', 'speech-sep-light/work/stress.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import eval_rank15 as E  # noqa: E402
import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402

M_TRIM = 30
SPAN_PAD = 240  # samples (15 ms)


def process_label(args):
    mode, pos, cp = args
    g = E.G['gal'][mode]
    conn = sqlite3.connect(E.R8_BASE)
    r = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                     (int(cp), 'normal' if mode == 0 else 'whisper')).fetchone()
    conn.close()
    pcm = np.frombuffer(zlib.decompress(r[0]), dtype='<i2').astype(np.int16)
    nz = np.flatnonzero(pcm != 0)
    a = max(0, int(nz[0]) - SPAN_PAD)
    b = min(len(pcm), int(nz[-1]) + SPAN_PAD + 1)
    truth = int(g['lidx'][int(cp)])
    out = []
    conds = []
    for m in E.METHODS:
        y = pcm if m == 'baseline' else IF.to_pcm(SEP.process_batch(pcm.astype(np.float64) / 32768.0, m))
        conds.append(('clean', 0.0, m, y))
    for ki, kind in enumerate(IF.INTERFERENCES):
        for si, snr in enumerate(IF.SNRS):
            seed = E.SEED + pos * 1000 + ki * 100 + si * 10
            noise = IF.make_interference(kind, len(pcm), seed)
            mix, _, _ = IF.mix_snr(pcm, noise, snr)
            mixp = IF.to_pcm(mix)
            for m in E.METHODS:
                y = mixp if m == 'baseline' else IF.to_pcm(SEP.process_batch(mix.astype(np.float64), m))
                conds.append((kind, snr, m, y))
    for cond, snr, m, y in conds:
        yc = y[a:b]
        ev = E.evaluate_one(yc, mode)
        row = {'pos': pos, 'cp': int(cp), 'mode': mode, 'rate': 1, 'cond': cond, 'snr': snr,
               'method': m}
        if ev.get('empty', True):
            row['ev'] = {'empty': True}
        else:
            row['ev'] = {'sel': ev['sel'].tolist(), 'sc': [round(float(x), 4) for x in ev['sc']],
                         'f3': [round(float(x), 5) for x in ev['f3']], 'n_codes': ev['n_codes']}
        out.append(row)
    return out


def main():
    t0 = time.time()
    E.G['gal'] = E.load_gallery()
    primary_cps, _ = E._labels()
    cps = primary_cps[:M_TRIM]
    tasks = [(mode, pos, int(cps[pos])) for mode in (0, 1) for pos in range(M_TRIM)]
    import multiprocessing as mp
    recs = []
    with mp.Pool(4) as pool:
        for res in pool.imap_unordered(process_label, tasks):
            recs.extend(res)
            print('label block', len(res), 'total', len(recs), round(time.time() - t0, 1), flush=True)
    # summarize with scene marker
    for r in recs:
        ev = r['ev']
        if 'sel' in ev and not ev.get('empty', False):
            r['ev'] = {'empty': False, 'sel': np.array(ev['sel'], dtype=np.int32),
                       'sc': np.array(ev['sc'], dtype=np.float32),
                       'f3': np.array(ev['f3'], dtype=np.float32), 'n_codes': ev['n_codes']}
        else:
            r['ev'] = {'empty': True}
    summ = E.summarize(recs)
    (HERE / 'results-rank15-trim.json').write_text(json.dumps(
        {'meta': {'schema': 'speech-sep-light-rank15-trim-v1', 'M_trim': M_TRIM,
                  'span_pad_samples': SPAN_PAD, 'beta_f3': E.BETA_F3,
                  'note': 'oracle clean-speech-span crop before sketch (isolates masking)'},
         'cells': summ}, ensure_ascii=False, indent=1))
    print('wrote results-rank15-trim.json', round(time.time() - t0, 1), 's')
    for ck in sorted(summ):
        v = summ[ck]
        parts = ck.split('|')
        if parts[0] == 'rate1':
            print(f'{parts[1]:8s} {parts[2]:24s} {parts[3]:10s} rec {v["r4_best"]["recall_pct"]:5.1f} '
                  f'top1e {v["r4_best"]["top1_equiv"]:5.1f} top5e {v["r4_best"]["top5_equiv"]:5.1f} '
                  f'| +F3 top1e {v["r4_best_plus_F3"]["top1_equiv"]:5.1f}')


if __name__ == '__main__':
    main()
