#!/usr/bin/env python3
"""Round-10 axis 2 — F0-independent vocoder auxiliary costs on gen2 (13,024 queries).

Reuses the round-8 gen2 pair dumps (k256 shortlist, r4_best DTW scores) and
round-8 auxiliary cost z-arrays (trans_all beta 4, F3 C_onset01 beta 128) from
experiments/rank15-round8/work/ unchanged.  Adds, OUTSIDE the DTW:

    final = r4_best_DTW + 4*z(trans_all) + 128*z(F3 C_onset01) + beta*z(aux)

aux = bc[1..6] (mean L1 over the 6 gallery-z dimensions), lpf (+G), R0.
Query features come from the gen2 PCM (120/200 wpm independent realisation),
gallery features from the base 160 wpm PCM.  Paired McNemar (exact, two-sided)
against the integrated baseline k256+trans4+F3C128.

Writes results-axis2-gen2.json.
"""

# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-round5', 'rank15-round6', 'rank15-round8/work/r8_base.sqlite', 'rank15-round10/work/voc_feat_gen2.npz']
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
import r8_gen2 as G2  # noqa: E402
import r8_eval as E  # noqa: E402

BETA_TRANS = 4.0
BETA_F3 = 128.0
FEAT_KEYS = ('bc0', 'bc1', 'bc2', 'bc3', 'bc4', 'bc5', 'lpf_median', 'lpf_mean', 'G_median',
             'R0_mean', 'R0_max', 'R0_p90', 'zcr_mean', 'hf_mean')


def aux_cost_matrix(Zg, Zq):
    """(nq, ng) mean L1 distance over z-scored feature columns."""
    nq = Zq.shape[0]
    ng = Zg.shape[0]
    C = np.empty((nq, ng), dtype=np.float32)
    B = 512
    for a in range(0, nq, B):
        b = min(nq, a + B)
        C[a:b] = np.abs(Zq[a:b, None, :] - Zg[None, :, :]).mean(axis=2)
    return C


def pair_cost_from_dense(Cdense, d):
    offs, labels = d['offs'], d['labels']
    nq = len(d['rec'])
    out = np.empty(len(labels), dtype=np.float32)
    for i in range(nq):
        a, b = int(offs[i]), int(offs[i + 1])
        out[a:b] = Cdense[i, labels[a:b]]
    return out


def z_from_gallery(feat_base_m, feat_gen2_m, cols):
    """gallery z-stats (per dim, over 3,256 labels); returns dense diff cost."""
    G = feat_base_m[:, cols].astype(np.float64)
    mu = G.mean(0)
    sd = G.std(0)
    keep = sd > 1e-12
    G = G[:, keep]
    mu = mu[keep]
    sd = sd[keep]
    Zg = ((G - mu) / sd).astype(np.float32)
    Q = feat_gen2_m[:, :, cols].astype(np.float64)
    Q = Q.reshape(-1, Q.shape[-1])[:, keep]
    Zq = ((Q - mu) / sd).astype(np.float32)
    return Zg, Zq


