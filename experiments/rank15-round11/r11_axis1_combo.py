#!/usr/bin/env python3
"""Round-11 axis 1 — follow-up combos on DEV (seg + Δbc, seg + bc6, higher β, L2).

Same split / z-fit protocol as r11_axis1_eval.py (dev labels choose, test labels
reported).  Explores whether combining the 3-segment bc with Δbc / token-mean bc
or extending the β range pushes whisper past 85%.  Writes results-axis1-combo.json.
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
    res = json.loads((HERE / 'results-axis1-gen2.json').read_text())
    st = G2.build_gen2_state()
    E.r4._attach_g1(st)
    labels = np.array(st['modes'][0]['labels'], dtype=np.int64)
    n_lab = len(labels)
    rng = np.random.default_rng(A1.SPLIT_SEED)
    perm = rng.permutation(n_lab)
    n_dev = int(round(A1.DEV_FRAC * n_lab))
    dev_lab = np.zeros(n_lab, dtype=bool)
    dev_lab[perm[:n_dev]] = True

    dumps = {}
    for rn, path_fmt in (('k256', str(pathlib.Path(R8) / 'work' / 'gen2_dump_k256_{m}.npz')),
                         ('k512', str(WORK / 'gen2_dump_k512_{m}.npz'))):
        for mode in (0, 1):
            z = np.load(path_fmt.format(m=mode))
            d = {k: z[k] for k in ('labels', 'scores', 'offs', 'truth_pos', 'rec', 'q_truth', 'q_rate')}
            E.prepare_dump(d, st['modes'][mode])
            dumps[(rn, mode)] = d
    qmask, pair_dev = {}, {}
    for mode in (0, 1):
        qt = st['modes'][mode]['q_truth']
        qmask[(mode, 'dev')] = dev_lab[qt]
        qmask[(mode, 'test')] = ~dev_lab[qt]
        for rn in ('k256', 'k512'):
            pair_dev[(rn, mode)] = np.repeat(qmask[(mode, 'dev')], np.diff(dumps[(rn, mode)]['offs']))

    fb = np.load(WORK / 'seg_feat_base.npz')
    fg = np.load(WORK / 'seg_feat_gen2.npz')
    f8_base = np.load(pathlib.Path(R8) / 'work' / 'feat_base.npz')['feat']
    f8_gen2 = np.load(pathlib.Path(R8) / 'work' / 'feat_gen2.npz')['feat']

    # raw trans / f3C (dev-fit z)
    zaux = {}
    for rn in ('k256', 'k512'):
        for mode in (0, 1):
            d = dumps[(rn, mode)]
            tr = E.r6.aux_vectors(mode, d['offs'], d['labels'])['trans_all'].astype(np.float32)
            f3, _ = G2.gen2_f3_pair_cost(mode, A1.F3_ANCHOR_IDX, d, f8_base, f8_gen2, labels)
            zaux[('trans', rn, mode)], _ = A1.z_from_dev(tr, pair_dev[(rn, mode)])
            zaux[('f3C', rn, mode)], _ = A1.z_from_dev(f3.astype(np.float32), pair_dev[(rn, mode)])
    print('aux z ready', round(time.time() - t0, 1), flush=True)

    # feature raw pair costs (k256 and k512) for selected families
    def get_pair_raw(rn, name, dist='l1'):
        out = {}
        for mode in (0, 1):
            if name == 'dur25_seg':
                b, g = fb['dur25_seg'][mode], fg['dur25_seg'][mode]
            elif name == 'dur25_delta':
                b, g = fb['dur25_delta'][mode], fg['dur25_delta'][mode]
            elif name == 'count3_seg':
                b, g = fb['count3_seg'][mode], fg['count3_seg'][mode]
            elif name == 'time3_seg':
                b, g = fb['time3_seg'][mode], fg['time3_seg'][mode]
            elif name == 'bc6':
                b, g = fb['bc'][mode], fg['bc'][mode]
            elif name == 'dur25_segdelta':
                b = np.concatenate([fb['dur25_seg'][mode], fb['dur25_delta'][mode]], axis=-1)
                g = np.concatenate([fg['dur25_seg'][mode], fg['dur25_delta'][mode]], axis=-1)
            else:
                raise ValueError(name)
            Zg, Zq = A1.gallery_z(b, g)
            if dist == 'l1':
                Cd = A1.dense_cost(Zg, Zq)
            else:  # squared L2 mean over dims
                nq, ng = Zq.shape[0], Zg.shape[0]
                Cd = np.empty((nq, ng), dtype=np.float32)
                for a in range(0, nq, 512):
                    bb = min(nq, a + 512)
                    Cd[a:bb] = ((Zq[a:bb, None, :] - Zg[None, :, :]) ** 2).mean(axis=2)
            raw = A1.gather_pairs(Cd, dumps[(rn, mode)])
            z, stt = A1.z_from_dev(raw, pair_dev[(rn, mode)])
            out[mode] = z
            del Cd, Zg, Zq
        return out

    FZ = {}
    for name, dist in [('dur25_seg', 'l1'), ('dur25_delta', 'l1'), ('count3_seg', 'l1'),
                       ('time3_seg', 'l1'), ('bc6', 'l1'), ('dur25_segdelta', 'l1'),
                       ('dur25_seg', 'l2')]:
        FZ[(name, dist)] = get_pair_raw('k256', name, dist)
    # k512 for the leading family
    FZ[('dur25_seg', 'l1__k512')] = get_pair_raw('k512', 'dur25_seg', 'l1')
    FZ[('dur25_delta', 'l1__k512')] = get_pair_raw('k512', 'dur25_delta', 'l1')
    FZ[('dur25_segdelta', 'l1__k512')] = get_pair_raw('k512', 'dur25_segdelta', 'l1')
    print('feat z ready', round(time.time() - t0, 1), flush=True)

    def ev_run(rn, terms_fn, split):
        per, masks = {}, {}
        for mode in (0, 1):
            terms = [(zaux[('trans', rn, mode)], BETA_TRANS), (zaux[('f3C', rn, mode)], BETA_F3)] + terms_fn(mode)
            o, mk = A1.eval_subset(dumps[(rn, mode)], st['modes'][mode], terms, qmask[(mode, split)])
            per[mode] = o
            masks[mode] = mk
        return A1.combined(per[0], per[1], masks[0], masks[1]), masks

    # candidates: list of (key, rn, term_specs) where term_specs = [(zkey, beta), ...] over FZ
    cands = []
    for b in (64, 96, 128, 192, 256, 384, 512):
        cands.append((f'dur25seg_b{b}', 'k256', [(('dur25_seg', 'l1'), b)]))
    for b in (64, 128, 256):
        for b2 in (8, 16, 32, 64, 128):
            cands.append((f'dur25seg_b{b}+delta_b{b2}', 'k256', [(('dur25_seg', 'l1'), b), (('dur25_delta', 'l1'), b2)]))
    for b in (64, 128, 256):
        for b2 in (8, 16, 32, 64):
            cands.append((f'dur25seg_b{b}+bc6_b{b2}', 'k256', [(('dur25_seg', 'l1'), b), (('bc6', 'l1'), b2)]))
    for b in (32, 64, 128, 256):
        cands.append((f'dur25seg_L2_b{b}', 'k256', [(('dur25_seg', 'l2'), b)]))
    for b in (64, 128, 256):
        cands.append((f'count3seg_b{b}+dur25seg_b{b}', 'k256',
                      [(('count3_seg', 'l1'), b), (('dur25_seg', 'l1'), b)]))
    # k512 combos
    for b in (128, 256):
        cands.append((f'K512_dur25seg_b{b}', 'k512', [(('dur25_seg', 'l1'), b)]))
    for b in (128, 256):
        for b2 in (16, 32, 64):
            cands.append((f'K512_dur25seg_b{b}+delta_b{b2}', 'k512',
                          [(('dur25_seg', 'l1'), b), (('dur25_delta', 'l1'), b2)]))

    out = {'schema': 'rank15-r11-axis1-combo-v1', 'dev_candidates': {}, 'chosen': {}, 'test': {}}
    best = None
    for key, rn, specs in cands:
        def tf(mode, specs=specs):
            return [(FZ[(nm, dist + ('__k512' if rn == 'k512' and dist in ('l1',) and (nm, dist + '__k512') in FZ else ''))][mode], b)
                    for (nm, dist), b in specs]
        # simpler: resolve z key
        def tf2(mode, specs=specs, rn=rn):
            arrs = []
            for (nm, dist), b in specs:
                zk = (nm, dist + '__k512') if rn == 'k512' else (nm, dist)
                arrs.append((FZ[zk][mode], b))
            return arrs
        dev_s, _ = ev_run(rn, tf2, 'dev')
        out['dev_candidates'][key] = dev_s
        score = (dev_s['top1_equiv_pct'], dev_s['whisper_equiv_pct'])
        if best is None or score > best[0]:
            best = (score, key, rn, specs)
        print(f'{key:34s} dev equiv {dev_s["top1_equiv_pct"]:.3f} n {dev_s["normal_equiv_pct"]:.2f} '
              f'w {dev_s["whisper_equiv_pct"]:.2f} [{time.time() - t0:.0f}s]', flush=True)

    _, key, rn, specs = best
    out['chosen'] = {'key': key, 'rule': rn, 'specs': [[list(s[0]), s[1]] for s in specs]}
    print('CHOSEN', key, flush=True)

    def tf_chosen(mode):
        arrs = []
        for (nm, dist), b in specs:
            zk = (nm, dist + '__k512') if rn == 'k512' else (nm, dist)
            arrs.append((FZ[zk][mode], b))
        return arrs

    t_s, masks_chosen = ev_run(rn, tf_chosen, 'test')
    int_s, masks_int = ev_run(rn, lambda mode: [], 'test')
    e_int = np.concatenate([masks_int[m]['equiv'] for m in (0, 1)])
    e_ch = np.concatenate([masks_chosen[m]['equiv'] for m in (0, 1)])
    out['test'] = {'chosen': t_s, 'integrated': int_s,
                   'paired_chosen_vs_integrated': A1.paired(e_int, e_ch)}

    # reference: full 13,024 with r8-convention z (all pairs) for chosen feature(s)
    # build z over all pairs for k256 families used
    def full_ref():
        per, mk = {}, {}
        for mode in (0, 1):
            terms = []
            tr = E.r6.aux_vectors(mode, dumps[('k256', mode)]['offs'], dumps[('k256', mode)]['labels'])['trans_all']
            f3, _ = G2.gen2_f3_pair_cost(mode, A1.F3_ANCHOR_IDX, dumps[('k256', mode)], f8_base, f8_gen2, labels)
            terms.append((((tr - tr.mean()) / (tr.std() + 1e-12)).astype(np.float32), BETA_TRANS))
            terms.append((((f3 - f3.mean()) / (f3.std() + 1e-12)).astype(np.float32), BETA_F3))
            for (nm, dist), b in specs:
                if nm == 'dur25_seg':
                    bb, gg = fb['dur25_seg'][mode], fg['dur25_seg'][mode]
                elif nm == 'dur25_delta':
                    bb, gg = fb['dur25_delta'][mode], fg['dur25_delta'][mode]
                else:
                    continue
                Zg, Zq = A1.gallery_z(bb, gg)
                Cd = A1.dense_cost(Zg, Zq)
                raw = A1.gather_pairs(Cd, dumps[('k256', mode)])
                z = ((raw - raw.mean()) / (raw.std() + 1e-12)).astype(np.float32)
                terms.append((z, b))
                del Cd, Zg, Zq
            o, masks, _ = E.evaluate(dumps[('k256', mode)], st['modes'][mode], terms)
            per[mode] = o
            mk[mode] = masks
        s = E.combine_modes(per, mk)
        return {k: s[k] for k in ('queries', 'top1_strict_pct', 'top1_equiv_pct', 'top5_equiv_pct')}, \
               {'normal': per[0]['top1_equiv_pct'], 'whisper': per[1]['top1_equiv_pct']}

    fr, frm = full_ref()
    out['full_set_r8_z_convention'] = {**fr, **frm}
    (HERE / 'results-axis1-combo.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('TEST chosen', json.dumps(t_s, ensure_ascii=False))
    print('TEST integrated', json.dumps(int_s, ensure_ascii=False))
    print('paired', json.dumps(out['test']['paired_chosen_vs_integrated']))
    print('FULL r8-z ref', json.dumps({**fr, **frm}, ensure_ascii=False))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
