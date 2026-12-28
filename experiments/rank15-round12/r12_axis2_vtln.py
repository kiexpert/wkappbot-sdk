#!/usr/bin/env python3
"""Round-12 Axis 2 — VTLN multi-hypothesis warping.

14 parallel spectral-warp hypotheses per language:
  alpha in {0.82,0.85,0.88,0.91,0.94,0.97,1.00,1.03,1.06,1.09,1.12,1.15,1.18,1.21}
Gallery templates stay at canonical alpha=1.0 (stored once); each query is
warped by every alpha and scored against the gallery. Pairwise-min distance
over the 14 hypotheses is adopted; individual-alpha and query-global alpha
are also reported. Korean and English are separate fixed paths.

Usage: python3 r12_axis2_vtln.py <track> <family:A|B|C>
"""

# No-argument run on a bare runner (numpy unavailable): nothing to run here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see docs/research/dictation-r12-song-codec-20261228/ for the full commands')
            raise SystemExit(0)

import json
import sys
import time

import numpy as np

import r12_lib as R
from r12_axis1 import load_track, feature_config, score

ALPHAS = [0.82, 0.85, 0.88, 0.91, 0.94, 0.97, 1.00, 1.03, 1.06, 1.09, 1.12, 1.15, 1.18, 1.21]


def extract_feat(cfg, pcm, alpha):
    kind, kw = feature_config(cfg)
    kw = dict(kw)
    kw['alpha'] = alpha
    if kind == 'seq':
        return R.extract_seq_feat(pcm, **kw)
    return R.extract_summary_feat(pcm, **kw)


def metrics_pack(D, truths, td, mask=None):
    if mask is not None:
        D = D[mask]; truths = truths[mask]
        m = R.skill_metrics(D, truths)['all']
        return m
    return {k: R.skill_metrics(D, truths, dev_idx=td['dev_q'], test_idx=td['test_q'],
                               cross_mask=td['cross'])[k]
            for k in ('all', 'dev', 'test', 'cross_gender', 'same_gender')}


