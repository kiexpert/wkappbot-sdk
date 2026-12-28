#!/usr/bin/env python3
"""Round-11 axis 1 — gen2 shortlist k=512 pair dumps (r4_best DTW unchanged).

Reuses round-8 gen2 state + round-6 `_b_dump_chunk` (r4_best =
cmvn48_huber_hyb_setrank0.5_b8) and round-6 shortlist rule machinery
(`shortlist_by_rule`, hamm32 top-512).  Resumable per 256-query chunk:
each call builds the gen2 state, computes the k512 shortlist for one mode and
processes chunks until the time budget runs out.

Subcommands:
  dump --mode 0|1 [--budget 240]
  assemble --mode 0|1
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round5', 'rank15-round6', 'rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import argparse
import multiprocessing as mp
import pathlib
import sys
import time

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
R8 = str(EXP / 'rank15-round8')
for p in (R8, str(EXP / 'rank15-round5'), str(EXP / 'rank15-round6'),
          str(EXP / 'rank15-expansion')):
    sys.path.insert(0, p)
import r8_gen2 as G2  # noqa: E402
import r8_eval as E  # noqa: E402

K512 = {'kind': 'hamm32', 'k': 512, 'desc': 'hamm32 top-512 (round-11 axis 1)'}
CHUNK_DIR = WORK / 'k512_chunks'


def build_state():
    st = G2.build_gen2_state()
    E.r4._attach_g1(st)
    return st


def cmd_dump(a):
    t0 = time.time()
    st = build_state()
    m = st['modes'][a.mode]
    sel, ov, el = G2.r6.shortlist_by_rule(K512, m['q_codes'], m['g_codes'])
    rec = G2.r6._count_truth(sel, m['q_truth'])
    m['sel'] = sel
    m['shortlist_contains_truth'] = int(rec)
    n = m['shortlist_queries']
    print(f'k512 mode {a.mode}: recall {rec}/{n} ({E.pct(rec, n)}%) overflow {ov} '
          f'sl_ms {el * 1000 / n:.3f} build {time.time() - t0:.1f}s', flush=True)
    CHUNK_DIR.mkdir(parents=True, exist_ok=True)
    spec = E.r5.variants()['r4_best']
    sub = 64
    for start in range(0, n, a.chunk):
        if time.time() - t0 > a.budget:
            print('budget hit at chunk', start, flush=True)
            break
        cp = CHUNK_DIR / f'm{a.mode}_{start:05d}.npz'
        if cp.exists():
            continue
        end = min(n, start + a.chunk)
        tasks = [(spec, a.mode, list(range(s, min(end, s + sub)))) for s in range(start, end, sub)]
        pool = mp.Pool(a.workers)
        try:
            out = pool.map(G2.r6._b_dump_chunk, tasks)
        finally:
            pool.close()
            pool.join()
        lens = np.zeros(end - start, dtype=np.int64)
        labs, scs = [], []
        ms = cnt = 0.0
        for ch in out:
            ix = np.asarray(ch['idxs']) - start
            lens[ix] = ch['lens']
            labs.append(ch['labels'])
            scs.append(ch['scores'])
            ms += ch['ms_sum']
            cnt += ch['count']
        np.savez_compressed(cp, lens=lens, labels=np.concatenate(labs),
                            scores=np.concatenate(scs), ms_sum=ms, count=cnt)
        print(f'  chunk {start}-{end} done {time.time() - t0:.1f}s', flush=True)
    left = sum(1 for s in range(0, n, a.chunk) if not (CHUNK_DIR / f'm{a.mode}_{s:05d}.npz').exists())
    print(f'mode {a.mode} remaining chunks {left} elapsed {time.time() - t0:.1f}s', flush=True)


def cmd_assemble(a):
    st = build_state()
    m = st['modes'][a.mode]
    sel, ov, el = G2.r6.shortlist_by_rule(K512, m['q_codes'], m['g_codes'])
    rec = G2.r6._count_truth(sel, m['q_truth'])
    n = m['shortlist_queries']
    lens = np.zeros(n, dtype=np.int64)
    lab_parts, sc_parts = [], []
    ms = cnt = 0.0
    off = 0
    for start in range(0, n, a.chunk):
        cp = CHUNK_DIR / f'm{a.mode}_{start:05d}.npz'
        z = np.load(cp)
        L = len(z['lens'])
        lens[start:start + L] = z['lens']
        lab_parts.append(z['labels'])
        sc_parts.append(z['scores'])
        ms += float(z['ms_sum'])
        cnt += float(z['count'])
    offs = np.zeros(n + 1, dtype=np.int64)
    np.cumsum(lens, out=offs[1:])
    labels = np.concatenate(lab_parts)
    scores = np.concatenate(sc_parts)
    assert len(labels) == offs[-1] == len(scores)
    q_truth = m['q_truth']
    truth_pos = np.full(n, -1, dtype=np.int32)
    rec_arr = np.zeros(n, dtype=bool)
    for i in range(n):
        aa, bb = int(offs[i]), int(offs[i + 1])
        p = int(np.searchsorted(labels[aa:bb], int(q_truth[i])))
        if p < (bb - aa) and int(labels[aa + p]) == int(q_truth[i]):
            rec_arr[i] = True
            truth_pos[i] = p
    out = WORK / f'gen2_dump_k512_{a.mode}.npz'
    np.savez_compressed(str(out), labels=labels, scores=scores, offs=offs,
                        truth_pos=truth_pos, rec=rec_arr, q_truth=q_truth.astype(np.int32),
                        q_rate=m['q_rate'].astype(np.int8))
    print(f'assembled k512 mode {a.mode}: queries {n} pairs {int(offs[-1])} '
          f'fine_ms {ms / cnt:.3f} sel_mean {offs[-1] / n:.1f} '
          f'rec {int(rec_arr.sum())}/{n} ({E.pct(int(rec_arr.sum()), n)}%) '
          f'shortlist_recall {rec}/{n} ({E.pct(rec, n)}%) -> {out}', flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['dump', 'assemble'])
    ap.add_argument('--mode', type=int, required=True)
    ap.add_argument('--budget', type=int, default=240)
    ap.add_argument('--chunk', type=int, default=256)
    ap.add_argument('--workers', type=int, default=4)
    a = ap.parse_args()
    if a.cmd == 'dump':
        cmd_dump(a)
    else:
        cmd_assemble(a)


if __name__ == '__main__':
    main()
