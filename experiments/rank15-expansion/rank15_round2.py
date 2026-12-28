#!/usr/bin/env python3
"""Rank15 round-2 evaluation (synthetic-only): mode-separated galleries, shortlist
redesign, and multi-rate gallery templates.

Builds on the pinned WK15CAN2 bank plus the experimental WK15OBS2 DB:
  experiments/rank15-expansion/rank15-observations-exp-v2.bin

Subcommands (each writes one JSON file; `merge` combines them):
  part-a   mode-separated galleries (H1/H4) + exhaustive sample + round-1 reproduction check
  part-b1  shortlist redesign: hamming-8 sweep, 3-phase multi-key, hamming-32 sweep
  part-b2  shortlist redesign: dtw12 coarse sweep, two-stage rerank, coarse-only ranking
  part-c1  multi-rate gallery templates G{1,2}, G{1,1.5,3}, G{1,2,4}, G{1,3}
  part-c2  multi-rate gallery baseline G{1} + leave-one-speed-out (4 held-out speeds)
  merge    combine part files into round2-metrics.json

No arguments -> usage. Requires numpy only for actual evaluation. Everything is
deterministic (seed 20261228). The pinned bank is read-only and SHA-checked.
"""
import argparse
import json
import pathlib
import sys
import time
from collections import defaultdict

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
try:
    import numpy as np
    import rank15_core as core
    _IMPORT_ERROR = None
except ImportError as _e:  # numpy absent on a bare runner: no-arg usage still works
    np = None
    core = None
    _IMPORT_ERROR = _e

SEED = 20261228
ASSET_REL = 'android-appbot/app/src/main/assets/dictation-candidates/rank15-public-syllables-v2.bin'
EXP_BIN = HERE / 'rank15-observations-exp-v2.bin'
RATES = ('1', '1.5', '2', '3', '4')
MODES = ('normal', 'whisper_variant')
SCOPE = ('SYNTHETIC_EXPERIMENTAL_ONLY: eSpeak-NG WASM 1.52-dev ko / ko+whisper, atempo 1..4x. '
         'Retrieval diagnostics, not human whisper recognition accuracy.')
LATENCY_NOTE = 'host numpy/python port, single process, 4-core container; not Android device timing'


def _need_numpy():
    if np is None or core is None:
        raise SystemExit(f'numpy/rank15_core unavailable ({_IMPORT_ERROR}); install numpy first (pip install numpy)')


# --------------------------------------------------------------------------
# data loading
# --------------------------------------------------------------------------
def load_combined(sdk):
    sdk = pathlib.Path(sdk)
    raw = (sdk / ASSET_REL).read_bytes()
    if core.sha256(raw) != core.CAN2_SHA or len(raw) != core.CAN2_SIZE:
        raise SystemExit('pinned WK15CAN2 bank SHA/size mismatch')
    bank = core.parse_can2(raw)
    exp = core.parse_exp_bin(EXP_BIN.read_bytes())
    rows = []
    for src in (bank, exp['rows']):
        for r in src:
            rows.append({'codepoint': r['codepoint'], 'codes': r['codes'],
                         'mode_index': r['mode_index'], 'rate_index': r['rate_index']})
    return rows


def sample_phase(seq, count, phase, denom):
    n = len(seq)
    return [seq[min(n - 1, int(np.rint((n - 1) * (i + phase) / denom)))] for i in range(count)]


def prep_codes(codes):
    return {
        'q8': np.array(core.sampled(codes, 8), dtype=np.uint16),
        'q12': np.array(core.sampled(codes, 12), dtype=np.uint16),
        'q24': np.array(core.sampled(codes, 24), dtype=np.uint16),
        'q32': np.array(core.sampled(codes, 32), dtype=np.uint16),
        'q8a': np.array(sample_phase(codes, 8, 0.5, 8), dtype=np.uint16),
        'q8b': np.array(sample_phase(codes, 8, 1.0, 8), dtype=np.uint16),
    }


def build_gallery(rows):
    labels = sorted({r['codepoint'] for r in rows})
    lidx = {cp: i for i, cp in enumerate(labels)}
    obs_label = np.array([lidx[r['codepoint']] for r in rows], dtype=np.int32)
    preps = [prep_codes(r['codes']) for r in rows]
    g = {'labels': labels, 'lidx': lidx, 'obs_label': obs_label, 'n': len(labels), 'obs': len(rows)}
    for key in ('q8', 'q12', 'q24', 'q32', 'q8a', 'q8b'):
        g[key] = np.array([p[key] for p in preps], dtype=np.uint16)
    return g


# --------------------------------------------------------------------------
# scoring helpers (same arithmetic as rank15_core / Rank15CandidateSearch port)
# --------------------------------------------------------------------------
def dtw_batch(q, refs, band):
    n = len(q)
    m = refs.shape[0]
    prev = np.full((m, n + 1), 30000, dtype=np.int32)
    prev[:, 0] = 0
    for i in range(1, n + 1):
        cur = np.full((m, n + 1), 30000, dtype=np.int32)
        lo, hi = max(1, i - band), min(n, i + band)
        for j in range(lo, hi + 1):
            d = core.POPCOUNT[np.bitwise_xor(q[i - 1], refs[:, j - 1])].astype(np.int32)
            if i == 1 and j == 1:
                cur[:, j] = 2 * d
            else:
                cur[:, j] = np.minimum(np.minimum(prev[:, j - 1] + 2 * d, prev[:, j] + d),
                                       cur[:, j - 1] + d)
        prev = cur
    return prev[:, n]


def per_label_min(scores, obs_label, n):
    out = np.full(n, 30000, dtype=np.int32)
    np.minimum.at(out, obs_label, scores)
    return out