def run(track, family):
    td = load_track(track)
    art = json.loads((R.RESULTS / f'axis1_{track}.json').read_text())
    sel = art['families'][family]['selected']
    cfg = sel['selected_cfg']
    metric = cfg['metric']
    gallery, queries, clips = td['gallery'], td['queries'], td['clips']
    M = len(gallery); N = len(queries)
    truths = td['truths']
    kind, kw = feature_config(cfg)
    storage = R.gallery_bytes(kind, kw, M)
    print(f'[{track} {family}] M={M} N={N} cfg={cfg} storage={storage}', flush=True)

    t0 = time.perf_counter()
    G = np.stack([extract_feat(cfg, R.seg_pcm(clips, g['rec']), 1.0) for g in gallery]).astype(np.float32)
    enr_s = time.perf_counter() - t0
    print(f'  gallery features {time.perf_counter()-t0:.2f}s', flush=True)

    q_durs_ms = np.array([(q['rec']['b_s'] - q['rec']['a_s']) * 1000.0 for q in queries], dtype=np.float64)
    mean_dur_ms = float(q_durs_ms.mean())
    D_stack = np.empty((len(ALPHAS), N, M), dtype=np.float32)
    alpha_rows = []
    t_feat_sum = 0.0; t_score_sum = 0.0
    for ai, alpha in enumerate(ALPHAS):
        t1 = time.perf_counter()
        Q = np.stack([extract_feat(cfg, R.seg_pcm(clips, q['rec']), alpha) for q in queries]).astype(np.float32)
        t_feat = time.perf_counter() - t1
        t2 = time.perf_counter()
        D = score(Q, G, cfg, metric)
        t_score = time.perf_counter() - t2
        D_stack[ai] = D
        t_feat_sum += t_feat; t_score_sum += t_score
        met = metrics_pack(D, truths, td)
        row = {'alpha': alpha,
               'top1_pct': met['all']['top1_pct'], 'top5_pct': met['all']['top5_pct'],
               'top1_n': met['all']['top1_n'], 'top5_n': met['all']['top5_n'],
               'dev_top1_pct': met['dev']['top1_pct'], 'dev_top5_pct': met['dev']['top5_pct'],
               'test_top1_pct': met['test']['top1_pct'], 'test_top5_pct': met['test']['top5_pct'],
               'cross_top1_pct': met['cross_gender']['top1_pct'],
               'cross_top5_pct': met['cross_gender']['top5_pct'],
               'same_top1_pct': met['same_gender']['top1_pct'],
               'same_top5_pct': met['same_gender']['top5_pct'],
               'feat_ms_per_q': round(1000.0 * t_feat / N, 4),
               'score_ms_per_q': round(1000.0 * t_score / N, 4),
               'total_ms_per_q': round(1000.0 * (t_feat + t_score) / N, 4),
               'rtf': round((t_feat + t_score) / N / (mean_dur_ms / 1000.0), 6),
               'top1_correct': R.skill_metrics(D, truths)['correct_top1'],
               }
        alpha_rows.append(row)
        print(f'  a={alpha:.2f} top1 {row["top1_pct"]:.2f}% top5 {row["top5_pct"]:.2f}% '
              f'cross5 {row["cross_top5_pct"]:.2f}% {row["total_ms_per_q"]:.2f}ms/q', flush=True)

    # pairwise min over alpha hypotheses (raw distance)
    D_min = D_stack.min(axis=0)
    met_min = R.skill_metrics(D_min, truths, dev_idx=td['dev_q'], test_idx=td['test_q'],
                              cross_mask=td['cross'])

    # ---- multi-hypothesis combination rules (normalized / rank) ----
    # Per (alpha, query) gallery-relative normalization prevents any one warp
    # scale from dominating raw min. The rule is selected on dev only.
    mu_a = D_stack.mean(axis=2, keepdims=True)
    sd_a = D_stack.std(axis=2, keepdims=True) + 1e-6
    Z_stack = (D_stack - mu_a) / sd_a
    D_zmin = Z_stack.min(axis=0)
    # rank matrix: 0 = best gallery for this (alpha, query)
    R_stack = np.empty_like(D_stack)
    for ai in range(len(ALPHAS)):
        order = np.argsort(D_stack[ai], axis=1)
        inv = np.empty_like(order)
        rows = np.arange(N)[:, None]
        inv[rows, order] = np.arange(M)[None, :]
        R_stack[ai] = inv
    D_avgrank = R_stack.mean(axis=0)
    D_medrank = np.median(R_stack, axis=0)
    D_rmin = R_stack.min(axis=0)
    # min-max normalized per (alpha, query)
    mn_a = D_stack.min(axis=2, keepdims=True)
    mx_a = D_stack.max(axis=2, keepdims=True)
    MM_stack = (D_stack - mn_a) / (mx_a - mn_a + 1e-6)
    D_mmmin = MM_stack.min(axis=0)
    # count of alpha hypotheses placing each gallery in top-5 (vote)
    votes = np.zeros((N, M), dtype=np.float32)
    for ai in range(len(ALPHAS)):
        thr = np.partition(D_stack[ai], 4, axis=1)[:, 4][:, None]
        votes += (D_stack[ai] <= thr).astype(np.float32)
    D_vote = -votes  # more votes better

    rules = {'raw_min': D_min, 'z_min': D_zmin, 'minmax_min': D_mmmin,
             'rank_min': D_rmin, 'avg_rank': D_avgrank, 'median_rank': D_medrank,
             'top5_vote_then_z': D_vote + 0.001 * D_zmin}
    rule_metrics = {}
    for rn, Dr in rules.items():
        mm = R.skill_metrics(Dr, truths, dev_idx=td['dev_q'], test_idx=td['test_q'],
                             cross_mask=td['cross'])
        rule_metrics[rn] = {k: mm[k] for k in ('all', 'dev', 'test', 'cross_gender', 'same_gender')}
        rule_metrics[rn]['correct_top1'] = mm['correct_top1']
        rule_metrics[rn]['correct_top5'] = mm['correct_top5']
    # select rule on dev: top5 -> top1 -> mrr
    dev_selected_rule = max(rule_metrics, key=lambda rn: (
        rule_metrics[rn]['dev']['top5_pct'], rule_metrics[rn]['dev']['top1_pct'],
        rule_metrics[rn]['dev']['mrr']))
    # dev-selected single fixed alpha (track-level, fixed pass)
    dev_best_alpha_row = max(alpha_rows, key=lambda r: (r['dev_top5_pct'], r['dev_top1_pct']))
    dev_best_alpha_i = ALPHAS.index(dev_best_alpha_row['alpha'])
    met_dev_alpha = R.skill_metrics(D_stack[dev_best_alpha_i], truths, dev_idx=td['dev_q'],
                                    test_idx=td['test_q'], cross_mask=td['cross'])

    # winner alpha distribution for top-1 under D_min
    top1_idx = np.argmin(D_min, axis=1)
    win_a = np.argmin(D_stack[:, np.arange(N), top1_idx], axis=0)
    win_counts = {f'{a:.2f}': int((win_a == i).sum()) for i, a in enumerate(ALPHAS)}
    cross = td['cross']
    win_cross = {f'{a:.2f}': int(((win_a == i) & cross).sum()) for i, a in enumerate(ALPHAS)}

    # query-global alpha: pick alpha whose nearest gallery distance is smallest, use that row
    nearest_per_alpha = D_stack.min(axis=2)  # (A,N)
    best_alpha_q = np.argmin(nearest_per_alpha, axis=0)
    D_glob = D_stack[best_alpha_q, np.arange(N)]
    met_glob = R.skill_metrics(D_glob, truths, dev_idx=td['dev_q'], test_idx=td['test_q'],
                               cross_mask=td['cross'])

    # oracle truth-alpha diagnostic (uses truth label; not deployable)
    D_orc = D_stack[np.argmin(D_stack[:, np.arange(N), truths], axis=0), np.arange(N)]
    met_orc = R.skill_metrics(D_orc, truths)

    # individual-alpha best / top1-per-alpha comparisons vs baseline alpha=1
    base_i = ALPHAS.index(1.00)
    base_top1 = alpha_rows[base_i]['top1_correct']
    base_top5 = alpha_rows[base_i].get('top5_correct')
    # recompute top5 correctness for alpha=1
    met_base_full = R.skill_metrics(D_stack[base_i], truths, dev_idx=td['dev_q'],
                                    test_idx=td['test_q'], cross_mask=td['cross'])
    best_single = max(alpha_rows, key=lambda r: (r['top1_pct'], r['top5_pct']))

    out = {
        'schema': 'rank15-round12-axis2-vtln-v1',
        'track': track, 'family': family, 'selected_cfg': cfg,
        'alphas': ALPHAS, 'n_parallel_hypotheses': len(ALPHAS),
        'gallery_storage': storage,
        'gallery_enroll_s': round(enr_s, 3),
        'mean_query_duration_ms': round(mean_dur_ms, 2),
        'timing_note': ('host CPython/numpy (4-core container, OpenBLAS native threads, batch=32); '
                        'gallery templates canonical alpha=1 stored once; query features + search per alpha'),
        'individual_alpha': [{k: v for k, v in r.items() if k not in ('top1_correct', 'top5_correct')}
                             for r in alpha_rows],
        'baseline_alpha1': {k: met_base_full[k] for k in ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
        'best_single_alpha': {'alpha': best_single['alpha'], 'top1_pct': best_single['top1_pct'],
                              'top5_pct': best_single['top5_pct'],
                              'cross_top1_pct': best_single['cross_top1_pct'],
                              'cross_top5_pct': best_single['cross_top5_pct']},
        'multi_hypothesis_pairwise_min': {k: met_min[k] for k in ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
        'multi_hypothesis_query_global_alpha': {k: met_glob[k] for k in ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
        'combination_rules': {rn: {k: rule_metrics[rn][k] for k in
                                   ('all', 'dev', 'test', 'cross_gender', 'same_gender')}
                              for rn in rules},
        'dev_selected_combination_rule': dev_selected_rule,
        'dev_selected_combination_metrics': {k: rule_metrics[dev_selected_rule][k] for k in
                                             ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
        'dev_selected_single_alpha': dev_best_alpha_row['alpha'],
        'dev_selected_single_alpha_metrics': {k: met_dev_alpha[k] for k in
                                              ('all', 'dev', 'test', 'cross_gender', 'same_gender')},
        'oracle_truth_alpha_diagnostic': met_orc['all'],
        'alpha_top1_winner_counts_all': win_counts,
        'alpha_top1_winner_counts_cross_gender': win_cross,
        'total_parallel_ms_per_q_sum_14': round(sum(r['total_ms_per_q'] for r in alpha_rows), 3),
        'total_parallel_rtf_sum_14': round(sum(r['rtf'] for r in alpha_rows), 6),
        'mean_track_ms_per_q': round(float(np.mean([r['total_ms_per_q'] for r in alpha_rows])), 3),
        'mean_track_rtf': round(float(np.mean([r['rtf'] for r in alpha_rows])), 6),
    }
    # paired McNemar: pairwise-min vs baseline alpha=1 (alpha=1 row vs min)
    # save per-query correctness
    np.savez_compressed(R.WORK / f'vtln_{track}_{family}.npz',
                        truths=truths, D_min=D_min, D_alpha1=D_stack[base_i],
                        D_stack=D_stack.astype(np.float16),
                        D_zmin=D_zmin, D_avgrank=D_avgrank,
                        D_glob=D_glob, alphas=np.array(ALPHAS, dtype=np.float32),
                        win_alpha=win_a.astype(np.int16), best_alpha_q=best_alpha_q.astype(np.int16),
                        top1_min=met_min['correct_top1'], top5_min=met_min['correct_top5'],
                        top1_alpha1=met_base_full['correct_top1'], top5_alpha1=met_base_full['correct_top5'],
                        top1_rule=rule_metrics[dev_selected_rule]['correct_top1'],
                        top5_rule=rule_metrics[dev_selected_rule]['correct_top5'],
                        top1_dev_alpha=met_dev_alpha['correct_top1'],
                        top5_dev_alpha=met_dev_alpha['correct_top5'])
    # paired comparisons alpha=1 -> min / best single / global
    out['paired_vs_alpha1'] = {
        'pairwise_min': {'top1': R.compare_pair(met_min['correct_top1'], met_base_full['correct_top1']),
                         'top5': R.compare_pair(met_min['correct_top5'], met_base_full['correct_top5']),
                         'cross_top1': R.compare_pair(met_min['correct_top1'], met_base_full['correct_top1'], cross),
                         'cross_top5': R.compare_pair(met_min['correct_top5'], met_base_full['correct_top5'], cross)},
        'query_global': {'top1': R.compare_pair(met_glob['correct_top1'], met_base_full['correct_top1']),
                         'top5': R.compare_pair(met_glob['correct_top5'], met_base_full['correct_top5'])},
    }
    # paired vs best single alpha
    bi = ALPHAS.index(best_single['alpha'])
    met_best = R.skill_metrics(D_stack[bi], truths)
    out['paired_vs_best_single'] = {
        'pairwise_min': {'top1': R.compare_pair(met_min['correct_top1'], met_best['correct_top1']),
                         'top5': R.compare_pair(met_min['correct_top5'], met_best['correct_top5'])}
    }
    sel_ok1 = rule_metrics[dev_selected_rule]['correct_top1']
    sel_ok5 = rule_metrics[dev_selected_rule]['correct_top5']
    out['paired_dev_selected_combination_vs_alpha1'] = {
        'top1': R.compare_pair(sel_ok1, met_base_full['correct_top1']),
        'top5': R.compare_pair(sel_ok5, met_base_full['correct_top5']),
        'cross_top1': R.compare_pair(sel_ok1, met_base_full['correct_top1'], cross),
        'cross_top5': R.compare_pair(sel_ok5, met_base_full['correct_top5'], cross)}
    path = R.RESULTS / f'axis2_vtln_{track}_{family}.json'
    path.write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print(f'WROTE {path}')
    print(json.dumps({k: out[k] for k in ('baseline_alpha1', 'multi_hypothesis_pairwise_min',
                                          'multi_hypothesis_query_global_alpha', 'oracle_truth_alpha_diagnostic',
                                          'total_parallel_ms_per_q_sum_14', 'total_parallel_rtf_sum_14')},
                     ensure_ascii=False, indent=1))


if __name__ == '__main__':
    run(sys.argv[1], sys.argv[2])