def main():
    t0 = time.time()
    st = G2.build_gen2_state()
    E.r4._attach_g1(st)
    fb = np.load(WORK / 'voc_feat_base.npz')
    fg = np.load(WORK / 'voc_feat_gen2.npz')
    meta_f = json.loads((pathlib.Path(R8) / 'work' / 'feat_meta.json').read_text())
    labels_f = np.array(meta_f['labels'], dtype=np.int64)
    assert np.array_equal(labels_f, fb['labels']) and np.array_equal(labels_f, fg['labels'])
    feat_base = fb['feat']    # (2, 3256, 14)
    feat_gen2 = fg['feat']    # (2, 3256, 2, 14)
    print('state+feats loaded', round(time.time() - t0, 1), 's', flush=True)

    dumps = {}
    auxz = {}
    for mode in (0, 1):
        dumps[mode] = G2.load_gen2_dump('k256', mode, st['modes'][mode])
        zz = np.load(str(pathlib.Path(R8) / 'work' / f'gen2_auxz_k256_{mode}.npz'))
        auxz[mode] = {k: zz[k] for k in zz.files}
        print('mode', mode, 'pairs', int(dumps[mode]['offs'][-1]), 'keys', list(auxz[mode].keys())[:4],
              flush=True)

    # build new aux z arrays per mode
    cols_map = {
        'bc': [0, 1, 2, 3, 4, 5],
        'lpf': [6],
        'G': [8],
        'R0': [9],
        'lpfG': [6, 8],
        'bc_lpfG_R0': [0, 1, 2, 3, 4, 5, 6, 8, 9],
    }
    newz = {}
    newmeta = {}
    for mode in (0, 1):
        newz[mode] = {}
        newmeta[mode] = {}
        for name, cols in cols_map.items():
            Zg, Zq = z_from_gallery(feat_base[mode], feat_gen2[mode], cols)
            Cd = aux_cost_matrix(Zg, Zq)
            cpair = pair_cost_from_dense(Cd, dumps[mode])
            z, stt = E.zscore_pairs(cpair)
            newz[mode][name] = z
            newmeta[mode][name] = stt
            del Cd
        print('aux z built mode', mode, round(time.time() - t0, 1), 's', flush=True)

    def evaluate_terms(terms_fn):
        m, mk = {}, {}
        for mode in (0, 1):
            o, masks, _ = E.evaluate(dumps[mode], st['modes'][mode], terms_fn(mode))
            m[mode] = o
            mk[mode] = masks
        return E.combine_modes(m, mk), mk

    base_terms = lambda mode: ((auxz[mode]['trans_all'], BETA_TRANS), (auxz[mode]['f3:C_onset01'], BETA_F3))

    res = {'schema': 'rank15-r10-axis2-v1', 'scope': 'gen2 independent realisation, 13,024 queries, '
           'k256 shortlist, r4_best DTW unchanged, paired McNemar vs integrated baseline',
           'aux_z_stats': {str(m): newmeta[m] for m in (0, 1)}, 'configs': {}, 'paired': {}}

    # baseline + integrated reference (must reproduce round-8: 75.054 / 82.287)
    s0, mk0 = evaluate_terms(lambda mode: ())
    res['configs']['k256_baseline'] = {k: s0[k] for k in ('queries', 'top1_strict_pct', 'top1_equiv_pct',
                                                           'top5_equiv_pct', 'by_mode')}
    s_int, mk_int = evaluate_terms(base_terms)
    res['configs']['integrated_k256_trans4_f3C128'] = {
        k: s_int[k] for k in ('queries', 'top1_strict_pct', 'top1_equiv_pct', 'top5_equiv_pct', 'by_mode')}
    res['ref_check'] = {'k256_baseline_equiv': s0['top1_equiv_pct'],
                        'integrated_equiv': s_int['top1_equiv_pct']}
    print('baseline', s0['top1_equiv_pct'], 'integrated', s_int['top1_equiv_pct'], flush=True)
    base_masks = {'k256_baseline': mk0, 'integrated': mk_int}

    configs = []
    for name in ('bc', 'lpfG', 'lpf', 'G', 'R0', 'bc_lpfG_R0'):
        for beta in (2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0):
            configs.append(('marginal', name, beta))
    # bc standalone on k256 (no trans/F3)
    for beta in (16.0, 64.0, 128.0):
        configs.append(('bc_only_k256', 'bc', beta))

    mask_store = {'integrated|m%d|equiv' % m: mk_int[m]['equiv'] for m in (0, 1)}
    mask_store.update({'k256_baseline|m%d|equiv' % m: mk0[m]['equiv'] for m in (0, 1)})

    for kind, name, beta in configs:
        key = f'{kind}:{name}:b{beta:g}'
        if kind == 'marginal':
            tf = lambda mode, name=name, beta=beta: base_terms(mode) + ((newz[mode][name], beta),)
            s, mk = evaluate_terms(tf)
            for m in (0, 1):
                mask_store[f'{key}|m{m}|equiv'] = mk[m]['equiv']
            p = E.paired(mk_int, mk, 'equiv')
            p5 = E.paired(mk_int, mk, 'equiv5')
            ps = E.paired(mk_int, mk, 'strict')
            res['configs'][key] = {
                'top1_strict_pct': s['top1_strict_pct'], 'top1_equiv_pct': s['top1_equiv_pct'],
                'top5_equiv_pct': s['top5_equiv_pct'],
                'normal_equiv': s['by_mode'][0]['top1_equiv_pct'],
                'whisper_equiv': s['by_mode'][1]['top1_equiv_pct'],
                'flip_equiv': p, 'flip_equiv5': p5, 'flip_strict': ps}
            res['paired'][key] = p
        else:
            tf = lambda mode, name=name, beta=beta: ((newz[mode][name], beta),)
            s, mk = evaluate_terms(tf)
            for m in (0, 1):
                mask_store[f'{key}|m{m}|equiv'] = mk[m]['equiv']
            p = E.paired(mk0, mk, 'equiv')
            res['configs'][key] = {
                'top1_strict_pct': s['top1_strict_pct'], 'top1_equiv_pct': s['top1_equiv_pct'],
                'top5_equiv_pct': s['top5_equiv_pct'],
                'normal_equiv': s['by_mode'][0]['top1_equiv_pct'],
                'whisper_equiv': s['by_mode'][1]['top1_equiv_pct'],
                'flip_vs_k256_equiv': p}
            res['paired'][key] = p
        c = res['configs'][key]
        print(f'{key:34s} strict {c["top1_strict_pct"]:6.3f} equiv {c["top1_equiv_pct"]:6.3f} '
              f'top5eq {c["top5_equiv_pct"]:6.3f} normal {c["normal_equiv"]:6.3f} whisper {c["whisper_equiv"]:6.3f} '
              f'flip {p["gain"]}/{p["loss"]} p={p["p_two_sided"]:.3g} [{time.time()-t0:.0f}s]', flush=True)
        (HERE / 'results-axis2-gen2.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))

    np.savez_compressed(str(WORK / 'r10-axis2-masks.npz'), **mask_store)

    # ---- overlap analysis: bc fixed set vs F3 fixed set (r8 masks) ----
    r8m = np.load(str(pathlib.Path(R8) / 'work' / 'r8-gen2-masks.npz'))
    f3_only = [r8m['k256_f3_C_onset01_b128.0|m%d|equiv' % m] for m in (0, 1)]
    k256_ok = [mask_store['k256_baseline|m%d|equiv' % m] for m in (0, 1)]
    tf_ok = [r8m['k256_trans_b4_f3_C_onset01_b128.0|m%d|equiv' % m] for m in (0, 1)]
    overlap = {}
    for beta in (16.0, 32.0, 64.0, 128.0):
        key = f'marginal:bc:b{beta:g}'
        bc_ok = [mask_store[f'{key}|m{m}|equiv'] for m in (0, 1)]
        # bc-only-on-k256 fixed set is not stored; use marginal bc gain set vs integrated
        gain_bc = [((~mk_int[m]['equiv']) & bc_ok[m]) for m in (0, 1)]
        gain_f3 = [((~k256_ok[m]) & f3_only[m]) for m in (0, 1)]      # k256 -> k256+F3 only
        gain_tf = [((~k256_ok[m]) & tf_ok[m]) for m in (0, 1)]        # k256 -> k256+trans+F3 (integrated)
        g_bc = sum(int(x.sum()) for x in gain_bc)
        g_f3 = sum(int(x.sum()) for x in gain_f3)
        both_f3 = sum(int((gain_bc[m] & gain_f3[m]).sum()) for m in (0, 1))
        both_tf = sum(int((gain_bc[m] & gain_tf[m]).sum()) for m in (0, 1))
        overlap[f'b{beta:g}'] = {'bc_gain': g_bc, 'f3_only_gain': g_f3,
                                 'bc_gain_also_f3_gain': both_f3,
                                 'overlap_ratio_of_bc_gain': round(both_f3 / max(1, g_bc), 3),
                                 'integrated_gain': int(sum(x.sum() for x in gain_tf)),
                                 'bc_gain_also_integrated_gain': both_tf}
    res['overlap_bc_vs_f3'] = overlap
    (HERE / 'results-axis2-gen2.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print('overlap', json.dumps(overlap, indent=1))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    main()