def coarse_scores(g, prep, family):
    """Per-observation score for a coarse family."""
    if family == 'h8':
        return core.POPCOUNT[np.bitwise_xor(g['q8'], prep['q8'])].sum(axis=1, dtype=np.int32)
    if family == 'hamm32':
        return core.POPCOUNT[np.bitwise_xor(g['q32'], prep['q32'])].sum(axis=1, dtype=np.int32)
    if family == 'mk3':
        s = core.POPCOUNT[np.bitwise_xor(g['q8'], prep['q8'])].sum(axis=1, dtype=np.int32)
        s2 = core.POPCOUNT[np.bitwise_xor(g['q8a'], prep['q8a'])].sum(axis=1, dtype=np.int32)
        s3 = core.POPCOUNT[np.bitwise_xor(g['q8b'], prep['q8b'])].sum(axis=1, dtype=np.int32)
        return np.minimum(s, np.minimum(s2, s3))
    if family == 'dtw12':
        return dtw_batch(prep['q12'], g['q12'], 3)
    raise ValueError(family)


FAMILY_POINTS = {'h8': 8, 'hamm32': 32, 'mk3': 8, 'dtw12': 12}


def _ms_stats(vals):
    if not vals:
        return None
    a = np.array(vals)
    return {'mean': round(float(a.mean()), 3), 'p50': round(float(np.median(a)), 3),
            'p95': round(float(np.percentile(a, 95)), 3)}


def _pct(x, d):
    return round(100.0 * x / d, 3) if d else None


# --------------------------------------------------------------------------
# sweep one coarse family over one (gallery, query set) pair for several k
# --------------------------------------------------------------------------
def eval_family_sweep(g, qrows, preps, family, k_configs, coarse_rank=False):
    """k_configs: list of (k, cap). Returns {k: summary} with timing stats.

    A query's shortlist is the k smallest per-label coarse scores (ties included);
    if more than cap labels are selected the query overflows and counts as a miss.
    Fine scores are the 24-point +-4 band weighted Hamming DTW over the selected
    labels' observations; top-1/top-5 are strict (ties rejected) over all queries.
    """
    lidx = g['lidx']
    n = len(qrows)
    nmax = g['n']
    ks = [k for k, _ in k_configs]
    kmax = max(ks)
    st = {k: {'queries': 0, 'rec': 0, 't1': 0, 't5': 0, 'ov': 0, 'cand': 0, 'clist': [],
              'bym': defaultdict(lambda: {'q': 0, 'r': 0, 't1': 0, 't5': 0}),
              'byr': defaultdict(lambda: {'q': 0, 'r': 0, 't1': 0, 't5': 0}),
              'c1': 0, 'c5': 0} for k in ks}
    coarse_ms, fine_ms = [], []
    for i, qr in enumerate(qrows):
        truth = lidx.get(qr['codepoint'])
        mode = MODES[qr['mode_index']]
        rate = RATES[qr['rate_index']]
        for k in ks:
            st[k]['queries'] += 1
            st[k]['bym'][mode]['q'] += 1
            st[k]['byr'][rate]['q'] += 1
        if truth is None:
            for k in ks:
                st[k]['ov'] += 1
            continue
        t0 = time.perf_counter()
        per_label = per_label_min(coarse_scores(g, preps[i], family), g['obs_label'], nmax)
        t1 = time.perf_counter()
        coarse_ms.append(1000 * (t1 - t0))
        sels = {}
        for k in ks:
            kk = min(k, nmax)
            cut = np.partition(per_label, kk - 1)[kk - 1]
            sels[k] = (cut, np.flatnonzero(per_label <= cut))
        # largest k whose tie-included selection fits its cap (nested sets)
        eligible = [(k, cap) for k, cap in k_configs if len(sels[k][1]) <= cap]
        fine = None
        t2 = t1
        if eligible:
            big = max(k for k, _ in eligible)
            sel_big = sels[big][1]
            idx = np.flatnonzero(np.isin(g['obs_label'], sel_big))
            d = dtw_batch(preps[i]['q24'], g['q24'][idx], 4)
            fine = np.full(nmax, 30000, dtype=np.int32)
            np.minimum.at(fine, g['obs_label'][idx], d)
            t2 = time.perf_counter()
            fine_ms.append(1000 * (t2 - t1))
        for k, cap in k_configs:
            s = st[k]
            cut, sel = sels[k]
            s['cand'] += len(sel)
            s['clist'].append(len(sel))
            if len(sel) > cap or fine is None:
                s['ov'] += 1
                continue
            if per_label[truth] > cut:
                continue
            s['rec'] += 1
            s['bym'][mode]['r'] += 1
            s['byr'][rate]['r'] += 1
            dt = int(fine[truth])
            le = int((fine[sel] <= dt).sum())
            ok1, ok5 = le == 1, le <= 5
            s['t1'] += int(ok1); s['t5'] += int(ok5)
            s['bym'][mode]['t1'] += int(ok1); s['bym'][mode]['t5'] += int(ok5)
            s['byr'][rate]['t1'] += int(ok1); s['byr'][rate]['t5'] += int(ok5)
            if coarse_rank:
                cs = per_label[sel]
                cd = int(per_label[truth])
                cle = int((cs <= cd).sum())
                s['c1'] += int(cle == 1); s['c5'] += int(cle <= 5)

    out = {}
    for k, cap in k_configs:
        s = st[k]
        nq = s['queries']
        d = {
            'family': family, 'coarse_points': FAMILY_POINTS[family], 'k': k, 'cap': cap,
            'queries': nq,
            'shortlist_contains_truth': s['rec'], 'shortlist_recall_pct': _pct(s['rec'], nq),
            'top1_strict': s['t1'], 'top1_pct': _pct(s['t1'], nq),
            'top5_strict': s['t5'], 'top5_pct': _pct(s['t5'], nq),
            'overflow': s['ov'], 'overflow_pct': _pct(s['ov'], nq),
            'avg_candidates': round(s['cand'] / nq, 1) if nq else None,
            'p95_candidates': int(np.percentile(s['clist'], 95)) if s['clist'] else None,
            'latency_ms_per_query_host': {
                'coarse': _ms_stats(coarse_ms), 'fine_dtw24': _ms_stats(fine_ms),
                'total_mean': round(_ms_stats(coarse_ms)['mean'] + _ms_stats(fine_ms)['mean'], 3)
                if coarse_ms and fine_ms else None,
                'note': LATENCY_NOTE},
            'by_mode': {m: {'queries': v['q'], 'recall': v['r'], 'recall_pct': _pct(v['r'], v['q']),
                            'top1': v['t1'], 'top1_pct': _pct(v['t1'], v['q']),
                            'top5': v['t5'], 'top5_pct': _pct(v['t5'], v['q'])}
                        for m, v in sorted(s['bym'].items())},
            'by_rate': {r: {'queries': v['q'], 'recall': v['r'], 'recall_pct': _pct(v['r'], v['q']),
                            'top1': v['t1'], 'top1_pct': _pct(v['t1'], v['q']),
                            'top5': v['t5'], 'top5_pct': _pct(v['t5'], v['q'])}
                        for r, v in sorted(s['byr'].items())},
        }
        if coarse_rank:
            d['coarse_ranked_only'] = {'top1_strict': s['c1'], 'top1_pct': _pct(s['c1'], nq),
                                       'top5_strict': s['c5'], 'top5_pct': _pct(s['c5'], nq),
                                       'note': 'same selected labels, ranked by the coarse score instead of fine dtw24'}
        out[k] = d
    return out


