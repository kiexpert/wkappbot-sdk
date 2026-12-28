#!/usr/bin/env python3
"""Round-11 axis 1 — 3-segment bc[1..6] + Δbc on gen2 (dev/test label-split).

Strict protocol:
  * 3,256 labels split 50/50 (label-disjoint, seed 20261228) into DEV (1,628
    labels = 6,512 queries across both modes) and TEST (1,628 labels = 6,512
    queries).  Every configuration / beta selection is made on DEV only.
  * z-standardisation of every auxiliary pair cost is fitted on DEV pairs only
    (mean/std of the raw pair cost over DEV queries' shortlist pairs) and the
    same stats are applied to TEST pairs.
  * Final numbers are reported on TEST labels only, paired McNemar vs the
    integrated baseline on the same TEST queries.

Features (from r11_feats.py, gallery z-stats from base 3,256 labels):
  bc6       token-mean bc[1..6]           (round-10 reference, 6)
  seg18     onset/vowel/coda segment bc   (18)
  delta12   vowel-onset, coda-vowel slope (12)
  segdelta  seg18 + delta12               (30)
  (four segment definitions: count3, time3, energy3, dur25)
  bc6+delta (18)

Shortlist rules: k256 (round-8 dumps, unchanged) and k512 (round-11 dumps).
Main DTW (r4_best) is untouched: final = r4_best + sum beta*z.

Also reproduces round-10 full-set reference numbers (r8 z convention) as a check.
Writes results-axis1-gen2.json.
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
import math
import pathlib
import sys
import time

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
R8 = str(EXP / 'rank15-round8')
R10 = str(EXP / 'rank15-round10')
for p in (R8, str(EXP / 'rank15-round5'), str(EXP / 'rank15-round6'),
          str(EXP / 'rank15-expansion')):
    sys.path.insert(0, p)
import r8_gen2 as G2  # noqa: E402
import r8_eval as E  # noqa: E402

SPLIT_SEED = 20261228
DEV_FRAC = 0.5
BETA_TRANS = 4.0
BETA_F3 = 128.0
BETAS = (2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0)
F3_ANCHOR_IDX = list(E.ANCHORS).index('C_onset01')


def mcnemar_p(g, l):
    n = g + l
    if n == 0:
        return 1.0
    k = min(g, l)
    s = sum(math.comb(n, i) for i in range(k + 1))
    logp = math.log(s) + math.log(2.0) - n * math.log(2.0)
    return 1.0 if logp >= 0 else math.exp(logp)


def paired(gain_masks_a, masks_b):
    """masks over test subset: arrays (both modes) -> gain/loss."""
    g = int((~gain_masks_a & masks_b).sum())
    l = int((gain_masks_a & ~masks_b).sum())
    return {'gain': g, 'loss': l, 'net': g - l, 'p_two_sided': float(f'{mcnemar_p(g, l):.4g}')}


def eval_subset(d, st_mode, aux_terms, qmask):
    """E.evaluate arithmetic, restricted to queries where qmask is True."""
    idxs = np.flatnonzero(qmask)
    offs, labels, base, tp, rec = d['offs'], d['labels'], d['scores'], d['truth_pos'], d['rec']
    inv_list = d['inv_list']
    n = len(idxs)
    strict_ok = np.zeros(n, dtype=bool)
    strict5 = np.zeros(n, dtype=bool)
    equiv_ok = np.zeros(n, dtype=bool)
    equiv5 = np.zeros(n, dtype=bool)
    for k, i in enumerate(idxs):
        a, b = int(offs[i]), int(offs[i + 1])
        sc = base[a:b].astype(np.float64)
        for z, beta in aux_terms:
            sc = sc + beta * z[a:b].astype(np.float64)
        if not rec[i]:
            continue
        p = int(tp[i])
        ts = sc[p]
        le_s = int((sc <= ts).sum())
        inv = inv_list[i]
        ncl = int(inv.max()) + 1
        cmin = np.full(ncl, np.inf)
        np.minimum.at(cmin, inv, sc)
        le_e = int((cmin <= cmin[inv[p]]).sum())
        strict_ok[k] = le_s == 1
        strict5[k] = le_s <= 5
        equiv_ok[k] = le_e == 1
        equiv5[k] = le_e <= 5
    out = {'queries': n,
           'top1_strict_pct': round(100.0 * strict_ok.mean(), 3),
           'top1_equiv_pct': round(100.0 * equiv_ok.mean(), 3),
           'top5_equiv_pct': round(100.0 * equiv5.mean(), 3),
           'top1_strict': int(strict_ok.sum()), 'top1_equiv': int(equiv_ok.sum()),
           'top5_equiv': int(equiv5.sum())}
    return out, {'strict': strict_ok, 'equiv': equiv_ok, 'equiv5': equiv5}


def combined(s0, s1, m0, m1):
    n = s0['queries'] + s1['queries']
    e = s0['top1_equiv'] + s1['top1_equiv']
    st = s0['top1_strict'] + s1['top1_strict']
    e5 = s0['top5_equiv'] + s1['top5_equiv']
    return {'queries': n,
            'top1_equiv_pct': round(100.0 * e / n, 3),
            'top1_strict_pct': round(100.0 * st / n, 3),
            'top5_equiv_pct': round(100.0 * e5 / n, 3),
            'normal_equiv_pct': s0['top1_equiv_pct'],
            'whisper_equiv_pct': s1['top1_equiv_pct'],
            'normal_strict_pct': s0['top1_strict_pct'],
            'whisper_strict_pct': s1['top1_strict_pct']}


def z_from_dev(raw, pair_dev_mask):
    v = raw[pair_dev_mask].astype(np.float64)
    mu, sd = float(v.mean()), float(v.std()) + 1e-12
    return ((raw.astype(np.float64) - mu) / sd).astype(np.float32), {'mean': round(mu, 6),
                                                                     'std': round(sd, 6)}


def dense_cost(Zg, Zq, B=512):
    nq, ng = Zq.shape[0], Zg.shape[0]
    C = np.empty((nq, ng), dtype=np.float32)
    for a in range(0, nq, B):
        b = min(nq, a + B)
        C[a:b] = np.abs(Zq[a:b, None, :] - Zg[None, :, :]).mean(axis=2)
    return C


def gallery_z(base_feat, q_feat):
    G = base_feat.astype(np.float64)
    mu, sd = G.mean(0), G.std(0)
    keep = sd > 1e-12
    Zg = ((G[:, keep] - mu[keep]) / sd[keep]).astype(np.float32)
    Q = q_feat.reshape(-1, q_feat.shape[-1]).astype(np.float64)
    Zq = ((Q[:, keep] - mu[keep]) / sd[keep]).astype(np.float32)
    return Zg, Zq


def gather_pairs(Cd, d):
    offs, labels = d['offs'], d['labels']
    out = np.empty(len(labels), dtype=np.float32)
    for i in range(len(d['rec'])):
        a, b = int(offs[i]), int(offs[i + 1])
        out[a:b] = Cd[i, labels[a:b]]
    return out


def main():
    t0 = time.time()
    st = G2.build_gen2_state()
    E.r4._attach_g1(st)
    labels = np.array(st['modes'][0]['labels'], dtype=np.int64)
    assert np.array_equal(labels, np.array(st['modes'][1]['labels'], dtype=np.int64))
    n_lab = len(labels)
    rng = np.random.default_rng(SPLIT_SEED)
    perm = rng.permutation(n_lab)
    n_dev = int(round(DEV_FRAC * n_lab))
    dev_lab = np.zeros(n_lab, dtype=bool)
    dev_lab[perm[:n_dev]] = True
    test_lab = ~dev_lab
    print('labels', n_lab, 'dev', int(dev_lab.sum()), 'test', int(test_lab.sum()), flush=True)

    # ---- load both shortlist rule dumps ----
    dumps = {}
    for rn, path_fmt in (('k256', str(pathlib.Path(R8) / 'work' / 'gen2_dump_k256_{m}.npz')),
                         ('k512', str(WORK / 'gen2_dump_k512_{m}.npz'))):
        for mode in (0, 1):
            z = np.load(path_fmt.format(m=mode))
            d = {k: z[k] for k in ('labels', 'scores', 'offs', 'truth_pos', 'rec', 'q_truth', 'q_rate')}
            assert np.array_equal(d['q_truth'], st['modes'][mode]['q_truth'])
            assert np.array_equal(d['q_rate'], st['modes'][mode]['q_rate'])
            E.prepare_dump(d, st['modes'][mode])
            dumps[(rn, mode)] = d
            print(rn, 'mode', mode, 'queries', len(d['rec']), 'pairs', int(d['offs'][-1]),
                  'rec', int(d['rec'].sum()), round(time.time() - t0, 1), 's', flush=True)

    # dev / test query masks
    qmask = {}
    pair_dev = {}
    for mode in (0, 1):
        qt = st['modes'][mode]['q_truth']
        qmask[(mode, 'dev')] = dev_lab[qt]
        qmask[(mode, 'test')] = test_lab[qt]
        for rn in ('k256', 'k512'):
            d = dumps[(rn, mode)]
            lens = np.diff(d['offs'])
            pair_dev[(rn, mode)] = np.repeat(qmask[(mode, 'dev')], lens)

    # ---- raw auxiliary pair costs: trans, F3C, and feature families ----
    feat_base = np.load(WORK / 'seg_feat_base.npz')
    feat_gen2 = np.load(WORK / 'seg_feat_gen2.npz')
    assert np.array_equal(feat_base['labels'], labels) and np.array_equal(feat_gen2['labels'], labels)
    # reference check: r11 bc == round-10 vocoder bc
    voc_b = np.load(R10 + '/work/voc_feat_base.npz')
    voc_g = np.load(R10 + '/work/voc_feat_gen2.npz')
    chk_b = float(np.abs(voc_b['feat'][:, :, :6] - feat_base['bc']).max())
    chk_g = float(np.abs(voc_g['feat'][:, :, :, :6] - feat_gen2['bc']).max())
    print('bc == r10 vocoder bc max|diff|', chk_b, chk_g, flush=True)

    raw = {}   # (auxname, rule, mode) -> raw pair cost
    for rn in ('k256', 'k512'):
        for mode in (0, 1):
            d = dumps[(rn, mode)]
            raw[('trans', rn, mode)] = E.r6.aux_vectors(mode, d['offs'], d['labels'])['trans_all'].astype(np.float32)
            fb = np.load(pathlib.Path(R8) / 'work' / 'feat_base.npz')['feat'] if rn == 'k256' else None
            # (feat arrays loaded once below)
        print('trans raw', rn, round(time.time() - t0, 1), 's', flush=True)

    f8_base = np.load(pathlib.Path(R8) / 'work' / 'feat_base.npz')['feat']
    f8_gen2 = np.load(pathlib.Path(R8) / 'work' / 'feat_gen2.npz')['feat']
    for rn in ('k256', 'k512'):
        for mode in (0, 1):
            d = dumps[(rn, mode)]
            cpair, _ = G2.gen2_f3_pair_cost(mode, F3_ANCHOR_IDX, d, f8_base, f8_gen2, labels)
            raw[('f3C', rn, mode)] = cpair.astype(np.float32)
        print('f3C raw', rn, round(time.time() - t0, 1), 's', flush=True)

    # reproduce round-10 reference (full set, r8 convention z on all pairs)
    r8z = {mode: np.load(str(pathlib.Path(R8) / 'work' / f'gen2_auxz_k256_{mode}.npz')) for mode in (0, 1)}

    def z_all(raw_arr):
        mu, sd = float(raw_arr.mean()), float(raw_arr.std()) + 1e-12
        return ((raw_arr - mu) / sd).astype(np.float32)

    def full_eval(terms_by_mode):
        m, mk = {}, {}
        for mode in (0, 1):
            o, masks, _ = E.evaluate(dumps[('k256', mode)], st['modes'][mode], terms_by_mode(mode))
            m[mode] = o
            mk[mode] = masks
        s = E.combine_modes(m, mk)
        return {k: s[k] for k in ('queries', 'top1_strict_pct', 'top1_equiv_pct', 'top5_equiv_pct')}, \
               {'normal': m[0]['top1_equiv_pct'], 'whisper': m[1]['top1_equiv_pct']}

    base_full, bm_full = full_eval(lambda mode: ())
    int_full, im_full = full_eval(lambda mode: ((r8z[mode]['trans_all'], BETA_TRANS),
                                                (r8z[mode]['f3:C_onset01'], BETA_F3)))
    res = {'schema': 'rank15-r11-axis1-gen2-v1',
           'protocol': {'split_seed': SPLIT_SEED, 'dev_fraction': DEV_FRAC,
                        'dev_labels': int(dev_lab.sum()), 'test_labels': int(test_lab.sum()),
                        'dev_queries': int(sum(qmask[(m, 'dev')].sum() for m in (0, 1))),
                        'test_queries': int(sum(qmask[(m, 'test')].sum() for m in (0, 1))),
                        'note': 'dev/test split by label codepoint; beta selected on dev only; z-stats '
                                'fitted on dev pairs only and applied to test pairs; final = r4_best DTW '
                                '+ sum beta*z; DTW unchanged'},
           'full_set_reproduction': {'k256_r4_best': {**base_full, **bm_full},
                                     'k256_integrated_trans4_f3C128': {**int_full, **im_full}},
           'dev_sweep': {}, 'test': {}, 'k512': {}}
    print('full check r4_best', base_full['top1_equiv_pct'], 'integrated', int_full['top1_equiv_pct'],
          im_full, flush=True)

    # family definitions: (name, getter from feat npz)
    def fam_arrays(fam):
        if fam == 'bc6':
            return feat_base['bc'], feat_gen2['bc']
        sp, kind = fam.split(':')
        if kind == 'seg':
            return feat_base[sp + '_seg'], feat_gen2[sp + '_seg']
        if kind == 'delta':
            return feat_base[sp + '_delta'], feat_gen2[sp + '_delta']
        if kind == 'segdelta':
            return (np.concatenate([feat_base[sp + '_seg'], feat_base[sp + '_delta']], axis=-1),
                    np.concatenate([feat_gen2[sp + '_seg'], feat_gen2[sp + '_delta']], axis=-1))
        if kind == 'bcdelta':
            return (np.concatenate([feat_base['bc'], feat_base[sp + '_delta']], axis=-1),
                    np.concatenate([feat_gen2['bc'], feat_gen2[sp + '_delta']], axis=-1))
        if kind == 'onset':
            return feat_base[sp + '_seg'][..., 0:6], feat_gen2[sp + '_seg'][..., 0:6]
        if kind == 'vowel':
            return feat_base[sp + '_seg'][..., 6:12], feat_gen2[sp + '_seg'][..., 6:12]
        if kind == 'coda':
            return feat_base[sp + '_seg'][..., 12:18], feat_gen2[sp + '_seg'][..., 12:18]
        raise ValueError(fam)

    # z arrays for trans/F3 (dev-fit) for both rules
    zaux = {}
    for rn in ('k256', 'k512'):
        for mode in (0, 1):
            for an in ('trans', 'f3C'):
                z, stt = z_from_dev(raw[(an, rn, mode)], pair_dev[(rn, mode)])
                zaux[(an, rn, mode)] = z
                res.setdefault('z_stats', {}).setdefault(f'{an}|{rn}|m{mode}', stt)

    def eval_rule(rn, fam_z_by_mode, betas_list):
        """evaluate integrated baseline + feature beta list on dev & test for both modes."""
        out = {}
        for split in ('dev', 'test'):
            # integrated baseline
            per = {}
            masks = {}
            for mode in (0, 1):
                terms = ((zaux[('trans', rn, mode)], BETA_TRANS), (zaux[('f3C', rn, mode)], BETA_F3))
                o, mk = eval_subset(dumps[(rn, mode)], st['modes'][mode], terms, qmask[(mode, split)])
                per[mode] = o
                masks[mode] = mk
            out[split] = {'integrated': combined(per[0], per[1], masks[0], masks[1]),
                          'integrated_masks': masks}
            for beta in betas_list:
                per = {}
                masks = {}
                for mode in (0, 1):
                    terms = ((zaux[('trans', rn, mode)], BETA_TRANS),
                             (zaux[('f3C', rn, mode)], BETA_F3),
                             (fam_z_by_mode[mode], beta))
                    o, mk = eval_subset(dumps[(rn, mode)], st['modes'][mode], terms, qmask[(mode, split)])
                    per[mode] = o
                    masks[mode] = mk
                out[split][beta] = combined(per[0], per[1], masks[0], masks[1])
                out[split][f'beta{beta}'] = masks
        return out

    # choose feature families to sweep on dev (k256)
    families = ['bc6']
    for sp in ('count3', 'time3', 'energy3', 'dur25'):
        families += [f'{sp}:onset', f'{sp}:coda', f'{sp}:seg', f'{sp}:delta', f'{sp}:segdelta']
    # keep the sweep bounded: onset/vowel/coda only for count3 & time3 checked separately later
    sweep_families = ['bc6']
    for sp in ('count3', 'time3', 'energy3', 'dur25'):
        sweep_families += [f'{sp}:seg', f'{sp}:delta', f'{sp}:segdelta', f'{sp}:bcdelta']
    print('sweeping dev families', len(sweep_families), flush=True)

    dev_best = {}
    for fam in sweep_families:
        fb, fg = fam_arrays(fam)
        fam_z = {}
        for mode in (0, 1):
            Zg, Zq = gallery_z(fb[mode], fg[mode])
            Cd = dense_cost(Zg, Zq)
            cpair = gather_pairs(Cd, dumps[('k256', mode)])
            fam_z[mode], stt = z_from_dev(cpair, pair_dev[('k256', mode)])
            res.setdefault('z_stats', {})[f'{fam}|k256|m{mode}'] = stt
            del Cd, Zg, Zq
        ev = eval_rule('k256', fam_z, BETAS)
        fam_res = {'dev': {str(b): ev['dev'][b] for b in BETAS},
                   'test': {str(b): ev['test'][b] for b in BETAS}}
        best_b = max(BETAS, key=lambda b: (ev['dev'][b]['top1_equiv_pct'], ev['dev'][b]['whisper_equiv_pct']))
        fam_res['best_dev_beta'] = best_b
        fam_res['dev_best'] = ev['dev'][best_b]
        fam_res['test_at_dev_best'] = ev['test'][best_b]
        res['dev_sweep'][fam] = fam_res
        dev_best[fam] = (best_b, ev)
        print(f'{fam:22s} dev integrated {ev["dev"]["integrated"]["top1_equiv_pct"]:.3f} '
              f'best b{best_b:g} dev {ev["dev"][best_b]["top1_equiv_pct"]:.3f} '
              f'(n {ev["dev"][best_b]["normal_equiv_pct"]:.2f} w {ev["dev"][best_b]["whisper_equiv_pct"]:.2f}) '
              f'test {ev["test"][best_b]["top1_equiv_pct"]:.3f} '
              f'(n {ev["test"][best_b]["normal_equiv_pct"]:.2f} w {ev["test"][best_b]["whisper_equiv_pct"]:.2f}) '
              f'[{time.time() - t0:.0f}s]', flush=True)
        (HERE / 'results-axis1-gen2.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
        # free scratch masks (keep only compact summaries)
        for split in ('dev', 'test'):
            for key in [k for k in ev[split] if k not in ('integrated',) and isinstance(k, str) and (k.startswith('beta') or k == 'integrated_masks')]:
                ev[split].pop(key, None)

    # ---- pick overall dev-best family (by dev overall equiv, tie -> whisper) ----
    best_fam = max(sweep_families, key=lambda f: (res['dev_sweep'][f]['dev_best']['top1_equiv_pct'],
                                                  res['dev_sweep'][f]['dev_best']['whisper_equiv_pct']))
    best_beta = res['dev_sweep'][best_fam]['best_dev_beta']
    print('chosen family', best_fam, 'beta', best_beta, flush=True)

    # final TEST comparison with masks for McNemar (recompute chosen + integrated)
    fb, fg = fam_arrays(best_fam)
    fam_z = {}
    for mode in (0, 1):
        Zg, Zq = gallery_z(fb[mode], fg[mode])
        Cd = dense_cost(Zg, Zq)
        cpair = gather_pairs(Cd, dumps[('k256', mode)])
        fam_z[mode], _ = z_from_dev(cpair, pair_dev[('k256', mode)])
        del Cd, Zg, Zq

    def test_eval(rn, fam_z_map, beta):
        out = {}
        for tag, with_feat in (('integrated', False), ('chosen', True)):
            per, masks = {}, {}
            for mode in (0, 1):
                terms = ((zaux[('trans', rn, mode)], BETA_TRANS), (zaux[('f3C', rn, mode)], BETA_F3))
                if with_feat:
                    terms = terms + ((fam_z_map[mode], beta),)
                o, mk = eval_subset(dumps[(rn, mode)], st['modes'][mode], terms, qmask[(mode, 'test')])
                per[mode] = o
                masks[mode] = mk
            out[tag] = combined(per[0], per[1], masks[0], masks[1])
            out[tag + '_masks'] = masks
        # r4_best baseline on test
        per, masks = {}, {}
        for mode in (0, 1):
            o, mk = eval_subset(dumps[(rn, mode)], st['modes'][mode], (), qmask[(mode, 'test')])
            per[mode] = o
            masks[mode] = mk
        out['r4_best'] = combined(per[0], per[1], masks[0], masks[1])
        out['r4_best_masks'] = masks
        e_int = np.concatenate([out['integrated_masks'][m]['equiv'] for m in (0, 1)])
        e_ch = np.concatenate([out['chosen_masks'][m]['equiv'] for m in (0, 1)])
        e_r4 = np.concatenate([out['r4_best_masks'][m]['equiv'] for m in (0, 1)])
        out['paired_chosen_vs_integrated'] = paired(e_int, e_ch)
        out['paired_chosen_vs_r4_best'] = paired(e_r4, e_ch)
        out['paired_integrated_vs_r4_best'] = paired(e_r4, e_int)
        for k in ('chosen_masks', 'integrated_masks', 'r4_best_masks'):
            out.pop(k)
        return out

    # also add k256: chosen for each of the top families (per mode masks not needed)
    res['test']['k256'] = test_eval('k256', fam_z, best_beta)
    res['chosen'] = {'family': best_fam, 'beta': best_beta}

    # ---- k512 comparison ----
    # feature z for k512 (recompute dense from same family; gather over k512 pairs)
    fam_z512 = {}
    for mode in (0, 1):
        Zg, Zq = gallery_z(fb[mode], fg[mode])
        Cd = dense_cost(Zg, Zq)
        cpair = gather_pairs(Cd, dumps[('k512', mode)])
        fam_z512[mode], stt = z_from_dev(cpair, pair_dev[('k512', mode)])
        res['z_stats'][f'{best_fam}|k512|m{mode}'] = stt
        del Cd, Zg, Zq

    res['k512']['test'] = test_eval('k512', fam_z512, best_beta)
    # shortlist recall comparison
    for rn in ('k256', 'k512'):
        res['k512'][f'{rn}_recall'] = {
            'mode0': [int(dumps[(rn, 0)]['rec'].sum()), len(dumps[(rn, 0)]['rec'])],
            'mode1': [int(dumps[(rn, 1)]['rec'].sum()), len(dumps[(rn, 1)]['rec'])],
            'mean_sel_mode0': round(float(dumps[(rn, 0)]['offs'][-1] / len(dumps[(rn, 0)]['rec'])), 1),
            'mean_sel_mode1': round(float(dumps[(rn, 1)]['offs'][-1] / len(dumps[(rn, 1)]['rec'])), 1),
            'test_mode0_recall': [int(dumps[(rn, 0)]['rec'][qmask[(0, 'test')]].sum()),
                                  int(qmask[(0, 'test')].sum())],
            'test_mode1_recall': [int(dumps[(rn, 1)]['rec'][qmask[(1, 'test')]].sum()),
                                  int(qmask[(1, 'test')].sum())],
        }
    # which k256-missed queries does k512 recover (full set)
    rec256 = np.concatenate([dumps[('k256', m)]['rec'] for m in (0, 1)])
    rec512 = np.concatenate([dumps[('k512', m)]['rec'] for m in (0, 1)])
    res['k512']['recovered_queries'] = int((~rec256 & rec512).sum())
    res['k512']['lost_queries'] = int((rec256 & ~rec512).sum())

    (HERE / 'results-axis1-gen2.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print('TEST k256 chosen', json.dumps(res['test']['k256']['chosen'], ensure_ascii=False))
    print('TEST k256 integrated', json.dumps(res['test']['k256']['integrated'], ensure_ascii=False))
    print('paired', json.dumps(res['test']['k256']['paired_chosen_vs_integrated']))
    print('TEST k512 chosen', json.dumps(res['k512']['test']['chosen'], ensure_ascii=False))
    print('k512 recall', json.dumps({k: v for k, v in res['k512'].items() if k != 'test'}, ensure_ascii=False))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
