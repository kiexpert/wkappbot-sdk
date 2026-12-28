#!/usr/bin/env python3
"""Time the Python reference (lattice_lib.LatticeRunner) on the 6x6 parity set.

Usage:
  time_py.py --raw-dir <dir> --lib-dir <dir with lattice_lib.py> --remix-dir <dir> --smoke-dir <dir> --out py_timing.json
"""
import argparse
import json
import sys
import time
from pathlib import Path

# CI guard: a bare runner runs this file with no arguments (numpy unavailable) -> safe exit 0.
if __name__ == '__main__' and len(sys.argv) == 1:
    try:
        import numpy  # noqa: F401
    except ImportError:
        print('time_py.py: no-argument run skipped (numpy unavailable); see README.md for the full commands')
        sys.exit(0)
    print('time_py.py: no arguments given; see README.md for the full commands')
    sys.exit(0)

import numpy as np

CONFIGS = [
    ('baseline_echo_off', dict(mode='baseline', echo_shadow=False)),
    ('baseline_echo_on', dict(mode='baseline', echo_shadow=True, echo_win_max=0.22, echo_wave_thr=0.90)),
    ('lattice2_echo_off', dict(mode='lattice', n_words=2, echo_shadow=False)),
    ('lattice3_echo_off', dict(mode='lattice', n_words=3, echo_shadow=False)),
    ('lattice5_echo_off', dict(mode='lattice', n_words=5, echo_shadow=False)),
    ('lattice5_echo_on', dict(mode='lattice', n_words=5, echo_shadow=True, echo_win_max=0.22, echo_wave_thr=0.90)),
]
SAMPLES = ['train_clean', 'train_tau140', 'vowel_a170', 'train_long70', 'real_clip_0', 'real_clip_1']


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--raw-dir', required=True)
    ap.add_argument('--lib-dir', required=True)
    ap.add_argument('--remix-dir', required=True)
    ap.add_argument('--smoke-dir', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--repeat', type=int, default=1)
    a = ap.parse_args()
    for p in (a.lib_dir, a.remix_dir, a.smoke_dir):
        sys.path.insert(0, p)
    import lattice_lib as L  # noqa: E402

    runs = []
    total_ms = 0.0
    total_audio = 0.0
    for name in SAMPLES:
        pcm = np.fromfile(Path(a.raw_dir) / (name + '.raw'), dtype='<i2')
        for cname, kw in CONFIGS:
            best_ms = None
            accepted = None
            for _ in range(max(1, a.repeat)):
                r = L.LatticeRunner(**kw)
                hops = len(pcm) // 160
                t0 = time.perf_counter()
                for h in range(hops):
                    r.step(pcm[h * 160:(h + 1) * 160])
                ms = (time.perf_counter() - t0) * 1000.0
                r.finalize_metrics()
                accepted = r.met['accepted']
                best_ms = ms if best_ms is None else min(best_ms, ms)
            total_ms += best_ms
            total_audio += len(pcm) / 16000.0
            runs.append({'sample': name, 'config': cname, 'compute_ms': round(best_ms, 3),
                         'rtf': round(best_ms / 1000.0 / (len(pcm) / 16000.0), 6),
                         'accepted': int(accepted)})
            print(f"PY {name:<13} {cname:<19} acc={accepted:>4} compute={best_ms:9.3f}ms")
    out = {'schema': 'wk-shorthand-py-timing-v1', 'runs': len(runs),
           'total_compute_ms': round(total_ms, 3), 'audio_total_s': round(total_audio, 3),
           'avg_rtf': round(total_ms / 1000.0 / total_audio, 6), 'runs_detail': runs}
    Path(a.out).write_text(json.dumps(out, indent=2), encoding='utf-8')
    print(f"PY total {total_ms:.2f} ms over {total_audio:.2f}s audio -> avg RTF {out['avg_rtf']}")


if __name__ == '__main__':
    main()