def _merge_breakdown(items):
    """items: list of breakdown dicts {key: {queries, recall, top1, top5, ...}} from per-mode runs."""
    acc = {}
    for b in items:
        for key, v in b.items():
            a = acc.setdefault(key, {'queries': 0, 'recall': 0, 'top1': 0, 'top5': 0})
            a['queries'] += v['queries']; a['recall'] += v['recall']
            a['top1'] += v['top1']; a['top5'] += v['top5']
    return {key: {'queries': v['queries'], 'recall': v['recall'], 'recall_pct': _pct(v['recall'], v['queries']),
                  'top1': v['top1'], 'top1_pct': _pct(v['top1'], v['queries']),
                  'top5': v['top5'], 'top5_pct': _pct(v['top5'], v['queries'])}
            for key, v in sorted(acc.items())}


def combine_summaries(parts):
    """Combine per-mode summaries of the same config into one totals summary."""
    first = parts[0]
    tot = {'queries': 0, 'shortlist_contains_truth': 0, 'top1_strict': 0, 'top5_strict': 0, 'overflow': 0}
    by_mode, by_rate = {}, {}
    lat, fine_lat, cand_w = [], [], 0
    c1 = c5 = 0
    for p in parts:
        for key in tot:
            tot[key] += p[key]
        by_mode.update(p['by_mode'])
        lat.append(p['latency_ms_per_query_host']['coarse']['mean'])
        fine_lat.append(p['latency_ms_per_query_host']['fine_dtw24']['mean'])
        cand_w += p['avg_candidates'] * p['queries']
        if 'coarse_ranked_only' in p:
            c1 += p['coarse_ranked_only']['top1_strict']
            c5 += p['coarse_ranked_only']['top5_strict']
    by_rate = _merge_breakdown([p['by_rate'] for p in parts])
    n = tot['queries']
    out = {
        'family': first['family'], 'coarse_points': first['coarse_points'], 'k': first['k'], 'cap': first['cap'],
        'queries': n,
        'shortlist_contains_truth': tot['shortlist_contains_truth'],
        'shortlist_recall_pct': _pct(tot['shortlist_contains_truth'], n),
        'top1_strict': tot['top1_strict'], 'top1_pct': _pct(tot['top1_strict'], n),
        'top5_strict': tot['top5_strict'], 'top5_pct': _pct(tot['top5_strict'], n),
        'overflow': tot['overflow'], 'overflow_pct': _pct(tot['overflow'], n),
        'avg_candidates': round(cand_w / n, 1) if n else None,
        'p95_candidates_max_mode': max(p['p95_candidates'] or 0 for p in parts),
        'host_latency_ms_per_query': {
            'coarse_mean': round(sum(lat) / len(lat), 3), 'fine_mean': round(sum(fine_lat) / len(fine_lat), 3),
            'total_mean': round((sum(lat) + sum(fine_lat)) / len(lat), 3), 'note': LATENCY_NOTE},
        'by_mode': by_mode, 'by_rate': by_rate,
    }
    if 'coarse_ranked_only' in first:
        out['coarse_ranked_only'] = {'top1_strict': c1, 'top1_pct': _pct(c1, n),
                                     'top5_strict': c5, 'top5_pct': _pct(c5, n)}
    return out


def eval_config(g, qrows, preps, family, k, cap, coarse_rank=False):
    return eval_family_sweep(g, qrows, preps, family, [(k, cap)], coarse_rank=coarse_rank)[k]


