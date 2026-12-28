#!/usr/bin/env python3
"""Rank15 round-8 gen2 independent-realisation evaluation.

Queries = independently synthesised realisations of the same 3,256 labels at
eSpeak speeds 120 and 200 wpm (r8_gen2.sqlite; 2 speeds x 2 modes x 3,256 =
13,024 queries), gallery = the original rate-1 codes (WK15CAN2 + WK15OBS2).
No atempo / same-recording leak: the query F3 features come from the gen2
PCM, the gallery F3 features from the base (160 wpm) PCM.

Configurations (same denominator = all 13,024 queries):
  baseline r4_best with k96 / k192 / k256 shortlist
  + trans_all beta sweep (round-6 auxiliary cost)
  + F3(anchor, beta) for every anchor in r8_features.ANCHORS
  + trans_all b4 + F3(anchor, beta)
All McNemar tests paired vs the same-rule baseline.

Subcommands:
  dump     build gen2 state, shortlists (k96/k192/k256) and pair dumps
  sweep    full beta sweep / cumulative table (resumable, --time-budget)
  (dump must run first)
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
import argparse
import json
import math
import multiprocessing as mp
import pathlib
import sys
import time

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
import r8_eval as E  # noqa: E402

r3, r4, r5, core = E.r3, E.r4, E.r5, E.core
r6 = E.r6
MODES = E.MODES
ANCHORS = E.ANCHORS
GEN2_SPEEDS = ('120', '200')
RULES = {'k96': 'a_k96', 'k192': 'a_k192', 'k256': 'a_k256'}


def build_gen2_state(combined=None, gen2_codes=None):
    import sqlite3
    import zlib
    combined = combined if combined is not None else E.r2.load_combined(str(E.SDK))
    if gen2_codes is None:
        c = sqlite3.connect(str(WORK / 'r8_gen2.sqlite'))
        gen2_codes = {}
        for cp, mode, sp, blob in c.execute('SELECT codepoint, mode, speed, codes_blob FROM obs'):
            gen2_codes[(cp, mode, sp)] = list(np.frombuffer(blob, dtype='<u2').astype(int))
        c.close()
    st = {'modes': {}}
    for mode in (0, 1):
        rows = E.r2.subset_queries(combined, mode=mode)
        gal = [r for r in rows if r['rate_index'] == 0]
        gal.sort(key=lambda r: r['codepoint'])
        labels = [r['codepoint'] for r in gal]
        lidx = {cp: i for i, cp in enumerate(labels)}
        g_codes = [r['codes'] for r in gal]
        q_codes, q_truth, q_rate = [], [], []
        mn = MODES[mode]
        for li, cp in enumerate(labels):
            for si, sp in enumerate(GEN2_SPEEDS, start=1):
                q_codes.append(gen2_codes[(cp, mn, sp)])
                q_truth.append(li)
                q_rate.append(si)
        q_truth = np.array(q_truth, dtype=np.int32)
        q_rate = np.array(q_rate, dtype=np.int8)
        groups = {}
        label_class = np.empty(len(labels), dtype=np.int32)
        sizes, pref = [], []
        for idx, codes in enumerate(g_codes):
            key = tuple(codes)
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
                pref.append(idx)
            label_class[idx] = cid
            sizes[cid] += 1
        st['modes'][mode] = {
            'labels': labels, 'lidx': lidx, 'g_codes': g_codes, 'q_codes': q_codes,
            'q_truth': q_truth, 'q_rate': q_rate, 'n_labels': len(labels),
            'n_obs': len(g_codes), 'shortlist_queries': len(q_codes),
            'label_class': label_class, 'class_sizes': np.array(sizes, np.int32),
            'class_pref': np.array(pref, np.int32), 'n_classes': len(sizes),
        }
        print(f'gen2 mode {MODES[mode]}: gallery {len(g_codes)} queries {len(q_codes)}', flush=True)
    return st


def _attach_rule_sel(st, rule_name):
    rule = r6.A_RULES[RULES[rule_name]]
    for mode in (0, 1):
        m = st['modes'][mode]
        sel, ov, el = r6.shortlist_by_rule(rule, m['q_codes'], m['g_codes'])
        rec = r6._count_truth(sel, m['q_truth'])
        m['sel'] = sel
        m['shortlist_contains_truth'] = int(rec)
        invs = []
        for s in sel:
            _, inv = np.unique(m['label_class'][s], return_inverse=True)
            invs.append(inv.astype(np.int16))
        m['sel_cls_inv'] = invs
        print(f'  {rule_name} {MODES[mode]}: recall {rec}/{len(sel)} ({E.pct(rec, len(sel))}%) '
              f'sel_mean {np.mean([len(s) for s in sel]):.1f} overflow {ov} sl_ms {el * 1000 / len(sel):.3f}',
              flush=True)


def cmd_dump(a):
    st = build_gen2_state()
    r4._attach_g1(st)
    spec = r5.variants()['r4_best']
    rule_list = [a.rule] if a.rule else (a.rules.split(',') if a.rules else ['k96', 'k192', 'k256'])
    mode_list = [a.mode] if a.mode is not None else [0, 1]
    for rule_name in rule_list:
        if all((WORK / f'gen2_dump_{rule_name}_{m}.npz').exists() for m in (0, 1)):
            print(f'skip existing dumps for {rule_name}')
            continue
        if all((WORK / f'gen2_dump_{rule_name}_{m}.npz').exists() for m in mode_list):
            continue
        _attach_rule_sel(st, rule_name)
        for mode in mode_list:
            if (WORK / f'gen2_dump_{rule_name}_{mode}.npz').exists():
                continue
            n = st['modes'][mode]['shortlist_queries']
            chunk = 256
            tasks = [(spec, mode, list(range(x, min(n, x + chunk)))) for x in range(0, n, chunk)]
            t0 = time.time()
            pool = mp.Pool(processes=a.workers)
            try:
                chunks = pool.map(r6._b_dump_chunk, tasks)
            finally:
                pool.close()
                pool.join()
            lens = np.zeros(n, dtype=np.int64)
            lab_parts, sc_parts = [], []
            ms = cnt = 0.0
            for ch in chunks:
                ix = ch['idxs']
                lens[ix] = ch['lens']
                lab_parts.append(ch['labels'])
                sc_parts.append(ch['scores'])
                ms += ch['ms_sum']
                cnt += ch['count']
            offs = np.zeros(n + 1, dtype=np.int64)
            np.cumsum(lens, out=offs[1:])
            labels = np.concatenate(lab_parts)
            scores = np.concatenate(sc_parts)
            m = st['modes'][mode]
            q_truth = m['q_truth']
            truth_pos = np.full(n, -1, dtype=np.int32)
            rec = np.zeros(n, dtype=bool)
            for i in range(n):
                aa, bb = int(offs[i]), int(offs[i + 1])
                p = int(np.searchsorted(labels[aa:bb], int(q_truth[i])))
                if p < (bb - aa) and int(labels[aa + p]) == int(q_truth[i]):
                    rec[i] = True
                    truth_pos[i] = p
            out = WORK / f'gen2_dump_{rule_name}_{mode}.npz'
            np.savez_compressed(str(out), labels=labels, scores=scores, offs=offs,
                                truth_pos=truth_pos, rec=rec, q_truth=q_truth.astype(np.int32),
                                q_rate=m['q_rate'].astype(np.int8))
            print(f'gen2 dump {rule_name} mode {mode}: queries {n} pairs {int(offs[-1])} '
                  f'fine_ms {ms / cnt:.3f} rec {int(rec.sum())}/{n} ({E.pct(int(rec.sum()), n)}%) '
                  f'{time.time() - t0:.1f}s', flush=True)


def load_gen2_dump(rule_name, mode, st_mode):
    z = np.load(str(WORK / f'gen2_dump_{rule_name}_{mode}.npz'))
    d = {k: z[k] for k in ('labels', 'scores', 'offs', 'truth_pos', 'rec', 'q_truth', 'q_rate')}
    assert np.array_equal(d['q_truth'], st_mode['q_truth'])
    assert np.array_equal(d['q_rate'], st_mode['q_rate'])
    E.prepare_dump(d, st_mode)
    return d


def gen2_f3_pair_cost(mode, anchor_idx, d, feat_base, feat_gen2, labels4):
    """Pair cost for gen2 queries: query feature from gen2 PCM, gallery from base PCM.
    z-stats come from the gallery features (as in round-7 gen2)."""
    cols = E.CORE3
    G = feat_base[mode, :, anchor_idx, :].astype(np.float64)[:, cols]     # (3256, 3)
    mu = G.mean(0)
    sd = G.std(0)
    keep = sd > 1e-12
    Zg = ((G[:, keep] - mu[keep]) / sd[keep]).astype(np.float32)
    Q = feat_gen2[mode, :, :, anchor_idx, :].astype(np.float64)[:, :, cols]   # (3256, 2 speeds, 3)
    Q = Q.reshape(-1, Q.shape[-1])  # label-major, speed-minor (matches query order)
    Zq = ((Q[:, keep] - mu[keep]) / sd[keep]).astype(np.float32)
    nq = Zq.shape[0]
    ng = Zg.shape[0]
    offs, labels, truth = d['offs'], d['labels'], d['q_truth']
    out = np.empty(len(labels), dtype=np.float32)
    Cdense = np.empty((nq, ng), dtype=np.float32)
    B = 512
    for a in range(0, nq, B):
        b = min(nq, a + B)
        Cdense[a:b] = np.abs(Zq[a:b, None, :] - Zg[None, :, :]).mean(axis=2)
    for i in range(nq):
        a, b = int(offs[i]), int(offs[i + 1])
        out[a:b] = Cdense[i, labels[a:b]]
    return out, Cdense


def cmd_sweep(a):
    st = build_gen2_state()
    r4._attach_g1(st)
    meta = json.loads((WORK / 'feat_meta.json').read_text())
    feat_base = np.load(WORK / 'feat_base.npz')['feat']
    feat_gen2 = np.load(WORK / 'feat_gen2.npz')['feat']
    assert list(st['modes'][0]['labels']) == meta['labels']
    rules = [x for x in RULES if (WORK / f'gen2_dump_{x}_0.npz').exists()]
    dumps = {}
    for mode in (0, 1):
        dumps[mode] = {rn: load_gen2_dump(rn, mode, st['modes'][mode]) for rn in rules}
        for rn in rules:
            d = dumps[mode][rn]
            print(f'mode {MODES[mode]} {rn}: queries {len(d["rec"])} pairs {int(d["offs"][-1])} '
                  f'rec {int(d["rec"].sum())} ({E.pct(int(d["rec"].sum()), len(d["rec"]))}%)', flush=True)

    out_path = HERE / 'r8-gen2-results.json'
    if out_path.exists() and a.resume:
        res = json.loads(out_path.read_text())
    else:
        res = {'schema': 'rank15-round8-gen2-v1', 'scope': r5.SCOPE, 'seed': r5.SEED,
               'speeds_wpm': list(GEN2_SPEEDS),
               'definition': 'final = r4_best DTW + sum beta_j * z_pair(aux_j); F3 query feature from '
                             'independent realisation (speed 120/200), gallery from speed-160 base',
               'configs': {}}

    def save():
        out_path.write_text(json.dumps(res, ensure_ascii=False, indent=1))

    t_start = time.time()
    timed_out = False
    auxz = {}
    for rn in rules:
        auxz[rn] = {}
        for mode in (0, 1):
            cp = WORK / f'gen2_auxz_{rn}_{mode}.npz'
            mpth = WORK / f'gen2_auxz_{rn}_{mode}.json'
            if cp.exists() and mpth.exists():
                zz = np.load(str(cp))
                auxz[rn][mode] = {k: zz[k] for k in zz.files}
                continue
            d = dumps[mode][rn]
            z_trans, zs, st_trans = E.trans_aux_z(mode, d)
            entry = {'trans_all': z_trans, **zs}
            cmeta = {'trans_stats': st_trans, 'f3': {}}
            for ai, an in enumerate(ANCHORS):
                cpair, Cdense = gen2_f3_pair_cost(mode, ai, d, feat_base, feat_gen2, st['modes'][mode]['labels'])
                zf, stf = E.zscore_pairs(cpair)
                entry[f'f3:{an}'] = zf
                cmeta['f3'][an] = {'raw_mean': stf['mean'], 'raw_std': stf['std']}
                del cpair
                # feature-only ranking metrics for this anchor (dense cost)
                if 'feature_only' not in res:
                    pass
                if f'{rn}' == rules[0] and mode == 0:
                    pass
                if rn == rules[0]:
                    m, _ = E.r7_score_metrics(Cdense, st['modes'][mode], mode)
                    res.setdefault('feature_only_ranking', {}).setdefault(an, {})[MODES[mode]] = {
                        'top1_strict_pct': m['top1_strict_pct'],
                        'top1_equiv_pct': m['top1_equiv_pct'],
                        'onset_acc_pct': m['onset_acc_pct']}
                del Cdense
            np.savez_compressed(str(cp), **entry)
            mpth.write_text(json.dumps(cmeta, ensure_ascii=False))
            auxz[rn][mode] = entry
    save()

    base_masks, base_summ = {}, {}
    for rn in rules:
        m, mk, _ = {}, {}, {}
        for mode in (0, 1):
            o, masks, _ = E.evaluate(dumps[mode][rn], st['modes'][mode], ())
            m[mode] = o
            mk[mode] = masks
        s = E.combine_modes(m, mk)
        base_masks[rn] = mk
        base_summ[rn] = s
        res['configs'][f'baseline_{rn}'] = s
    save()

    MASKS_PATH = WORK / 'r8-gen2-masks.npz'
    mask_store = {}
    if MASKS_PATH.exists():
        zz = np.load(str(MASKS_PATH))
        mask_store = {k: zz[k] for k in zz.files}

    def run_config(rn, terms):
        m, mk = {}, {}
        for mode in (0, 1):
            o, masks, _ = E.evaluate(dumps[mode][rn], st['modes'][mode], terms(mode))
            m[mode] = o
            mk[mode] = masks
        return E.combine_modes(m, mk), mk

    def store(key, rn, terms):
        if key in res['configs']:
            return res['configs'][key]
        s, mk = run_config(rn, terms)
        s['rule'] = rn
        s['paired'] = {k: E.paired(base_masks[rn], mk, k) for k in ('strict', 'equiv', 'strict5', 'equiv5')}
        s['paired_vs_baseline_of_same_rule'] = True
        res['configs'][key] = s
        for mode in (0, 1):
            for k in ('strict', 'equiv', 'strict5', 'equiv5'):
                mask_store[f'{key}|m{mode}|{k}'] = mk[mode][k]
        return s

    schedule = []
    for rn in rules:
        for beta in [1.0, 2.0, 4.0, 8.0]:
            schedule.append((f'{rn}_trans_b{beta}', rn, ('trans', beta)))
    for rn in rules:
        for an in ANCHORS:
            for beta in [1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0]:
                schedule.append((f'{rn}_f3_{an}_b{beta}', rn, ('f3', an, beta)))
    for rn, bl in (('k96', [2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0]),
                   ('k256', [2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0])):
        for an in ANCHORS:
            for beta in bl:
                schedule.append((f'{rn}_trans_b4_f3_{an}_b{beta}', rn, ('combo', an, beta)))

    def make_terms(spec):
        def f(mode):
            if spec[0] == 'trans':
                return ((auxz[cur_rn][mode]['trans_all'], spec[1]),)
            if spec[0] == 'f3':
                return ((auxz[cur_rn][mode][f'f3:{spec[1]}'], spec[2]),)
            return ((auxz[cur_rn][mode]['trans_all'], 4.0),
                    (auxz[cur_rn][mode][f'f3:{spec[1]}'], spec[2]))
        return f

    cur_rn = None
    for key, rn, spec in schedule:
        if time.time() - t_start > a.time_budget:
            timed_out = True
            break
        if key in res['configs']:
            continue
        cur_rn = rn
        s = store(key, rn, make_terms(spec))
        bm = s['by_mode']
        nm = bm['0'] if '0' in bm else bm[0]
        wm = bm['1'] if '1' in bm else bm[1]
        print(f'{key}: strict {s["top1_strict_pct"]} equiv {s["top1_equiv_pct"]} '
              f'normal {nm["top1_equiv_pct"]} whisper {wm["top1_equiv_pct"]} '
              f'flip {s["paired"]["equiv"]["gain"]}/{s["paired"]["equiv"]["loss"]} '
              f'p={s["paired"]["equiv"]["p_two_sided"]} [{time.time() - t_start:.0f}s]', flush=True)
        if len(res['configs']) % 10 == 0:
            save()
            np.savez_compressed(str(MASKS_PATH), **mask_store)
    save()
    np.savez_compressed(str(MASKS_PATH), **mask_store)
    print(f'gen2 sweep elapsed {time.time() - t_start:.0f}s configs={len(res["configs"])} timed_out={timed_out}',
          flush=True)
    if timed_out:
        sys.exit(3)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['dump', 'sweep'])
    ap.add_argument('--workers', type=int, default=4)
    ap.add_argument('--rules', default='')
    ap.add_argument('--rule', default='')
    ap.add_argument('--mode', type=int, default=None)
    ap.add_argument('--time-budget', type=int, default=240)
    ap.add_argument('--resume', action='store_true')
    a = ap.parse_args()
    if a.cmd == 'dump':
        cmd_dump(a)
    else:
        cmd_sweep(a)


if __name__ == '__main__':
    main()
