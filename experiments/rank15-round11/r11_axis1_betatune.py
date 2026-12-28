#!/usr/bin/env python3
"""Round-11 axis 1 — dev-only joint beta tune: β_F3 × β_trans × β_seg (k512).

All three betas are selected on DEV (1628 labels); the single chosen point is
scored on TEST once.  Writes results-axis1-betatune.json.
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
import json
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
sys.path.insert(0, str(HERE))
import r8_gen2 as G2  # noqa: E402
import r8_eval as E  # noqa: E402
import r11_axis1_eval as A1  # noqa: E402


def main():
    t0 = time.time()
    st = G2.build_gen2_state()
    E.r4._attach_g1(st)
    labels = np.array(st['modes'][0]['labels'], dtype=np.int64)
    rng = np.random.default_rng(A1.SPLIT_SEED)
    perm = rng.permutation(len(labels))
    n_dev = int(round(A1.DEV_FRAC * len(labels)))
    dev_lab = np.zeros(len(labels), dtype=bool)
    dev_lab[perm[:n_dev]] = True
    dumps = {}
    for mode in (0, 1):
        z = np.load(str(WORK / f'gen2_dump_k512_{mode}.npz'))
        d = {k: z[k] for k in ('labels', 'scores', 'offs', 'truth_pos', 'rec', 'q_truth', 'q_rate')}
        E.prepare_dump(d, st['modes'][mode])
        dumps[mode] = d
    qmask, pair_dev = {}, {}
    for mode in (0, 1):
        qt = st['modes'][mode]['q_truth']
        qmask[(mode, 'dev')] = dev_lab[qt]
        qmask[(mode, 'test')] = ~dev_lab[qt]
        pair_dev[mode] = np.repeat(qmask[(mode, 'dev')], np.diff(dumps[mode]['offs']))

    f8_base = np.load(pathlib.Path(R8) / 'work' / 'feat_base.npz')['feat']
    f8_gen2 = np.load(pathlib.Path(R8) / 'work' / 'feat_gen2.npz')['feat']
    Z = {}
    for mode in (0, 1):
        d = dumps[mode]
        tr = E.r6.aux_vectors(mode, d['offs'], d['labels'])['trans_all'].astype(np.float32)
        f3, _ = G2.gen2_f3_pair_cost(mode, A1.F3_ANCHOR_IDX, d, f8_base, f8_gen2, labels)
        Z[('trans', mode)], _ = A1.z_from_dev(tr, pair_dev[mode])
        Z[('f3C', mode)], _ = A1.z_from_dev(f3.astype(np.float32), pair_dev[mode])
    fb = np.load(WORK / 'seg_feat_base.npz')
    fg = np.load(WORK / 'seg_feat_gen2.npz')
    for mode in (0, 1):
        Zg, Zq = A1.gallery_z(fb['dur25_seg'][mode], fg['dur25_seg'][mode])
        Cd = A1.dense_cost(Zg, Zq)
        raw = A1.gather_pairs(Cd, dumps[mode])
        Z[('seg', mode)], _ = A1.z_from_dev(raw, pair_dev[mode])
        del Cd, Zg, Zq
    print('costs ready', round(time.time() - t0, 1), flush=True)

    def ev(bt, bf, bs, split):
        per, masks = {}, {}
        for mode in (0, 1):
            terms = []
            if bt:
                terms.append((Z[('trans', mode)], bt))
            if bf:
                terms.append((Z[('f3C', mode)], bf))
            if bs:
                terms.append((Z[('seg', mode)], bs))
            o, mk = A1.eval_subset(dumps[mode], st['modes'][mode], terms, qmask[(mode, split)])
            per[mode] = o
            masks[mode] = mk
        return A1.combined(per[0], per[1], masks[0], masks[1]), masks

    out = {'schema': 'rank15-r11-axis1-betatune-v1', 'dev_grid': {}}
    best = None
    for bt in (2.0, 4.0, 8.0):
        for bf in (0.0, 32.0, 64.0, 96.0, 128.0, 192.0, 256.0):
            for bs in (96.0, 128.0, 160.0):
                s, _ = ev(bt, bf, bs, 'dev')
                key = f't{bt:g}_f{bf:g}_s{bs:g}'
                out['dev_grid'][key] = s
                if best is None or (s['top1_equiv_pct'], s['whisper_equiv_pct']) > best[0]:
                    best = ((s['top1_equiv_pct'], s['whisper_equiv_pct']), (bt, bf, bs))
    print('best dev', best, flush=True)
    bt, bf, bs = best[1]
    t_s, t_mk = ev(bt, bf, bs, 'test')
    int_s, int_mk = ev(4.0, 128.0, 0.0, 'test')
    e_int = np.concatenate([int_mk[m]['equiv'] for m in (0, 1)])
    e_ch = np.concatenate([t_mk[m]['equiv'] for m in (0, 1)])
    out['best_dev'] = {'trans': bt, 'f3': bf, 'seg': bs, 'dev': ev(bt, bf, bs, 'dev')[0], 'test': t_s,
                       'integrated_test': int_s,
                       'paired_test_vs_integrated': A1.paired(e_int, e_ch)}
    (HERE / 'results-axis1-betatune.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('TEST best', json.dumps(t_s, ensure_ascii=False))
    print('paired', json.dumps(out['best_dev']['paired_test_vs_integrated']))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
