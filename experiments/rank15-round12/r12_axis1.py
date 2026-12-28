#!/usr/bin/env python3
"""Round-12 Axis 1 — human->human syllable representation showdown.

Candidate A: 24-band log-mel + CMVN (resample N frames + DTW)
Candidate B: MFCC 13 + Δ (CMVN + DTW)
Candidate C: 3-segment (onset/vowel/coda) summary vector (MFCC or log-mel)

Usage: python3 r12_axis1.py <track> <family: A|B|C|all>
Track: ko | en_fleurs | en_hebrish (separate fixed paths, no cross-language pooling)
Hyperparameters are selected ONLY on the label-level dev split (sorted label
index i%3==0 -> dev). Test (i%3!=0) and full-451/272 results are reported for
the dev-selected configs; per-query correctness is saved for McNemar tests.
"""

# No-argument run on a bare runner (numpy unavailable): nothing to run here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see docs/research/dictation-r12-song-codec-20261228/ for the full commands')
            raise SystemExit(0)

import itertools
import json
import sys
import time

import numpy as np

import r12_lib as R


def load_track(track):
    if track == 'ko':
        clips = R.load_clips("lang='ko'")
        recs = R.load_ko_records('base')
        meta = {'lang': 'ko', 'corpus': 'google/fleurs', 'segmentation': 'theta-PLL existing (real-human-smoke base)',
                'labels': 'Hangul syllable codepoint'}
    elif track == 'en_fleurs':
        clips = R.load_clips("lang='en'")
        d = json.loads((R.WORK / 'en_fleurs_segments.json').read_text())
        recs = d['base']
        meta = {'lang': 'en', 'corpus': 'google/fleurs', 'segmentation': 'theta-PLL (r12_build_lang)',
                'labels': 'eSpeak en-us IPA syllable chunk'}
    elif track == 'en_hebrish':
        clips = R.load_clips("lang='en'")
        d = json.loads((R.WORK / 'en_hebrish_segments.json').read_text())
        recs = d['base']
        meta = {'lang': 'en', 'corpus': 'Hebrish/Whispered-Sentences', 'segmentation': 'theta-PLL (r12_build_lang)',
                'labels': 'eSpeak en-us IPA syllable chunk'}
    else:
        raise ValueError(track)
    gallery, queries, n_multi = R.build_split(recs, clips)
    lidx = {g['cp']: i for i, g in enumerate(gallery)}
    truths = np.array([lidx[q['cp']] for q in queries], dtype=np.int32)
    mask = R.dev_label_mask(len(gallery))
    dev_q = np.flatnonzero(mask[truths])
    test_q = np.flatnonzero(~mask[truths])
    cross = np.array([q['cross_gender'] for q in queries], dtype=bool)
    return {'clips': clips, 'gallery': gallery, 'queries': queries, 'truths': truths,
            'dev_q': dev_q, 'test_q': test_q, 'cross': cross, 'meta': meta,
            'n_multi': n_multi, 'dev_mask': mask}


def grid_A():
    out = []
    for nf, cmvn, trim, metric in itertools.product((12, 16, 24), (True, False), (True, False), ('l2', 'cos')):
        out.append({'family': 'A', 'source': 'logmel', 'n_frames': nf, 'cmvn': cmvn,
                    'trim': trim, 'preemph': False, 'metric': metric})
    return out


def grid_B():
    out = []
    for nf, trim, preemph, delta, metric in itertools.product(
            (12, 16, 24), (True, False), (False, True), (True, False), ('l2', 'cos')):
        out.append({'family': 'B', 'source': 'mfcc', 'n_frames': nf, 'cmvn': True,
                    'trim': trim, 'preemph': preemph, 'delta': delta, 'metric': metric})
    return out


def grid_C():
    out = []
    for source, split, content, cmvn, metric in itertools.product(
            ('mfcc', 'logmel'), ('count3', 'time3', 'dur25'),
            ('mean', 'mean_delta', 'mean_std'), (False, True), ('cos', 'l2')):
        cfg = {'family': 'C', 'source': source, 'split': split, 'content': content,
               'cmvn': cmvn, 'metric': metric, 'trim': True, 'preemph': False}
        if source == 'mfcc':
            cfg['delta_src'] = True
        out.append(cfg)
    return out


def feature_config(cfg):
    fam = cfg['family']
    if fam in ('A', 'B'):
        keys = ('source', 'n_frames', 'cmvn', 'trim', 'preemph')
        kw = {k: cfg[k] for k in keys if k in cfg}
        if fam == 'B':
            kw['delta'] = cfg.get('delta', True)
        return ('seq', kw)
    kw = {k: cfg[k] for k in ('source', 'split', 'content', 'cmvn', 'trim', 'preemph') if k in cfg}
    if cfg['source'] == 'mfcc':
        kw['delta_src'] = cfg.get('delta_src', True)
    return ('summary', kw)


