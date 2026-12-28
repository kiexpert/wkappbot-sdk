#!/usr/bin/env python3
"""Rank15 round-8 analysis: cumulative table with paired McNemar (marginal and
vs baseline), flip-overlap (additive vs redundant), per-speed / per-subset
breakdowns, and onset/vowel/coda error decomposition with predictions.

Reads r8-g1-results.json / r8-gen2-results.json + mask npz + aux caches, and
recomputes predictions only for the decomposition configurations.
Writes r8-analysis.json.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round5', 'rank15-round6', 'rank15-round7', 'rank15-round8/work/r8_base.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)
import json
import pathlib
import sys

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
import r8_eval as E  # noqa: E402

MODES = E.MODES
ANCHORS = E.ANCHORS
RULES = ('k96', 'k192', 'k256')


def load_masks(path):
    z = np.load(str(path))
    return {k: z[k] for k in z.files}


def paired_sets(a, b):
    g = l = 0
    for mode in (0, 1):
        aa = a[f'm{mode}']
        bb = b[f'm{mode}']
        g += int((~aa & bb).sum())
        l += int((aa & ~bb).sum())
    return {'gain': g, 'loss': l, 'net': g - l, 'p_two_sided': float(f'{E.mcnemar_p(g, l):.4g}')}


def get_masks(mask_store, key, metric='equiv'):
    return {f'm{m}': mask_store[f'{key}|m{m}|{metric}'] for m in (0, 1)}


def analyze_track(tag, res_path, masks_path, out, masks, baseline_key='baseline_k256'):
    res = json.loads(res_path.read_text())
    c = res['configs']
    out[tag] = {'definition': res.get('definition'), 'dataset': res.get('dataset')}
    # cumulative table on k256 (and k96)
    rows = {}
    for rn in RULES:
        for k in (f'baseline_{rn}',):
            if k in c:
                rows[k] = c[k]
    for rn in RULES:
        k = f'{rn}_trans_b4.0'
        if k in c:
            rows[k] = c[k]
    for an in ANCHORS:
        for rn in ('k96', 'k256'):
            for b in (4.0, 16.0, 64.0, 128.0):
                k = f'{rn}_f3_{an}_b{b}'
                if k in c:
                    rows[k] = c[k]
                k2 = f'{rn}_trans_b4_f3_{an}_b{b}'
                if k2 in c:
                    rows[k2] = c[k2]
    out[tag]['configs_present'] = len(c)

    # marginal paired tests vs 6th-best (k256+trans b4) and vs baseline k256
    marg = {}
    base256 = get_masks(masks, 'baseline_k256', 'equiv')
    base256s = get_masks(masks, 'baseline_k256', 'strict')
    t4 = get_masks(masks, 'k256_trans_b4.0', 'equiv')
    t4s = get_masks(masks, 'k256_trans_b4.0', 'strict')
    for key in c:
        if not key.startswith('k256_'):
            continue
        if key == 'baseline_k256':
            continue
        if f'{key}|m0|equiv' not in masks:
            continue
        me = get_masks(masks, key, 'equiv')
        ms = get_masks(masks, key, 'strict')
        ent = {'vs_baseline_k256_equiv': paired_sets(base256, me),
               'vs_baseline_k256_strict': paired_sets(base256s, ms),
               'equiv_pct': c[key]['top1_equiv_pct'], 'strict_pct': c[key]['top1_strict_pct']}
        if key.startswith('k256_trans_b4_f3_'):
            ent['marginal_vs_k256_trans_b4_equiv'] = paired_sets(t4, me)
            ent['marginal_vs_k256_trans_b4_strict'] = paired_sets(t4s, ms)
        if key.startswith('k256_f3_'):
            ent['marginal_vs_k256_baseline_equiv'] = paired_sets(base256, me)
        marg[key] = ent
    out[tag]['marginal'] = marg

    # additive vs redundant: flip-set overlap of trans-only and F3-only (both vs baseline k256)
    overlap = {}
    for an in ANCHORS:
        for b in (4.0, 16.0, 64.0):
            kf = f'k256_f3_{an}_b{b}'
            kc = f'k256_trans_b4_f3_{an}_b{b}'
            if kf not in c or kc not in c:
                continue
            f_m = get_masks(masks, kf, 'equiv')
            c_m = get_masks(masks, kc, 'equiv')
            d = {}
            for mode in (0, 1):
                base = base256[f'm{mode}']
                tr = t4[f'm{mode}']
                fx = f_m[f'm{mode}']
                cb = c_m[f'm{mode}']
                fixed_tr = (~base) & tr
                fixed_fx = (~base) & fx
                fixed_cb = (~base) & cb
                d[MODES[mode]] = {
                    'trans_fixed': int(fixed_tr.sum()), 'f3_fixed': int(fixed_fx.sum()),
                    'both_fixed': int((fixed_tr & fixed_fx).sum()),
                    'combo_fixed': int(fixed_cb.sum()),
                    'f3_only_new_over_trans': int((~base & ~tr & fx).sum()),
                    'trans_only_new_over_f3': int((~base & ~fx & tr).sum()),
                    'combo_broken_vs_base': int((base & ~cb).sum()),
                }
            overlap[f'{an}_b{b}'] = d
    out[tag]['flip_overlap_vs_baseline_k256'] = overlap

    # gen2 per-speed breakdown from masks (query order label-major, speed-minor)
    if 'speeds_wpm' in res:
        speeds = {}
        for key in c:
            if f'{key}|m0|equiv' not in masks:
                continue
            if not (key.startswith('baseline_') or key.endswith('_trans_b4.0')
                    or '_f3_' in key):
                continue
            sp = {}
            for mode in (0, 1):
                for si, sname in enumerate(res['speeds_wpm']):
                    idx = np.arange(len(masks[f'{key}|m{mode}|equiv'])) % 2 == si
                    sp[f'{MODES[mode]}_{sname}'] = {
                        'equiv_pct': round(100.0 * float(masks[f'{key}|m{mode}|equiv'][idx].mean()), 3),
                        'strict_pct': round(100.0 * float(masks[f'{key}|m{mode}|strict'][idx].mean()), 3)}
            speeds[key] = sp
        out[tag]['by_speed'] = speeds
    return res, masks


def odd_subset(masks_key, mask_store, subset_mask_mode):
    pass


def _add_baseline_masks(masks, st, dumps, rules):
    for rn in rules:
        for mode in (0, 1):
            o, mk, _ = E.evaluate(dumps[mode][rn], st['modes'][mode], ())
            for k in ('strict', 'equiv', 'strict5', 'equiv5'):
                masks[f'baseline_{rn}|m{mode}|{k}'] = mk[k]
    return masks


def main():
    out = {}
    # ---- G1 state / dumps / aux caches (needed for baseline masks + decomposition)
    st = E.build_full_state()
    E.r4._attach_g1(st)
    dumps_g1 = {}
    for mode in (0, 1):
        dumps_g1[mode] = {}
        for rn, pf in (('k96', 'b_dump'), ('k192', 'b_dump_a_k192'), ('k256', 'b_dump_a_k256')):
            d = E.load_dump(pf, mode, st['modes'][mode])
            E.prepare_dump(d, st['modes'][mode])
            dumps_g1[mode][rn] = d
    aux_g1 = {}
    for rn in RULES:
        aux_g1[rn] = {}
        for mode in (0, 1):
            zz = np.load(str(WORK / f'auxz_{rn}_{mode}.npz'))
            aux_g1[rn][mode] = {k: zz[k] for k in zz.files}
    masks_g1 = load_masks(WORK / 'r8-masks.npz')
    masks_g1 = _add_baseline_masks(masks_g1, st, dumps_g1, RULES)

    # ---- gen2 state
    g2 = __import__('r8_gen2')
    st2 = g2.build_gen2_state()
    E.r4._attach_g1(st2)
    dumps_g2 = {}
    for mode in (0, 1):
        dumps_g2[mode] = {rn: g2.load_gen2_dump(rn, mode, st2['modes'][mode]) for rn in RULES}
    aux_g2 = {}
    for rn in RULES:
        aux_g2[rn] = {}
        for mode in (0, 1):
            zz = np.load(str(WORK / f'gen2_auxz_{rn}_{mode}.npz'))
            aux_g2[rn][mode] = {k: zz[k] for k in zz.files}
    masks_g2 = load_masks(WORK / 'r8-gen2-masks.npz')
    masks_g2 = _add_baseline_masks(masks_g2, st2, dumps_g2, RULES)

    res_g1, masks_g1 = analyze_track('g1_atempo_leak', HERE / 'r8-g1-results.json',
                                     WORK / 'r8-masks.npz', out, masks_g1)
    res_g2, masks_g2 = analyze_track('gen2_independent', HERE / 'r8-gen2-results.json',
                                     WORK / 'r8-gen2-masks.npz', out, masks_g2)

    # ---------------- decompositions (predictions recomputed) ----------------
    decomp_cfg = {
        'g1': ('k96', ['baseline_k256', 'k256_trans_b4.0', 'k256_f3_C_onset01_b16.0',
                       'k256_trans_b4_f3_C_onset01_b4.0', 'k256_trans_b4_f3_C_onset01_b16.0',
                       'k256_trans_b4_f3_C_onset01_b128.0', 'baseline_k96']),
        'gen2': ('k96', ['baseline_k256', 'k256_trans_b4.0', 'k256_f3_C_onset01_b16.0',
                         'k256_trans_b4_f3_C_onset01_b4.0', 'k256_trans_b4_f3_C_onset01_b16.0',
                         'k256_trans_b4_f3_C_onset01_b64.0', 'k256_trans_b4_f3_C_onset01_b128.0',
                         'k256_trans_b4_f3_L0_zerobase_b8.0', 'base' if False else 'baseline_k96']),
    }

    def parse_key(key):
        if key == 'baseline_k96' or key == 'baseline_k256':
            return key.split('_')[1], None
        parts = key.split('_')
        rn = parts[0]
        if key.startswith(f'{rn}_trans_b4_f3_'):
            rest = key[len(f'{rn}_trans_b4_f3_'):]
            an, b = rest.rsplit('_b', 1)
            return rn, ('combo', an, float(b))
        if key.startswith(f'{rn}_f3_'):
            rest = key[len(f'{rn}_f3_'):]
            an, b = rest.rsplit('_b', 1)
            return rn, ('f3', an, float(b))
        if key.startswith(f'{rn}_trans_b'):
            b = key[len(f'{rn}_trans_b'):]
            return rn, ('trans', float(b))
        return rn, None

    def run_pred_g1(key):
        rn, spec = parse_key(key)
        disp = 'baseline_k256' if key == 'baseline_k256' else None
        m, preds = {}, {}
        for mode in (0, 1):
            d = dumps_g1[mode][rn]
            terms = ()
            if spec is not None:
                if spec[0] == 'trans':
                    terms = ((aux_g1[rn][mode]['trans_all'], spec[1]),)
                elif spec[0] == 'f3':
                    terms = ((aux_g1[rn][mode][f'f3:{spec[1]}'], spec[2]),)
                else:
                    terms = ((aux_g1[rn][mode]['trans_all'], 4.0),
                             (aux_g1[rn][mode][f'f3:{spec[1]}'], spec[2]))
            o, masks, pr = E.evaluate(d, st['modes'][mode], terms, want_pred=True)
            m[mode] = o
            preds[mode] = pr
        return m, preds

    decomp = {'g1': {}, 'gen2': {}}
    for key in dict.fromkeys(decomp_cfg['g1'][1]):
        m, preds = run_pred_g1(key)
        dec = {MODES[mode]: E.decompose(st['modes'][mode], dumps_g1[mode][parse_key(key)[0]], preds[mode])
               for mode in (0, 1)}
        decomp['g1'][key] = {
            'onset_acc_pct': {MODES[mode]: m[mode]['onset_acc_pct'] for mode in (0, 1)},
            'onset_err_pct': {MODES[mode]: m[mode]['onset_err_pct'] for mode in (0, 1)},
            'decompose': dec}

    def run_pred_g2(key):
        rn, spec = parse_key(key)
        m, preds = {}, {}
        for mode in (0, 1):
            d = dumps_g2[mode][rn]
            terms = ()
            if spec is not None:
                if spec[0] == 'trans':
                    terms = ((aux_g2[rn][mode]['trans_all'], spec[1]),)
                elif spec[0] == 'f3':
                    terms = ((aux_g2[rn][mode][f'f3:{spec[1]}'], spec[2]),)
                else:
                    terms = ((aux_g2[rn][mode]['trans_all'], 4.0),
                             (aux_g2[rn][mode][f'f3:{spec[1]}'], spec[2]))
            o, masks, pr = E.evaluate(d, st2['modes'][mode], terms, want_pred=True)
            m[mode] = o
            preds[mode] = pr
        return m, preds

    for key in dict.fromkeys(decomp_cfg['gen2'][1]):
        m, preds = run_pred_g2(key)
        dec = {MODES[mode]: E.decompose(st2['modes'][mode], dumps_g2[mode][parse_key(key)[0]], preds[mode])
               for mode in (0, 1)}
        decomp['gen2'][key] = {
            'onset_acc_pct': {MODES[mode]: m[mode]['onset_acc_pct'] for mode in (0, 1)},
            'onset_err_pct': {MODES[mode]: m[mode]['onset_err_pct'] for mode in (0, 1)},
            'decompose': dec}

    # gen2 subset breakdown (OBS2 vs CAN2 labels) for selected configs
    labels = st2['modes'][0]['labels']
    raw_bank = (E.SDK / E.r2.ASSET_REL).read_bytes()
    can = {r['codepoint'] for r in E.core.parse_can2(raw_bank)}
    # CAN2 = labels present in the pinned public bank; OBS2 = the rest
    is_can_label = np.array([cp in can for cp in labels], dtype=bool)
    # q index -> truth label
    q_truth = st2['modes'][0]['q_truth']
    subset_masks = {
        'can2': is_can_label[q_truth],
        'obs2': ~is_can_label[q_truth]}
    sub_out = {}
    for key in ('baseline_k96', 'baseline_k256', 'k256_trans_b4.0', 'k256_f3_C_onset01_b16.0',
                'k256_trans_b4_f3_C_onset01_b16.0', 'k256_trans_b4_f3_C_onset01_b128.0'):
        sp = {}
        for sname, sm in subset_masks.items():
            sp[sname] = {}
            for mode in (0, 1):
                for metric in ('equivalent', 'strict'):
                    mk = 'equiv' if metric == 'equivalent' else 'strict'
                    arr = masks_g2[f'{key}|m{mode}|{mk}'][sm]
                    sp[sname][f'{MODES[mode]}_{metric}_pct'] = round(100.0 * float(arr.mean()), 3)
                    sp[sname][f'{MODES[mode]}_{metric}_n'] = int(sm.sum())
        sub_out[key] = sp
    out['gen2_label_subset'] = sub_out

    out['decomposition'] = decomp
    (HERE / 'r8-analysis.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('wrote r8-analysis.json')


if __name__ == '__main__':
    main()
