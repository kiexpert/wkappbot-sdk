#!/usr/bin/env python3
"""Baseline Rank15 2B-code human->human evaluation for each track (same split)."""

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
import sys
import time
import numpy as np

import r12_lib as R
from r12_axis1 import load_track


def main(track):
    td = load_track(track)
    t0 = time.time()
    print(f'[{track}] baseline Rank15 M={len(td["gallery"])} N={len(td["queries"])}', flush=True)
    res = R.baseline_rank15_eval(td['gallery'], td['queries'], td['clips'])
    # simple metrics pack
    def pack(mask):
        n = int(mask.sum())
        return {'n': n, 'top1_n': int(res['correct_top1'][mask].sum()),
                'top1_pct': R.pct(res['correct_top1'][mask].sum(), n),
                'top5_n': int(res['correct_top5'][mask].sum()),
                'top5_pct': R.pct(res['correct_top5'][mask].sum(), n)}
    dev_m = np.zeros(len(td['queries']), dtype=bool); dev_m[td['dev_q']] = True
    test_m = ~dev_m
    out = {
        'schema': 'rank15-round12-baseline-v1', 'track': track,
        'method': 'Rank15 2B codes: hamming32 top-96 shortlist + r4_best cmvn48 huber+0.5*setrank DTW',
        'n_gallery': len(td['gallery']), 'n_queries': len(td['queries']),
        'shortlist_recall_pct': res['shortlist_recall_pct'],
        'all': pack(np.ones(len(td['queries']), dtype=bool)),
        'dev': pack(dev_m), 'test': pack(test_m),
        'cross_gender': pack(td['cross']), 'same_gender': pack(~td['cross']),
        'gallery_storage': {'per_template_bytes': 'variable 15-bit codes (2 bytes/code; ~20-40 codes typical)',
                            'note': 'Rank15 2B variable-length codes + 48-pt rank profile derived at runtime'},
        'elapsed_s': round(time.time() - t0, 1),
    }
    path = R.RESULTS / f'baseline_{track}.json'
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1))
    np.savez_compressed(R.WORK / f'pred_{track}_baseline.npz',
                        truths=td['truths'], correct_top1=res['correct_top1'],
                        correct_top5=res['correct_top5'], rec=res['rec'])
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main(sys.argv[1])
