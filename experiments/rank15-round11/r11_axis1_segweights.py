#!/usr/bin/env python3
"""Round-11 axis 1 — dev-only check: per-segment betas & finer β grid (k512).

dur25 split segment bc[1..6] treated as three separate 6-dim aux costs
(onset / vowel / coda) with independent betas; plus a finer beta grid for the
single 18-dim cost.  DEV only for selection; best candidate re-scored on TEST.
Writes results-axis1-segweights.json.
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

BETA_TRANS = 4.0
BETA_F3 = 128.0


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
    zaux = {}
    for mode in (0, 1):
        d = dumps[mode]
        tr = E.r6.aux_vectors(mode, d['offs'], d['labels'])['trans_all'].astype(np.float32)
        f3, _ = G2.gen2_f3_pair_cost(mode, A1.F3_ANCHOR_IDX, d, f8_base, f8_gen2, labels)
        zaux[('trans', mode)], _ = A1.z_from_dev(tr, pair_dev[mode])
        zaux[('f3C', mode)], _ = A1.z_from_dev(f3.astype(np.float32), pair_dev[mode])

    fb = np.load(WORK / 'seg_feat_base.npz')
    fg = np.load(WORK / 'seg_feat_gen2.npz')

    def cost_for(mode, part):
        if part == 'all':
            b, g = fb['dur25_seg'][mode], fg['dur25_seg'][mode]
        else:
            i = ('onset', 'vowel', 'coda').index(part)
            b, g = fb['dur25_seg'][mode][..., i * 6:(i + 1) * 6], fg['dur25_seg'][mode][..., i * 6:(i + 1) * 6]
        Zg, Zq = A1.gallery_z(b, g)
        Cd = A1.dense_cost(Zg, Zq)
        raw = A1.gather_pairs(Cd, dumps[mode])
        z, _ = A1.z_from_dev(raw, pair_dev[mode])
        return z

    Z = {part: {mode: cost_for(mode, part) for mode in (0, 1)}
         for part in ('all', 'onset', 'vowel', 'coda')}
    print('costs ready', round(time.time() - t0, 1), flush=True)

    def ev(terms_by_mode, split):
        per, masks = {}, {}
        for mode in (0, 1):
            terms = [(zaux[('trans', mode)], BETA_TRANS), (zaux[('f3C', mode)], BETA_F3)] + terms_by_mode(mode)
            o, mk = A1.eval_subset(dumps[mode], st['modes'][mode], terms, qmask[(mode, split)])
            per[mode] = o
            masks[mode] = mk
        return A1.combined(per[0], per[1], masks[0], masks[1]), masks

    out = {'schema': 'rank15-r11-axis1-segweights-v1', 'beta_grid': {}, 'per_segment': {}}
    best = None
    for b in (64, 96, 112, 128, 144, 160, 192, 224):
        s, _ = ev(lambda m, b=b: [(Z['all'][m], b)], 'dev')
        out['beta_grid'][str(b)] = s
        if best is None or (s['top1_equiv_pct'], s['whisper_equiv_pct']) > best[0]:
            best = ((s['top1_equiv_pct'], s['whisper_equiv_pct']), ('grid', b))
        print(f'grid b{b}: dev {s["top1_equiv_pct"]:.3f} w {s["whisper_equiv_pct"]:.2f}', flush=True)
    for bo in (0, 32, 64, 96, 128):
        for bv in (32, 64, 96, 128):
            for bc in (32, 64, 96, 128, 192):
                s, _ = ev(lambda m, bo=bo, bv=bv, bc=bc: [(Z['onset'][m], bo), (Z['vowel'][m], bv), (Z['coda'][m], bc)], 'dev')
                key = f'o{bo}_v{bv}_c{bc}'
                out['per_segment'][key] = s
                if (s['top1_equiv_pct'], s['whisper_equiv_pct']) > best[0]:
                    best = ((s['top1_equiv_pct'], s['whisper_equiv_pct']), ('per', (bo, bv, bc)))
    print('best dev', best, flush=True)
    # test the best
    kind, spec = best[1]
    if kind == 'grid':
        tf = lambda m: [(Z['all'][m], spec)]
    else:
        bo, bv, bc = spec
        tf = lambda m: [(Z['onset'][m], bo), (Z['vowel'][m], bv), (Z['coda'][m], bc)]
    t_s, t_mk = ev(tf, 'test')
    out['best_dev'] = {'kind': kind, 'spec': spec, 'dev': ev(tf, 'dev')[0], 'test': t_s}
    (HERE / 'results-axis1-segweights.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('TEST best', json.dumps(t_s, ensure_ascii=False))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
