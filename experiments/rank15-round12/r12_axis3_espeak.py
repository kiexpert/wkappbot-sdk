#!/usr/bin/env python3
"""Round-12 Axis 3 — eSpeak synthetic gallery -> human query smoke (Korean).

Uses the existing 3,256-label Rank15 normal rate-1 gallery PCM (r8_base.sqlite,
eSpeak-NG WASM ko normal 160 wpm) and the same 1,012 Korean human queries as
the human->human split. Evaluates the best round-12 representation against the
full 3,256-label gallery (reference Rank15 baseline: top1 0.10% / top5 0.49%).

Usage: python3 r12_axis3_espeak.py <family:A|B|C>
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

import json
import sqlite3
import sys
import time
import zlib

import numpy as np

import r12_lib as R
from r12_axis1 import load_track, feature_config, score, make_features

R8_BASE = str(R.HERE.parent / 'rank15-round8' / 'work' / 'r8_base.sqlite')


def load_espeak_gallery():
    c = sqlite3.connect(R8_BASE)
    rows = c.execute("SELECT codepoint, pcm_z FROM base WHERE mode='normal' AND speed=160 "
                     "ORDER BY codepoint").fetchall()
    c.close()
    labels = np.array([int(r[0]) for r in rows], dtype=np.int64)
    pcms = {}
    for cp, pz in rows:
        pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.int16)
        # strip exact zero padding (eSpeak gallery has 200 ms zero pads)
        nz = np.flatnonzero(pcm != 0)
        if len(nz):
            pcm = pcm[nz[0]:nz[-1] + 1]
        pcms[int(cp)] = pcm
    return labels, pcms


def extract_feat(cfg, pcm, alpha=1.0):
    kind, kw = feature_config(cfg)
    kw = dict(kw); kw['alpha'] = alpha
    if kind == 'seq':
        return R.extract_seq_feat(pcm, **kw)
    return R.extract_summary_feat(pcm, **kw)


def main(family):
    td = load_track('ko')
    art = json.loads((R.RESULTS / 'axis1_ko.json').read_text())
    cfg = art['families'][family]['selected']['selected_cfg']
    print(f'[espeak->human ko] family {family} cfg {cfg}', flush=True)
    t0 = time.time()
    labels, pcms = load_espeak_gallery()
    M = len(labels)
    lidx = {int(cp): i for i, cp in enumerate(labels)}
    # eSpeak gallery features at alpha=1
    G = np.stack([extract_feat(cfg, pcms[int(cp)], 1.0) for cp in labels]).astype(np.float32)
    print(f'  eSpeak gallery {M} labels, {G.shape}, feat {time.time()-t0:.1f}s', flush=True)

    # human queries: extract features
    queries = td['queries']; clips = td['clips']
    Q = np.stack([extract_feat(cfg, R.seg_pcm(clips, q['rec']), 1.0) for q in queries]).astype(np.float32)
    truths = np.array([lidx.get(int(q['cp']), -1) for q in queries], dtype=np.int32)
    valid = truths >= 0
    print(f'  human queries {len(queries)} present_in_espeak_gallery {int(valid.sum())}', flush=True)

    # adaptive batch size to keep cost tensor memory small
    if cfg['family'] == 'C':
        D = R.summary_score_matrix(G, Q, metric=cfg['metric'], standardize=(cfg['metric'] == 'l2'))
    else:
        T = cfg['n_frames']
        batch = max(1, min(32, int(12_000_000 / max(1, T * T * M))))
        print(f'  DTW batch={batch}', flush=True)
        t1 = time.perf_counter()
        D = score(Q, G, cfg, cfg['metric']) if False else R.dtw_score_matrix(
            G, Q, metric=cfg['metric'], norm_path=True, batch=batch)
        print(f'  DTW scored in {time.perf_counter()-t1:.1f}s for M={M} N={len(Q)}', flush=True)
    ok1 = np.zeros(len(queries), dtype=bool); ok5 = np.zeros(len(queries), dtype=bool)
    rec = np.zeros(len(queries), dtype=bool)
    for i in range(len(queries)):
        if not valid[i]:
            continue
        row = D[i]
        t = truths[i]
        # strict top1/top5: tie-aware strict counting (same as eval_rank15 le_s==1/<=5)
        tv = row[t]
        le = int((row <= tv).sum())
        rec[i] = True
        ok1[i] = (le == 1)
        ok5[i] = (le <= 5)
    n = len(queries)
    out = {
        'schema': 'rank15-round12-axis3-espeak-v1', 'family': family, 'selected_cfg': cfg,
        'n_espeak_gallery_labels': M, 'n_human_queries': n,
        'n_present_in_espeak_gallery': int(valid.sum()),
        'shortlist_recall_pct': None,
        'top1_strict_pct': R.pct(ok1.sum(), n), 'top1_strict_n': int(ok1.sum()),
        'top5_strict_pct': R.pct(ok5.sum(), n), 'top5_strict_n': int(ok5.sum()),
        'top1_over_present_pct': R.pct(ok1.sum(), valid.sum()),
        'top5_over_present_pct': R.pct(ok5.sum(), valid.sum()),
        'reference_prior_baseline': {'top1_strict_pct': 0.10, 'top5_strict_pct': 0.49,
                                     'gallery_labels': 3256, 'queries': 1012},
        'elapsed_s': round(time.time() - t0, 1),
    }
    path = R.RESULTS / f'axis3_espeak_ko_{family}.json'
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1))
    np.savez_compressed(R.WORK / f'pred_espeak_ko_{family}.npz',
                        truths=truths, ok1=ok1, ok5=ok5, D_top=None)
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else 'B')
