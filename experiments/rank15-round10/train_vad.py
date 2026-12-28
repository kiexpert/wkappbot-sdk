#!/usr/bin/env python3
"""Train the round-10 lightweight energy+spectral VAD (logistic, 14 dims).

Dev set: 120 WK15OBS2 labels drawn with seed 7 from the 2,637-label OBS2 table
EXCLUDING the 260 evaluation labels (200 primary @1x + 60 fast @3x, the same
deterministic draw as speech-sep-light eval_rank15.py).  Each dev label is
synthesised in both modes (r8_base.sqlite, 160 wpm) and mixed with the 3
synthetic interferences at 0/5/10 dB using the SAME seed rule as the evaluation
(SEED + pos*1000 + ki*100 + si*10, here pos = index inside the dev list).

Frame label: speech-present iff the CLEAN clip's frame power >= POWER_FLOOR
(the clean sketch's own frame selection).  Balanced logistic regression.

Writes work/vad_model.json: w, b, mu, sd, thr=0.5, minrun=2, hang=3 + meta.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round8/work/r8_base.sqlite']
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

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(EXP / 'speech-sep-light'))
sys.path.insert(0, str(EXP / 'rank15-expansion'))
import rank15_core as core  # noqa: E402
import interference as IF  # noqa: E402
import eval_rank15 as E  # noqa: E402
import vad_gate as VG  # noqa: E402

SEED = E.SEED
R8_BASE = E.R8_BASE


def collect(label_list, conn):
    Xs, ys, groups = [], [], []
    for pos, cp in enumerate(label_list):
        for mode in ('normal', 'whisper'):
            r = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                             (int(cp), mode)).fetchone()
            pcm = np.frombuffer(zlib.decompress(r[0]), dtype='<i2')
            cf = VG.frame_features(pcm.astype(np.float64) / 32768.0)
            speech = cf['pw'] >= core.POWER_FLOOR
            for ki, kind in enumerate(IF.INTERFERENCES):
                for si, snr in enumerate(IF.SNRS):
                    noise = IF.make_interference(kind, len(pcm), SEED + pos * 1000 + ki * 100 + si * 10)
                    mix, _, _ = IF.mix_snr(pcm, noise, snr)
                    mp = IF.to_pcm(mix)
                    f = VG.frame_features(mp.astype(np.float64) / 32768.0)
                    F = min(len(f['pw']), len(speech))
                    X, _ = VG._feature_matrix({k: (v[:F] if hasattr(v, '__len__') else v)
                                               for k, v in f.items()})
                    Xs.append(X)
                    ys.append(speech[:F].astype(np.int8))
                    groups += [(kind, snr, mode)] * F
    return np.concatenate(Xs), np.concatenate(ys), groups


def train(X, y, iters=400, lr=0.5, l2=1e-4):
    mu = X.mean(0)
    sd = X.std(0) + 1e-9
    Z = (X - mu) / sd
    w = np.zeros(Z.shape[1])
    b = 0.0
    npos = float(y.sum())
    nneg = float(len(y) - npos)
    sw = np.where(y == 1, len(y) / (2.0 * npos), len(y) / (2.0 * nneg))
    for _ in range(iters):
        p = 1.0 / (1.0 + np.exp(-np.clip(Z @ w + b, -30, 30)))
        g = Z.T @ (sw * (p - y)) / len(y) + l2 * w
        w -= lr * g
        b -= lr * float((sw * (p - y)).mean())
    return w, b, mu, sd


def main():
    t0 = time.time()
    primary, fast = E._labels()
    eval_set = set(int(c) for c in primary) | set(int(c) for c in fast)
    conn = sqlite3.connect(R8_BASE)
    allcp = [int(r[0]) for r in conn.execute('SELECT DISTINCT codepoint FROM base ORDER BY codepoint')]
    pool = [c for c in allcp if c not in eval_set]
    rng = np.random.default_rng(7)
    dev = [int(v) for v in np.array(pool)[rng.choice(len(pool), 120, replace=False)]]
    X, y, groups = collect(dev, conn)
    conn.close()
    print('dev labels', len(dev), 'frames', X.shape, 'speech frac', round(float(y.mean()), 4),
          round(time.time() - t0, 1), 's', flush=True)
    w, b, mu, sd = train(X, y)
    p = 1.0 / (1.0 + np.exp(-np.clip(((X - mu) / sd) @ w + b, -30, 30)))
    tfp = int(((p > 0.5) & (y == 0)).sum())
    tfn = int(((p <= 0.5) & (y == 1)).sum())
    print('dev frame recall', round(1 - tfn / float(y.sum()), 4),
          'reject', round(1 - tfp / float(len(y) - y.sum()), 4), flush=True)
    model = {
        'w': [float(v) for v in w], 'b': float(b),
        'mu': [float(v) for v in mu], 'sd': [float(v) for v in sd],
        'thr': 0.5, 'minrun': 2, 'hang': 3,
        'meta': {'schema': 'rank15-r10-vad-v1', 'features': 14, 'dev_labels': dev,
                 'dev_labels_n': len(dev), 'train_frames': int(len(y)),
                 'train_speech_frac': round(float(y.mean()), 4),
                 'dev_frame_recall': round(1 - tfn / float(y.sum()), 4),
                 'dev_noise_reject': round(1 - tfp / float(len(y) - y.sum()), 4),
                 'seed': SEED, 'note': ('logistic regression on 14 energy+spectral frame features; '
                                        'dev labels disjoint from the 260 evaluation labels')},
    }
    (WORK / 'vad_model.json').write_text(json.dumps(model, ensure_ascii=False, indent=1))
    print('wrote work/vad_model.json', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
