#!/usr/bin/env python3
"""Rank15 round-8 G1 evaluation (full 3,256-label pool, 24,628 queries).

Same denominator for every configuration: all 24,628 G{1} queries
(3,256 labels = 619 WK15CAN2 + 2,637 WK15OBS2, x 2 modes x rates 1.5/2/3/4).
Main Rank15 DTW (r4_best = cmvn48_huber_hyb_setrank0.5_b8) is untouched; all
auxiliary costs are added AFTER the DTW:

    final_score = r4_best_DTW + sum_j beta_j * z_pair(aux_j)

  * trans_all : round-6 transition histogram auxiliary cost (re-produced from
                the round-6 pair dumps; beta = 4 is the round-6 best).
  * F3(anchor): first-rise spectrum feature distance (mean L1 over z-scored
                gallery features of hb47 / centroid_khz / tilt_db_oct, same 3
                as round-7 CORE F3_spectrum), pair z-scored like trans_all.

Atempo G{1} evaluation (query = atempo of the SAME gallery base recording):
the query-side F3 feature equals the gallery feature of the true label (zero
distance, upper-bound leak), exactly like round-7 section 3.  The independent
realisation (gen2, speed 120/200) is evaluated separately in r8_gen2.py.

Subcommands:
  check     verify baseline reproduction of round-6 numbers from dumps
  sweep     full beta sweep + cumulative table + McNemar + decomposition
  (dump-k192 is produced by round-6 script: rank15_round6.py b-dump --names a_k192)
No arguments -> usage.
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
import pathlib
import sys
import time

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
R6 = HERE.parent / 'rank15-round6'
R5 = HERE.parent / 'rank15-round5'
R4 = HERE.parent / 'rank15-expansion'
SDK = pathlib.Path(str(EXP.parent))
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(R6))
sys.path.insert(0, str(R5))
sys.path.insert(0, str(R4))
sys.path.insert(0, str(HERE.parent / 'rank15-round7'))
import rank15_round6 as r6  # noqa: E402
import rank15_round5 as r5  # noqa: E402
import rank15_round2 as r2  # noqa: E402
import r8_features as F  # noqa: E402

r3, r4, core = r5.r3, r5.r4, r5.core
MODES = ('normal', 'whisper')
ANCHORS = list(F.ANCHORS)
CORE3 = list(F.CORE3)
INI = 'ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ'
FAMILY = {}
for _i, _ch in enumerate(INI):
    if _ch in 'ㄱㄷㅂㅈㅅ':
        FAMILY[_i] = 'lenis(평음)'
    elif _ch in 'ㄲㄸㅃㅉㅆ':
        FAMILY[_i] = 'fortis(된소리)'
    elif _ch in 'ㅋㅌㅍㅊㅎ':
        FAMILY[_i] = 'aspirated(격음)'
    else:
        FAMILY[_i] = 'sonorant/zero(비음·유음·ㅇ)'
FAMS = ('lenis(평음)', 'fortis(된소리)', 'aspirated(격음)', 'sonorant/zero(비음·유음·ㅇ)')


def pct(a, b):
    return round(100.0 * a / b, 3) if b else 0.0


def mcnemar_p(g, l):
    n = g + l
    if n == 0:
        return 1.0
    k = min(g, l)
    s = sum(math.comb(n, i) for i in range(k + 1))
    logp = math.log(s) + math.log(2.0) - n * math.log(2.0)
    return 1.0 if logp >= 0 else math.exp(logp)


def build_full_state(quick=True):
    """Identical to r3.init_state without computing the hamm32 shortlist
    (round-6 pair dumps already carry the per-query candidate lists)."""
    combined = r2.load_combined(str(SDK))
    st = {'modes': {}}
    for mode in (0, 1):
        rows = r2.subset_queries(combined, mode=mode)
        gal = [r for r in rows if r['rate_index'] == 0]
        gal.sort(key=lambda r: r['codepoint'])
        qry = [r for r in rows if r['rate_index'] != 0]
        labels = [r['codepoint'] for r in gal]
        lidx = {cp: i for i, cp in enumerate(labels)}
        g_codes = [r['codes'] for r in gal]
        q_codes = [r['codes'] for r in qry]
        q_truth = np.array([lidx[r['codepoint']] for r in qry], dtype=np.int32)
        q_rate = np.array([r['rate_index'] for r in qry], dtype=np.int8)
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
        print(f'mode {MODES[mode]}: gallery {len(g_codes)} labels {len(labels)} queries {len(q_codes)} '
              f'equiv classes {len(sizes)}', flush=True)
    return st


def dump_path(prefix, mode, round6=False):
    if round6:
        return R6 / 'work' / f'{prefix}_{mode}.npz'
    return WORK / f'{prefix}_{mode}.npz'


def load_dump(prefix, mode, st_mode, round6=True):
    z = np.load(str(dump_path(prefix, mode, round6=round6)))
    d = {k: z[k] for k in ('labels', 'scores', 'offs', 'truth_pos', 'rec', 'q_truth', 'q_rate')}
    assert np.array_equal(d['q_truth'], st_mode['q_truth']), 'dump q_truth mismatch'
    assert np.array_equal(d['q_rate'], st_mode['q_rate']), 'dump q_rate mismatch'
    return d


def prepare_dump(d, st_mode):
    """Precompute per-query equivalence-class inverse arrays."""
    offs, labels = d['offs'], d['labels']
    lc = st_mode['label_class']
    nq = len(d['rec'])
    inv_list = []
    for i in range(nq):
        a, b = int(offs[i]), int(offs[i + 1])
        _, inv = np.unique(lc[labels[a:b]], return_inverse=True)
        inv_list.append(inv.astype(np.int32))
    d['inv_list'] = inv_list
    return d


def zscore_pairs(v):
    v = v.astype(np.float64)
    mu, sd = float(v.mean()), float(v.std()) + 1e-12
    return ((v - mu) / sd).astype(np.float32), {'mean': round(mu, 6), 'std': round(sd, 6)}


def trans_aux_z(mode, d):
    """round-6 transition auxiliary cost (trans_all) pair z-score for one mode."""
    aux = r6.aux_vectors(mode, d['offs'], d['labels'])
    z, stats = zscore_pairs(aux['trans_all'])
    zs = {}
    for k in ('trans_tv', 'trans_flip', 'trans_bd'):
        zs[k], _ = zscore_pairs(aux[k])
    return z, zs, stats


def f3_full_cost(feat_g, cols=CORE3):
    """feat_g: (n_labels, 4) gallery features -> (n_labels, n_labels) mean L1 z-distance."""
    X = feat_g.astype(np.float64)[:, cols]
    mu = X.mean(0)
    sd = X.std(0)
    keep = sd > 1e-12
    Z = (X[:, keep] - mu[keep]) / sd[keep]
    C = np.abs(Z[:, None, :] - Z[None, :, :]).mean(axis=2).astype(np.float32)
    return C


def pair_f3_cost(d, C_full):
    offs, labels, truth = d['offs'], d['labels'], d['q_truth']
    nq = len(truth)
    out = np.empty(len(labels), dtype=np.float32)
    for i in range(nq):
        a, b = int(offs[i]), int(offs[i + 1])
        out[a:b] = C_full[int(truth[i]), labels[a:b]]
    return out


def evaluate(d, st_mode, aux_terms=(), n_labels=None, want_pred=False):
    """aux_terms: list of (z_array, beta). Returns summary dict + masks."""
    offs, labels, base, tp, rec = d['offs'], d['labels'], d['scores'], d['truth_pos'], d['rec']
    inv_list = d['inv_list']
    truth = st_mode['q_truth']
    q_rate = st_mode['q_rate']
    nq = len(rec)
    lab_cp = np.asarray(st_mode['labels'], dtype=np.int64)
    strict_ok = np.zeros(nq, dtype=bool)
    equiv_ok = np.zeros(nq, dtype=bool)
    strict5 = np.zeros(nq, dtype=bool)
    equiv5 = np.zeros(nq, dtype=bool)
    pred = np.full(nq, -1, dtype=np.int32) if want_pred else None
    for i in range(nq):
        a, b = int(offs[i]), int(offs[i + 1])
        sc = base[a:b].astype(np.float64)
        for z, beta in aux_terms:
            sc = sc + beta * z[a:b].astype(np.float64)
        if want_pred:
            pred[i] = int(labels[a + int(np.argmin(sc))])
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
        strict_ok[i] = le_s == 1
        strict5[i] = le_s <= 5
        equiv_ok[i] = le_e == 1
        equiv5[i] = le_e <= 5
    onset_ok = None
    if want_pred:
        t_cp = lab_cp[truth]
        p_cp = lab_cp[pred]
        t_init = ((t_cp - 0xAC00) // 588)
        p_init = ((p_cp - 0xAC00) // 588)
        onset_ok = t_init == p_init
    out = {
        'queries': nq,
        'recall': int(rec.sum()), 'recall_pct': pct(int(rec.sum()), nq),
        'top1_strict': int(strict_ok.sum()), 'top1_strict_pct': pct(int(strict_ok.sum()), nq),
        'top5_strict': int(strict5.sum()), 'top5_strict_pct': pct(int(strict5.sum()), nq),
        'top1_equiv': int(equiv_ok.sum()), 'top1_equiv_pct': pct(int(equiv_ok.sum()), nq),
        'top5_equiv': int(equiv5.sum()), 'top5_equiv_pct': pct(int(equiv5.sum()), nq),
    }
    if onset_ok is not None:
        out['onset_acc'] = int(onset_ok.sum())
        out['onset_acc_pct'] = pct(int(onset_ok.sum()), nq)
        out['onset_err_pct'] = pct(int((~onset_ok).sum()), nq)
    # per rate
    byr = {}
    for ri, rn in enumerate(('1.5', '2', '3', '4'), start=1):
        m = q_rate == ri
        n2 = int(m.sum())
        if not n2:
            continue
        byr[rn] = {'queries': n2, 'top1_strict_pct': pct(int((strict_ok & m).sum()), n2),
                   'top1_equiv_pct': pct(int((equiv_ok & m).sum()), n2)}
    out['by_rate'] = byr
    masks = {'strict': strict_ok, 'equiv': equiv_ok, 'strict5': strict5, 'equiv5': equiv5}
    if onset_ok is not None:
        masks['onset'] = onset_ok
    return out, masks, pred


def combine_modes(m, masks):
    tot = sum(v['queries'] for v in m.values())
    res = {'queries': tot}
    for k in ('top1_strict', 'top5_strict', 'top1_equiv', 'top5_equiv'):
        s = sum(v[k] for v in m.values())
        res[k] = s
        res[k + '_pct'] = pct(s, tot)
    res['recall'] = sum(v['recall'] for v in m.values())
    res['recall_pct'] = pct(res['recall'], tot)
    if 'onset_acc' in m[0]:
        s = sum(v['onset_acc'] for v in m.values())
        res['onset_acc'] = s
        res['onset_acc_pct'] = pct(s, tot)
    res['by_mode'] = m
    res['gap'] = round(m[1]['top1_equiv_pct'] - m[0]['top1_equiv_pct'], 3)
    return res


def paired(masks_a, masks_b, key):
    """gain/loss of b vs a over both modes."""
    g = l = 0
    for mi in (0, 1):
        a = masks_a[mi][key]
        b = masks_b[mi][key]
        g += int((~a & b).sum())
        l += int((a & ~b).sum())
    return {'gain': g, 'loss': l, 'net': g - l, 'p_two_sided': float(f'{mcnemar_p(g, l):.4g}')}


def parts_cp(cp):
    x = int(cp) - 0xAC00
    return x // 588, (x // 28) % 21, x % 28


def decompose(st_mode, d, pred):
    """Onset / vowel / coda error decomposition of the strict top-1 prediction."""
    lab_cp = np.asarray(st_mode['labels'], dtype=np.int64)
    truth = st_mode['q_truth']
    rec = d['rec']
    q_rate = st_mode['q_rate']
    nq = len(truth)
    cls = ['correct', 'onset_only', 'vowel_only', 'coda_only', 'onset+vowel',
           'onset+coda', 'vowel+coda', 'all3']
    counts = {c: 0 for c in cls}
    counts_rec = {c: 0 for c in cls}
    by_rate = {}
    coda_stats = {}  # truth coda char -> {n, err, coda_only}
    fam_cm = np.zeros((4, 4), dtype=np.int64)
    onset_conf = {}
    for i in range(nq):
        tcp = int(lab_cp[int(truth[i])])
        pcp = int(lab_cp[int(pred[i])])
        ti, tv, tc = parts_cp(tcp)
        pi, pv, pc = parts_cp(pcp)
        o = ti == pi
        v = tv == pv
        c = tc == pc
        if tcp == pcp:
            k = 'correct'
        elif not o and v and c:
            k = 'onset_only'
        elif o and not v and c:
            k = 'vowel_only'
        elif o and v and not c:
            k = 'coda_only'
        elif not o and not v and c:
            k = 'onset+vowel'
        elif not o and v and not c:
            k = 'onset+coda'
        elif o and not v and not c:
            k = 'vowel+coda'
        else:
            k = 'all3'
        counts[k] += 1
        if rec[i]:
            counts_rec[k] += 1
        rn = ('1.5', '2', '3', '4')[int(q_rate[i]) - 1]
        br = by_rate.setdefault(rn, {c2: 0 for c2 in cls})
        br[k] += 1
        if 0 <= ti < 19 and 0 <= pi < 19:
            fam_cm[FAMS.index(FAMILY[ti]), FAMS.index(FAMILY[pi])] += 1
        if k == 'onset_only' or (not o):
            key = f'{INI[ti]}→{INI[pi]}'
            onset_conf[key] = onset_conf.get(key, 0) + 1
        ckey = 'none' if tc == 0 else (chr(0xAC00 + tc) if tc <= 27 else str(tc))
        cs = coda_stats.setdefault(ckey, {'n': 0, 'err_strict': 0, 'coda_only': 0})
        cs['n'] += 1
        if tcp != pcp:
            cs['err_strict'] += 1
        if k == 'coda_only':
            cs['coda_only'] += 1
    top_conf = sorted(onset_conf.items(), key=lambda x: -x[1])[:12]
    return {'counts': counts, 'counts_rec': counts_rec, 'by_rate': by_rate,
            'coda_truth': coda_stats, 'family_cm': fam_cm.tolist(),
            'top_onset_confusions': top_conf,
            'queries': nq, 'strict_errors': nq - counts['correct']}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['check', 'sweep'])
    ap.add_argument('--time-budget', type=int, default=240)
    ap.add_argument('--resume', action='store_true')
    a = ap.parse_args()
    st = build_full_state()
    r4._attach_g1(st)
    # verify feature label order
    meta = json.loads((WORK / 'feat_meta.json').read_text())
    fz = np.load(WORK / 'feat_base.npz')
    feat = fz['feat']  # (2, 3256, 5 anchors, 4)
    for mi in (0, 1):
        assert list(st['modes'][mi]['labels']) == meta['labels'], 'feature label order mismatch'
    print('features:', feat.shape, 'labels match G1 state')
    rules = {'k96': 'b_dump', 'k192': 'b_dump_a_k192', 'k256': 'b_dump_a_k256'}
    dumps, masks_cache = {}, {}
    for mi in (0, 1):
        print('loading dumps mode', MODES[mi], flush=True)
        dumps[mi] = {}
        for rn, pf in rules.items():
            path = dump_path(pf, mi, round6=True)
            if not path.exists():
                print('  missing', path)
                continue
            d = load_dump(pf, mi, st['modes'][mi])
            prepare_dump(d, st['modes'][mi])
            dumps[mi][rn] = d
            print(f'  {rn}: queries {len(d["rec"])} pairs {int(d["offs"][-1])} rec {int(d["rec"].sum())} '
                  f'sel_mean {d["offs"][-1] / len(d["rec"]):.1f}', flush=True)

    def run_config(rn, aux_builder, want_pred=False):
        m, mk, pred = {}, {}, {}
        for mi in (0, 1):
            d = dumps[mi][rn]
            terms = aux_builder(mi, d)
            out, masks, pr = evaluate(d, st['modes'][mi], terms, want_pred=want_pred)
            m[mi] = out
            mk[mi] = masks
            if want_pred:
                pred[mi] = pr
        summ = combine_modes(m, mk)
        return summ, mk, pred

    if a.cmd == 'check':
        for rn in ('k96', 'k192', 'k256'):
            if rn not in dumps[0]:
                continue
            summ, mk, _ = run_config(rn, lambda mi, d: ())
            print(f'baseline {rn}: strict {summ["top1_strict_pct"]} equiv {summ["top1_equiv_pct"]} '
                  f'normal eq {summ["by_mode"][0]["top1_equiv_pct"]} whisper eq '
                  f'{summ["by_mode"][1]["top1_equiv_pct"]} top5 equiv {summ["top5_equiv_pct"]}')
        # trans beta=4 reproduction on k96 and k256
        for rn in ('k96', 'k256'):
            if rn not in dumps[0]:
                continue
            cache = {}
            for mi in (0, 1):
                z, zs, stats = trans_aux_z(mi, dumps[mi][rn])
                cache[mi] = z
            summ, mk, _ = run_config(rn, lambda mi, d: ((cache[mi], 4.0),))
            print(f'{rn} + trans b4: strict {summ["top1_strict_pct"]} equiv {summ["top1_equiv_pct"]} '
                  f'normal eq {summ["by_mode"][0]["top1_equiv_pct"]} whisper eq '
                  f'{summ["by_mode"][1]["top1_equiv_pct"]} top5 equiv {summ["top5_equiv_pct"]}')
        return

    # ---------------- full sweep ----------------
    out_path = HERE / 'r8-g1-results.json'
    if out_path.exists() and a.resume:
        res = json.loads(out_path.read_text())
    else:
        res = {'schema': 'rank15-round8-g1-v1', 'scope': r5.SCOPE, 'seed': r5.SEED,
               'dataset': {'labels': 3256, 'can2': 619, 'obs2': 2637,
                           'queries': int(sum(len(dumps[mi]['k96']['rec']) for mi in (0, 1))),
                           'note': 'G{1} atempo same-recording evaluation (upper-bound leak for F3)'},
               'anchors': ANCHORS, 'core3': [F.FEATS[i] for i in CORE3],
               'definition': 'final = r4_best DTW + sum beta_j * z_pair(aux_j), pair z per mode over all shortlist pairs',
               'configs': {}}
    def save():
        out_path.write_text(json.dumps(res, ensure_ascii=False, indent=1))
    t_start = time.time()
    timed_out = False
    auxz = {}  # (rule, mode) -> dict
    auxz_meta = {}
    for rn in dumps[0]:
        auxz[rn] = {}
        for mi in (0, 1):
            cache_path = WORK / f'auxz_{rn}_{mi}.npz'
            meta_path = WORK / f'auxz_{rn}_{mi}.json'
            if cache_path.exists() and meta_path.exists():
                zz = np.load(str(cache_path))
                entry = {k: zz[k] for k in zz.files}
                auxz_meta[f'{rn}|{mi}'] = json.loads(meta_path.read_text())
                auxz[rn][mi] = entry
                continue
            d = dumps[mi][rn]
            z_trans, zs, st_trans = trans_aux_z(mi, d)
            entry = {'trans_all': z_trans, **zs}
            meta = {'trans_stats': st_trans}
            for ai, an in enumerate(ANCHORS):
                C_full = f3_full_cost(feat[mi, :, ai, :], CORE3)
                c_pair = pair_f3_cost(d, C_full)
                zf, stf = zscore_pairs(c_pair)
                entry[f'f3:{an}'] = zf
                meta[f'f3:{an}:stats'] = {'raw_mean': stf['mean'], 'raw_std': stf['std']}
                del C_full
            np.savez_compressed(str(cache_path), **entry)
            meta_path.write_text(json.dumps(meta, ensure_ascii=False))
            auxz_meta[f'{rn}|{mi}'] = meta
            auxz[rn][mi] = entry
    res['aux_stats'] = auxz_meta

    # feature-only ranking (over all 3,256 labels) for each anchor
    if 'feature_only_ranking' not in res:
        feat_only = {}
        for ai, an in enumerate(ANCHORS):
            fo = {}
            for mi in (0, 1):
                C_full = f3_full_cost(feat[mi, :, ai, :], CORE3)
                truth = st['modes'][mi]['q_truth']
                S = C_full[truth]  # dense cost (same for all rates of a label)
                m, _ = r7_score_metrics(S, st['modes'][mi], mi)
                fo[MODES[mi]] = {'top1_strict_pct': m['top1_strict_pct'],
                                 'top1_equiv_pct': m['top1_equiv_pct'],
                                 'onset_acc_pct': m['onset_acc_pct']}
                del S, C_full
            feat_only[an] = fo
        res['feature_only_ranking'] = feat_only
        save()
    print('feature-only:', json.dumps(res['feature_only_ranking'], ensure_ascii=False), flush=True)

    base_masks, base_summ = {}, {}
    for rn in dumps[0]:
        s_, mk, _ = run_config(rn, lambda mi, d: ())
        base_masks[rn] = mk
        base_summ[rn] = s_
        res['configs'][f'baseline_{rn}'] = s_
    save()

    MASKS_PATH = WORK / 'r8-masks.npz'
    mask_store = {}
    if MASKS_PATH.exists():
        zz = np.load(str(MASKS_PATH))
        mask_store = {k: zz[k] for k in zz.files}

    def _terms(spec, mi):
        if spec[0] == 'trans':
            return ((auxz[cur_rn][mi]['trans_all'], spec[1]),)
        if spec[0] == 'f3':
            return ((auxz[cur_rn][mi][f'f3:{spec[1]}'], spec[2]),)
        if spec[0] == 'combo':
            return ((auxz[cur_rn][mi]['trans_all'], 4.0),
                    (auxz[cur_rn][mi][f'f3:{spec[1]}'], spec[2]))
        raise ValueError(spec)

    def store(key, rn, spec):
        nonlocal cur_rn
        cur_rn = rn
        if key in res['configs']:
            return res['configs'][key], None
        s_, mk, pred = run_config(rn, lambda mi, d: _terms(spec, mi), want_pred=False)
        s_['rule'] = rn
        s_['aux'] = list(spec)
        s_['paired'] = {k: paired(base_masks[rn], mk, k) for k in ('strict', 'equiv', 'strict5', 'equiv5')}
        s_['paired_vs_baseline_of_same_rule'] = True
        res['configs'][key] = s_
        for mi in (0, 1):
            for k in ('strict', 'equiv', 'strict5', 'equiv5'):
                mask_store[f'{key}|m{mi}|{k}'] = mk[mi][k]
        save()
        return s_, mk

    schedule = []
    for rn in dumps[0]:
        for beta in [1.0, 2.0, 4.0, 8.0]:
            schedule.append((f'{rn}_trans_b{beta}', rn, ('trans', beta)))
    for rn in dumps[0]:
        for an in ANCHORS:
            for beta in [1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0]:
                schedule.append((f'{rn}_f3_{an}_b{beta}', rn, ('f3', an, beta)))
    for rn in ('k96', 'k256'):
        for an in ANCHORS:
            for beta in [2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0]:
                schedule.append((f'{rn}_trans_b4_f3_{an}_b{beta}', rn, ('combo', an, beta)))
    cur_rn = None
    for key, rn, spec in schedule:
        if time.time() - t_start > a.time_budget:
            timed_out = True
            break
        if key in res['configs']:
            continue
        s_, mk = store(key, rn, spec)
        print(f'{key}: strict {s_["top1_strict_pct"]} equiv {s_["top1_equiv_pct"]} '
              f'normal {s_["by_mode"][0]["top1_equiv_pct"]} whisper {s_["by_mode"][1]["top1_equiv_pct"]} '
              f'eq flip +{s_["paired"]["equiv"]["gain"]}/-{s_["paired"]["equiv"]["loss"]} '
              f'p={s_["paired"]["equiv"]["p_two_sided"]} [{time.time() - t_start:.0f}s]', flush=True)
    np.savez_compressed(str(MASKS_PATH), **mask_store)
    save()
    print(f'sweep elapsed {time.time() - t_start:.0f}s done={len(res["configs"])}/{len(schedule) + len(dumps[0])} '
          f'timed_out={timed_out}', flush=True)
    if timed_out:
        sys.exit(3)


def r7_score_metrics(S, st_mode, mi):
    """Dense score metrics (same arithmetic as round-7 score_metrics)."""
    import r7_eval as E
    return E.score_metrics(S, st_mode, mi)


if __name__ == '__main__':
    main()