def make_features(track_data, cfg):
    kind, kw = feature_config(cfg)
    if kind == 'seq':
        G, Q = R.seq_matrix(track_data['gallery'], track_data['queries'], track_data['clips'], **kw)
    else:
        G, Q = R.summary_matrix(track_data['gallery'], track_data['queries'], track_data['clips'], **kw)
    return G, Q


def score(Q, G, cfg, metric):
    if cfg['family'] == 'C':
        sub = Q if False else None
        return R.summary_score_matrix(G, Q, metric=metric,
                                      standardize=(metric == 'l2'))
    return R.dtw_score_matrix(G, Q, metric=metric, norm_path=True, batch=32)


def run_family(track, fam, td, existing=None):
    grids = {'A': grid_A, 'B': grid_B, 'C': grid_C}
    cfgs = grids[fam]()
    results = []
    t0 = time.time()
    for ci, cfg in enumerate(cfgs):
        t1 = time.time()
        G, Q = make_features(td, cfg)
        metric = cfg['metric']
        D_dev = score(Q[td['dev_q']], G, cfg, metric)
        met = R.skill_metrics(D_dev, td['truths'][td['dev_q']])
        row = {'cfg': cfg, 'dev': met['all'],
               'elapsed_s': round(time.time() - t1, 2)}
        results.append(row)
        if (ci + 1) % 8 == 0 or ci == len(cfgs) - 1:
            best = max(results, key=lambda r: (r['dev']['top5_pct'], r['dev']['top1_pct'], r['dev']['mrr']))
            print(f'[{track} {fam}] {ci+1}/{len(cfgs)} {time.time()-t0:.0f}s best-dev '
                  f'{best["cfg"]} -> {best["dev"]}', flush=True)
    # select on dev: top5 primary, then top1, then MRR
    best = max(results, key=lambda r: (r['dev']['top5_pct'], r['dev']['top1_pct'], r['dev']['mrr']))
    cfg = best['cfg']
    G, Q = make_features(td, cfg)
    D = score(Q, G, cfg, cfg['metric'])
    met_all = R.skill_metrics(D, td['truths'], dev_idx=td['dev_q'], test_idx=td['test_q'],
                              cross_mask=td['cross'])
    kind, kw = feature_config(cfg)
    store = R.gallery_bytes(kind, kw, len(td['gallery']))
    pred = f'work/pred_{track}_{fam}.npz'
    np.savez_compressed(R.HERE / pred,
                        truths=td['truths'], correct_top1=met_all['correct_top1'],
                        correct_top5=met_all['correct_top5'], D=D.astype(np.float32))
    sel = {'track': track, 'family': fam, 'selected_cfg': cfg,
           'dev_selection': best['dev'], 'metrics': {k: met_all[k] for k in
                                                     ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
           'gallery_storage': store, 'pred_file': pred}
    print(f'[{track} {fam}] SELECTED {cfg}\n  all={met_all["all"]}\n  test={met_all["test"]}\n'
          f'  cross={met_all["cross_gender"]} store={store}', flush=True)
    return {'family': fam, 'n_configs': len(cfgs), 'grid_dev': results, 'selected': sel}


def main():
    track = sys.argv[1] if len(sys.argv) > 1 else 'ko'
    fams = sys.argv[2] if len(sys.argv) > 2 else 'all'
    todo = ['A', 'B', 'C'] if fams == 'all' else [fams]
    td = load_track(track)
    print(f'[{track}] labels {len(td["gallery"])} queries {len(td["queries"])} '
          f'dev_q {len(td["dev_q"])} test_q {len(td["test_q"])} cross {int(td["cross"].sum())}', flush=True)
    out_path = R.RESULTS / f'axis1_{track}.json'
    if out_path.exists():
        out = json.loads(out_path.read_text())
    else:
        out = {'schema': 'rank15-round12-axis1-v1', 'track': track,
               'track_meta': td['meta'],
               'split': {'n_labels_ge2_clips': td['n_multi'],
                         'n_gallery_labels': len(td['gallery']),
                         'n_queries': len(td['queries']),
                         'n_queries_cross_gender': int(td['cross'].sum()),
                         'n_dev_labels': int(td['dev_mask'].sum()),
                         'n_dev_queries': int(len(td['dev_q'])),
                         'n_test_labels': int((~td['dev_mask']).sum()),
                         'n_test_queries': int(len(td['test_q'])),
                         'dev_rule': 'sorted gallery label index i%3==0 (label-disjoint)'},
               'families': {}}
    for fam in todo:
        out['families'][fam] = run_family(track, fam, td)
        out_path.write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('wrote', out_path, flush=True)


if __name__ == '__main__':
    main()