def exhaustive_sample(g, qrows, lidx, sample_n, rng, split_name):
    idxs = rng.choice(len(qrows), size=min(sample_n, len(qrows)), replace=False)
    t1 = t5 = n = 0
    ranks = []
    for i in idxs:
        qr = qrows[int(i)]
        truth = lidx.get(qr['codepoint'])
        if truth is None:
            continue
        prep = prep_codes(qr['codes'])
        d = dtw_batch(prep['q24'], g['q24'], 4)
        per_label = per_label_min(d, g['obs_label'], g['n'])
        dt = int(per_label[truth])
        le = int((per_label <= dt).sum())
        lt = int((per_label < dt).sum())
        t1 += int(le == 1); t5 += int(le <= 5); ranks.append(1 + lt); n += 1
    return {'split': split_name, 'queries': n,
            'definition': 'exhaustive min-distance over every gallery label with fine dtw24 (+-4 band); no shortlist',
            'top1_strict': t1, 'top1_pct': _pct(t1, n), 'top5_strict': t5, 'top5_pct': _pct(t5, n),
            'rank_mean': round(sum(ranks) / n, 3) if n else None,
            'rank_median': sorted(ranks)[n // 2] if n else None, 'rank_max': max(ranks) if ranks else None}


def subset_queries(rows, mode=None, rates=None, not_rate=None):
    out = []
    for r in rows:
        if mode is not None and r['mode_index'] != mode:
            continue
        if rates is not None and RATES[r['rate_index']] not in rates:
            continue
        if not_rate is not None and RATES[r['rate_index']] == not_rate:
            continue
        out.append(r)
    return out


def preps_for(qrows):
    return [prep_codes(q['codes']) for q in qrows]


# --------------------------------------------------------------------------
# part A: mode-separated galleries (baseline shortlist h8 k=24 cap=40)
# --------------------------------------------------------------------------
def part_a(sdk, out_path, sample_n=200):
    _need_numpy()
    combined = load_combined(sdk)
    rng = np.random.default_rng(SEED)
    res = {'schema': 'rank15-round2-partA-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE,
           'rule': 'baseline shortlist: 8-point sampled Hamming, top-24 labels, overflow cap 40 (same as round 1)'}

    gal_mixed = subset_queries(combined, rates={'1'})
    qry_mixed = subset_queries(combined, not_rate='1')
    g_m = build_gallery(gal_mixed)
    r_m = eval_config(g_m, qry_mixed, preps_for(qry_mixed), 'h8', 24, 40)
    res['reproduction_check_h1_mixed_round1_rule'] = {
        'queries': r_m['queries'], 'shortlist_contains_truth': r_m['shortlist_contains_truth'],
        'top1_strict': r_m['top1_strict'], 'top5_strict': r_m['top5_strict'], 'overflow': r_m['overflow'],
        'expected_from_round1': {'queries': 24628, 'shortlist_contains_truth': 14610,
                                 'top1_strict': 9010, 'top5_strict': 13764, 'overflow': 240},
        'matches_round1': (r_m['queries'] == 24628 and r_m['shortlist_contains_truth'] == 14610
                           and r_m['top1_strict'] == 9010 and r_m['top5_strict'] == 13764
                           and r_m['overflow'] == 240)}
    print('reproduction check matches round1:', res['reproduction_check_h1_mixed_round1_rule']['matches_round1'], flush=True)

    h1_parts, h1_exh = [], []
    for mode in (0, 1):
        gal = subset_queries(combined, mode=mode, rates={'1'})
        qry = subset_queries(combined, mode=mode, not_rate='1')
        g = build_gallery(gal)
        h1_parts.append(eval_config(g, qry, preps_for(qry), 'h8', 24, 40))
        h1_exh.append(exhaustive_sample(g, qry, g['lidx'], sample_n, rng, f'H1_mode_separated_{MODES[mode]}'))
    h1 = combine_summaries(h1_parts)
    h1['definition'] = ('gallery = rate 1 of the query mode only; queries = rates 1.5/2/3/4 of the same mode '
                        '(both banks combined; 24,628 queries)')
    h1['gallery_obs_total'] = 2 * len(subset_queries(combined, mode=0, rates={'1'}))
    h1['by_mode'] = {m: {**v, 'by_rate': p['by_rate']} for m, v in h1['by_mode'].items()
                     for p in h1_parts if m in p['by_mode']}
    res['H1_mode_separated'] = h1
    res['H1_mode_separated_exhaustive_sample'] = h1_exh

    exp_rows = combined[-26370:]
    h4_parts, h4_exh = [], []
    for mode in (0, 1):
        gal = subset_queries(exp_rows, mode=mode, rates={'1'})
        qry = subset_queries(exp_rows, mode=mode, not_rate='1')
        g = build_gallery(gal)
        h4_parts.append(eval_config(g, qry, preps_for(qry), 'h8', 24, 40))
        h4_exh.append(exhaustive_sample(g, qry, g['lidx'], sample_n, rng, f'H4_exp_only_mode_separated_{MODES[mode]}'))
    h4 = combine_summaries(h4_parts)
    h4['definition'] = ('gallery = WK15OBS2-only rate 1 of the query mode; queries = WK15OBS2 rates 1.5/2/3/4 '
                        'of the same mode (21,096 queries)')
    h4['by_mode'] = {m: {**v, 'by_rate': p['by_rate']} for m, v in h4['by_mode'].items()
                     for p in h4_parts if m in p['by_mode']}
    res['H4_exp_only_mode_separated'] = h4
    res['H4_exp_only_mode_separated_exhaustive_sample'] = h4_exh
    for key in ('H1_mode_separated', 'H4_exp_only_mode_separated'):
        v = res[key]
        print(key, 'queries', v['queries'], 'recall', v['shortlist_recall_pct'], 'top1', v['top1_pct'], 'top5', v['top5_pct'], flush=True)
    _write(out_path, res)
    return res


# --------------------------------------------------------------------------
# part B: shortlist redesign on H1 mode-separated galleries
# --------------------------------------------------------------------------
def _mode_separated_h1_galleries(combined):
    out = {}
    for mode in (0, 1):
        gal = subset_queries(combined, mode=mode, rates={'1'})
        g = build_gallery(gal)
        qry = subset_queries(combined, mode=mode, not_rate='1')
        out[MODES[mode]] = (g, qry, preps_for(qry))
    return out


def _run_families(combined, families, out_path, schema):
    gals = _mode_separated_h1_galleries(combined)
    res = {'schema': schema, 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'), 'scope': SCOPE,
           'definition': ('H1 mode-separated: for each mode, gallery = rate 1 observations of that mode '
                          '(3,256 labels x 1 obs); queries = rates 1.5/2/3/4 of that mode (12,314 each, 24,628 total). '
                          'Shortlist = k smallest per-label coarse scores (ties included; >cap => overflow miss); '
                          'fine = 24-point +-4 band weighted Hamming DTW over shortlisted labels. '
                          'Top-1/top-5 are strict (ties rejected) over all queries.'),
           'configs': {}}
    for name, family, k_configs, coarse_rank in families:
        parts = []
        for mode_name, (g, qry, preps) in gals.items():
            sw = eval_family_sweep(g, qry, preps, family, k_configs, coarse_rank=coarse_rank)
            parts.append(sw)
        for k, cap in k_configs:
            comb = combine_summaries([p[k] for p in parts])
            res['configs'][name(k)] = comb
            print(f'{name(k)}: recall {comb["shortlist_recall_pct"]}% top1 {comb["top1_pct"]}% '
                  f'top5 {comb["top5_pct"]}% ov {comb["overflow"]} total_ms {comb["host_latency_ms_per_query"]["total_mean"]}', flush=True)
    _write(out_path, res)
    return res


def part_b1(sdk, out_path):
    _need_numpy()
    combined = load_combined(sdk)
    families = [
        (lambda k: f'h8_k{k}_cap{40 if k == 24 else 2 * k}', 'h8', [(24, 40), (48, 96), (96, 192), (192, 384)], False),
        (lambda k: f'mk3_k{k}_cap{2 * k}', 'mk3', [(24, 48), (48, 96)], False),
        (lambda k: f'hamm32_k{k}_cap{2 * k}', 'hamm32', [(24, 48), (48, 96), (96, 192), (192, 384)], False),
    ]
    return _run_families(combined, families, out_path, 'rank15-round2-partB1-v1')


def part_b2(sdk, out_path):
    _need_numpy()
    combined = load_combined(sdk)
    families = [
        (lambda k: f'dtw12_k{k}_cap{2 * k}', 'dtw12', [(24, 48), (48, 96), (96, 192), (192, 384)], True),
    ]
    res = _run_families(combined, families, out_path, 'rank15-round2-partB2-v1')

    # two-stage rerank: hamm32 top-256 -> dtw12 (12-point +-3) top-48 -> fine dtw24
    gals = _mode_separated_h1_galleries(combined)
    M, K, CAP = 256, 48, 96
    parts = []
    for mode_name, (g, qry, preps) in gals.items():
        lidx = g['lidx']
        n = len(qry)
        rec = t1 = t5 = ov = 0
        cand = []
        cms, fms, rms = [], [], []
        bym = defaultdict(lambda: {'q': 0, 'r': 0, 't1': 0, 't5': 0})
        byr = defaultdict(lambda: {'q': 0, 'r': 0, 't1': 0, 't5': 0})
        for i, qr in enumerate(qry):
            truth = lidx.get(qr['codepoint'])
            rate = RATES[qr['rate_index']]
            bym[mode_name]['q'] += 1; byr[rate]['q'] += 1
            if truth is None:
                ov += 1; continue
            t0 = time.perf_counter()
            per_label = per_label_min(coarse_scores(g, preps[i], 'hamm32'), g['obs_label'], g['n'])
            cut1 = np.partition(per_label, min(M, g['n']) - 1)[min(M, g['n']) - 1]
            sel1 = np.flatnonzero(per_label <= cut1)
            t1_ = time.perf_counter()
            if len(sel1) <= M * 2:
                idx1 = np.flatnonzero(np.isin(g['obs_label'], sel1))
                d12 = dtw_batch(preps[i]['q12'], g['q12'][idx1], 3)
                mid = np.full(g['n'], 30000, dtype=np.int32)
                np.minimum.at(mid, g['obs_label'][idx1], d12)
                cut2 = np.partition(mid[sel1], min(K, len(sel1)) - 1)[min(K, len(sel1)) - 1]
                sel = sel1[mid[sel1] <= cut2]
                t2 = time.perf_counter()
                idx2 = np.flatnonzero(np.isin(g['obs_label'], sel))
                d24 = dtw_batch(preps[i]['q24'], g['q24'][idx2], 4)
                fine = np.full(g['n'], 30000, dtype=np.int32)
                np.minimum.at(fine, g['obs_label'][idx2], d24)
                t3 = time.perf_counter()
            else:
                sel = sel1; t2 = t3 = t1_
                fine = None
            cand.append(len(sel))
            cms.append(1000 * (t1_ - t0)); rms.append(1000 * (t2 - t1_)); fms.append(1000 * (t3 - t2))
            if len(sel) > CAP or fine is None or truth not in set(sel.tolist()):
                if len(sel) > CAP or fine is None:
                    ov += 1
                continue
            rec += 1; bym[mode_name]['r'] += 1; byr[rate]['r'] += 1
            dt = int(fine[truth])
            le = int((fine[sel] <= dt).sum())
            ok1, ok5 = le == 1, le <= 5
            t1 += int(ok1); t5 += int(ok5)
            bym[mode_name]['t1'] += int(ok1); bym[mode_name]['t5'] += int(ok5)
            byr[rate]['t1'] += int(ok1); byr[rate]['t5'] += int(ok5)
        parts.append({
            'queries': n, 'shortlist_contains_truth': rec, 'shortlist_recall_pct': _pct(rec, n),
            'top1_strict': t1, 'top1_pct': _pct(t1, n), 'top5_strict': t5, 'top5_pct': _pct(t5, n),
            'overflow': ov, 'avg_candidates': round(sum(cand) / len(cand), 1) if cand else None,
            'latency_ms_per_query_host': {'coarse': _ms_stats(cms), 'rerank_dtw12': _ms_stats(rms),
                                          'fine_dtw24': _ms_stats(fms),
                                          'note': LATENCY_NOTE},
            'by_mode': {m: {'queries': v['q'], 'recall': v['r'], 'recall_pct': _pct(v['r'], v['q']),
                            'top1': v['t1'], 'top1_pct': _pct(v['t1'], v['q']),
                            'top5': v['t5'], 'top5_pct': _pct(v['t5'], v['q'])} for m, v in bym.items()},
            'by_rate': {r: {'queries': v['q'], 'recall': v['r'], 'recall_pct': _pct(v['r'], v['q']),
                            'top1': v['t1'], 'top1_pct': _pct(v['t1'], v['q']),
                            'top5': v['t5'], 'top5_pct': _pct(v['t5'], v['q'])} for r, v in byr.items()},
        })
    tot = {'queries': 0, 'shortlist_contains_truth': 0, 'top1_strict': 0, 'top5_strict': 0, 'overflow': 0}
    for p in parts:
        for key in tot:
            tot[key] += p[key]
    n = tot['queries']
    res['configs']['rerank_hamm32_256_dtw12_48'] = {
        'family': 'two-stage: hamm32 top-256 -> dtw12 top-48 -> fine dtw24', 'k': K, 'cap': CAP,
        'queries': n, 'shortlist_contains_truth': tot['shortlist_contains_truth'],
        'shortlist_recall_pct': _pct(tot['shortlist_contains_truth'], n),
        'top1_strict': tot['top1_strict'], 'top1_pct': _pct(tot['top1_strict'], n),
        'top5_strict': tot['top5_strict'], 'top5_pct': _pct(tot['top5_strict'], n),
        'overflow': tot['overflow'], 'overflow_pct': _pct(tot['overflow'], n),
        'host_latency_ms_per_query': {
            'coarse_mean': round(sum(p['latency_ms_per_query_host']['coarse']['mean'] for p in parts) / 2, 3),
            'rerank_mean': round(sum(p['latency_ms_per_query_host']['rerank_dtw12']['mean'] for p in parts) / 2, 3),
            'fine_mean': round(sum(p['latency_ms_per_query_host']['fine_dtw24']['mean'] for p in parts) / 2, 3),
            'total_mean': round(sum(p['latency_ms_per_query_host']['coarse']['mean']
                                    + p['latency_ms_per_query_host']['rerank_dtw12']['mean']
                                    + p['latency_ms_per_query_host']['fine_dtw24']['mean'] for p in parts) / 2, 3),
            'note': LATENCY_NOTE},
        'by_mode': {m: v for p in parts for m, v in p['by_mode'].items()},
        'by_rate': _merge_breakdown([p['by_rate'] for p in parts]),
    }
    c = res['configs']['rerank_hamm32_256_dtw12_48']
    print(f'rerank_hamm32_256_dtw12_48: recall {c["shortlist_recall_pct"]}% top1 {c["top1_pct"]}% '
          f'top5 {c["top5_pct"]}% total_ms {c["host_latency_ms_per_query"]["total_mean"]}', flush=True)
    _write(out_path, res)
    return res


# --------------------------------------------------------------------------
# part C: multi-rate gallery templates (mode-separated, shortlist = hamm32 k=96 cap=192)
# --------------------------------------------------------------------------
TEMPLATE_SHORTLIST = ('hamm32', 96, 192)


def run_template(combined, template_id, gallery_rates, query_rates, baseline_obs):
    family, k, cap = TEMPLATE_SHORTLIST
    tot = {'queries': 0, 'shortlist_contains_truth': 0, 'top1_strict': 0, 'top5_strict': 0, 'overflow': 0}
    by_mode, by_rate = {}, {}
    rates_parts = []
    lat_c, lat_f, cand_w = [], [], 0
    g_obs = 0
    all_labels = set()
    for mode in (0, 1):
        gal = subset_queries(combined, mode=mode, rates=set(gallery_rates))
        g = build_gallery(gal)
        qry = subset_queries(combined, mode=mode, rates=set(query_rates))
        r = eval_config(g, qry, preps_for(qry), family, k, cap)
        g_obs += len(gal)
        all_labels |= set(g['labels'])
        by_mode.update(r['by_mode'])
        rates_parts.append(r['by_rate'])
        for key in tot:
            tot[key] += r[key]
        lat_c.append(r['latency_ms_per_query_host']['coarse']['mean'])
        lat_f.append(r['latency_ms_per_query_host']['fine_dtw24']['mean'])
        cand_w += r['avg_candidates'] * r['queries']
    by_rate = _merge_breakdown(rates_parts)
    n = tot['queries']
    return {
        'template': template_id, 'gallery_rates': list(gallery_rates), 'query_rates': list(query_rates),
        'gallery_obs_total': g_obs, 'gallery_labels': len(all_labels),
        'gallery_obs_ratio_vs_g1': round(g_obs / baseline_obs, 3),
        'shortlist_rule': {'family': family, 'k': k, 'cap': cap},
        'queries': n,
        'shortlist_contains_truth': tot['shortlist_contains_truth'],
        'shortlist_recall_pct': _pct(tot['shortlist_contains_truth'], n),
        'top1_strict': tot['top1_strict'], 'top1_pct': _pct(tot['top1_strict'], n),
        'top5_strict': tot['top5_strict'], 'top5_pct': _pct(tot['top5_strict'], n),
        'overflow': tot['overflow'], 'overflow_pct': _pct(tot['overflow'], n),
        'avg_candidates': round(cand_w / n, 1) if n else None,
        'host_latency_ms_per_query': {'coarse_mean': round(sum(lat_c) / 2, 3), 'fine_mean': round(sum(lat_f) / 2, 3),
                                      'total_mean': round((sum(lat_c) + sum(lat_f)) / 2, 3), 'note': LATENCY_NOTE},
        'by_mode': by_mode, 'by_rate': by_rate,
    }


def part_c1(sdk, out_path):
    _need_numpy()
    combined = load_combined(sdk)
    baseline_obs = 2 * len(subset_queries(combined, mode=0, rates={'1'}))
    templates = [
        ('G12', ('1', '2'), ('1.5', '3', '4')),
        ('G1_15_3', ('1', '1.5', '3'), ('2', '4')),
        ('G1_2_4', ('1', '2', '4'), ('1.5', '3')),
        ('G1_3', ('1', '3'), ('1.5', '2', '4')),
    ]
    res = {'schema': 'rank15-round2-partC1-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'templates': {}}
    for tid, gr, qr in templates:
        r = run_template(combined, tid, gr, qr, baseline_obs)
        res['templates'][tid] = r
        print(f'{tid}: gallery_obs {r["gallery_obs_total"]} (x{r["gallery_obs_ratio_vs_g1"]}) '
              f'queries {r["queries"]} recall {r["shortlist_recall_pct"]}% '
              f'top1 {r["top1_pct"]}% top5 {r["top5_pct"]}%', flush=True)
    _write(out_path, res)
    return res


def part_c2(sdk, out_path):
    _need_numpy()
    combined = load_combined(sdk)
    baseline_obs = 2 * len(subset_queries(combined, mode=0, rates={'1'}))
    res = {'schema': 'rank15-round2-partC2-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE, 'templates': {}}
    r = run_template(combined, 'G1_baseline', ('1',), ('1.5', '2', '3', '4'), baseline_obs)
    res['templates']['G1_baseline'] = r
    print(f'G1_baseline: queries {r["queries"]} recall {r["shortlist_recall_pct"]}% '
          f'top1 {r["top1_pct"]}% top5 {r["top5_pct"]}%', flush=True)
    for hold in ('1.5', '2', '3', '4'):
        gallery = tuple(x for x in RATES if x != hold)
        tid = f'LOSO_hold_{hold}'
        r = run_template(combined, tid, gallery, (hold,), baseline_obs)
        res['templates'][tid] = r
        print(f'{tid}: gallery_rates {r["gallery_rates"]} queries {r["queries"]} '
              f'recall {r["shortlist_recall_pct"]}% top1 {r["top1_pct"]}% top5 {r["top5_pct"]}%', flush=True)
    _write(out_path, res)
    return res


def part_b3(sdk, out_path, sample_per_mode=1000):
    """Prefix / Hamming-band bucket candidates (the 'prefix relaxation' option).

    Candidate sets come from exact bucket maps on the first k codes or on the first
    code within Hamming distance <= h (over the 6,720 valid 15-bit codes). Recall
    and candidate counts are measured over all 24,628 queries; top-1/top-5 (with the
    same fine dtw24 over the candidate labels) on a deterministic 1,000-per-mode
    sample (2,000 total), because the bucket sets are not ranked like a top-k list.
    """
    _need_numpy()
    combined = load_combined(sdk)
    rng = np.random.default_rng(SEED)
    valid_codes = np.array([c for c in range(32768) if core.valid_code(c)], dtype=np.uint16)
    res = {'schema': 'rank15-round2-partB3-v1', 'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
           'scope': SCOPE,
           'definition': ('H1 mode-separated; candidates = labels whose rate-1 observation of the same mode shares '
                          'a bucket with the query: exact first-k-code prefix, exact last code, or first code within '
                          'Hamming distance <= h (15-bit code, popcount). Recall/candidates over all 24,628 queries; '
                          'top-1/top-5 over a deterministic 2,000-query sample (1,000 per mode).'),
           'methods': {}}
    methods = ['prefix1_exact', 'prefix2_exact', 'prefix3_exact', 'last_exact',
               'first_hamming_le1', 'first_hamming_le2', 'first_hamming_le4']
    agg = {m: {'rec': 0, 'q': 0, 'cand': 0, 'clist': [], 's_q': 0, 's_rec': 0, 's_t1': 0, 's_t5': 0}
           for m in methods}
    for mode in (0, 1):
        gal = subset_queries(combined, mode=mode, rates={'1'})
        qry = subset_queries(combined, mode=mode, not_rate='1')
        g = build_gallery(gal)
        lidx = g['lidx']
        maps = {}
        for plen in (1, 2, 3):
            m = {}
            for r in gal:
                if len(r['codes']) >= plen:
                    m.setdefault(tuple(r['codes'][:plen]), set()).add(lidx[r['codepoint']])
            maps[plen] = m
        lastm = {}
        for r in gal:
            lastm.setdefault(r['codes'][-1], set()).add(lidx[r['codepoint']])
        sample_idx = set(rng.choice(len(qry), size=min(sample_per_mode, len(qry)), replace=False).tolist())
        for i, qr in enumerate(qry):
            truth = lidx[qr['codepoint']]
            codes = qr['codes']
            qc = codes[0]
            dists = core.POPCOUNT[np.bitwise_xor(valid_codes, np.uint16(qc))]
            cands = {}
            for plen in (1, 2, 3):
                cands[f'prefix{plen}_exact'] = maps[plen].get(tuple(codes[:plen]), set())
            cands['last_exact'] = lastm.get(codes[-1], set())
            for h in (1, 2, 4):
                s = set()
                for c in valid_codes[dists <= h]:
                    s |= maps[1].get((int(c),), set())
                cands[f'first_hamming_le{h}'] = s
            in_sample = i in sample_idx
            prep = prep_codes(codes) if in_sample else None
            for mname in methods:
                sel = cands[mname]
                a = agg[mname]
                a['q'] += 1; a['cand'] += len(sel); a['clist'].append(len(sel))
                ok = truth in sel
                a['rec'] += int(ok)
                if not in_sample:
                    continue
                a['s_q'] += 1
                if not ok:
                    continue
                a['s_rec'] += 1
                sel_idx = np.array(sorted(sel), dtype=np.int32)
                obs_idx = np.flatnonzero(np.isin(g['obs_label'], sel_idx))
                d = dtw_batch(prep['q24'], g['q24'][obs_idx], 4)
                fine = np.full(g['n'], 30000, dtype=np.int32)
                np.minimum.at(fine, g['obs_label'][obs_idx], d)
                dt = int(fine[truth])
                le = int((fine[sel_idx] <= dt).sum())
                a['s_t1'] += int(le == 1); a['s_t5'] += int(le <= 5)
    for mname in methods:
        a = agg[mname]
        res['methods'][mname] = {
            'recall_queries': a['q'], 'contains_truth': a['rec'],
            'recall_pct': _pct(a['rec'], a['q']), 'avg_candidates': round(a['cand'] / a['q'], 1),
            'p95_candidates': int(np.percentile(a['clist'], 95)),
            'sample_queries': a['s_q'], 'sample_contains_truth': a['s_rec'],
            'sample_top1_strict': a['s_t1'], 'sample_top1_pct': _pct(a['s_t1'], a['s_q']),
            'sample_top5_strict': a['s_t5'], 'sample_top5_pct': _pct(a['s_t5'], a['s_q']),
        }
        print(mname, res['methods'][mname], flush=True)
    _write(out_path, res)
    return res


def merge(part_paths, out_path):
    merged = {'schema': 'rank15-round2-metrics-v1',
              'generated_at_kst': time.strftime('%Y-%m-%d %H:%M:%S'),
              'scope': SCOPE, 'seed': SEED,
              'note': ('Round-2 experiments over the pinned WK15CAN2 bank + experimental WK15OBS2 DB. '
                       'Every number is synthetic-TTS retrieval diagnostics, not human whisper accuracy. '
                       'Latencies are host numpy/python measurements (4-core container), not Android device timing.'),
              'parts': {}}
    for p in part_paths:
        merged['parts'][p.name] = json.loads(p.read_text())
    _write(out_path, merged)


def _write(path, obj):
    pathlib.Path(path).write_text(json.dumps(obj, ensure_ascii=False, indent=2) + '\n')
    print('wrote', path)


def _build_parser():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd')
    s = sub.add_parser('part-a'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partA.json')); s.add_argument('--sample', type=int, default=200); s.set_defaults(func=lambda a: part_a(a.sdk, pathlib.Path(a.out), a.sample))
    s = sub.add_parser('part-b1'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partB1.json')); s.set_defaults(func=lambda a: part_b1(a.sdk, pathlib.Path(a.out)))
    s = sub.add_parser('part-b2'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partB2.json')); s.set_defaults(func=lambda a: part_b2(a.sdk, pathlib.Path(a.out)))
    s = sub.add_parser('part-b3'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partB3.json')); s.add_argument('--sample-per-mode', type=int, default=1000); s.set_defaults(func=lambda a: part_b3(a.sdk, pathlib.Path(a.out), a.sample_per_mode))
    s = sub.add_parser('part-c1'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partC1.json')); s.set_defaults(func=lambda a: part_c1(a.sdk, pathlib.Path(a.out)))
    s = sub.add_parser('part-c2'); s.add_argument('--sdk', required=True); s.add_argument('--out', default=str(HERE / 'round2-partC2.json')); s.set_defaults(func=lambda a: part_c2(a.sdk, pathlib.Path(a.out)))
    s = sub.add_parser('merge'); s.add_argument('--parts', nargs='+', required=True); s.add_argument('--out', default=str(HERE / 'round2-metrics.json')); s.set_defaults(func=lambda a: merge([pathlib.Path(x) for x in a.parts], pathlib.Path(a.out)))
    return p


def main():
    p = _build_parser()
    if len(sys.argv) == 1:
        p.print_usage()
        print('\nExample (run from the repository root):\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py part-a --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py part-b1 --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py part-b2 --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py part-c1 --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py part-c2 --sdk .\n'
              '  python3 experiments/rank15-expansion/rank15_round2.py merge --parts round2-part*.json')
        return
    a = p.parse_args()
    if not hasattr(a, 'func'):
        p.print_usage(); return
    a.func(a)


if __name__ == '__main__':
    main()
