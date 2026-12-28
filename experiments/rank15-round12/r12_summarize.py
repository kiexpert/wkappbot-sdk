#!/usr/bin/env python3
"""Compile round-12 results: summary.json + markdown tables for the report."""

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
import os
import sys
import time
import numpy as np

import r12_lib as R
from r12_axis1 import load_track, feature_config, make_features, score

TRACKS = ['ko', 'en_fleurs', 'en_hebrish']
FAMS = ['A', 'B', 'C']
VTRACKS = [('ko', 'A'), ('ko', 'B'), ('en_fleurs', 'A'), ('en_fleurs', 'B'),
           ('en_hebrish', 'A'), ('en_hebrish', 'B')]


def compare_loaded(track, fam):
    pass


def main():
    out = {'schema': 'rank15-round12-summary-v1', 'tracks': {}, 'vtln': {}}
    td_cache = {}
    for track in TRACKS:
        td = load_track(track)
        td_cache[track] = td
        truths = td['truths']
        cross = td['cross']
        b = np.load(R.WORK / f'pred_{track}_baseline.npz')
        base1, base5 = b['correct_top1'], b['correct_top5']
        # exact baseline gallery code storage
        for p in (str(R.HERE.parent / 'real-human-smoke'),):
            if p not in sys.path:
                sys.path.insert(0, p)
        import smoke_lib as SL
        core = SL.core
        lens = []
        for g in td['gallery']:
            codes = core.sketch(R.seg_pcm_padded(td['clips'], g['rec']).tobytes())
            lens.append(len(codes))
        base_bytes = int(sum(lens) * 2)
        tinfo = {
            'n_gallery': len(td['gallery']), 'n_queries': len(truths),
            'n_cross_gender_queries': int(cross.sum()),
            'n_dev_queries': int(len(td['dev_q'])), 'n_test_queries': int(len(td['test_q'])),
            'mean_query_duration_ms': round(float(np.mean([(q['rec']['b_s'] - q['rec']['a_s']) * 1000 for q in td['queries']])), 2),
            'baseline_rank15': {
                'top1_n': int(base1.sum()), 'top1_pct': R.pct(base1.sum(), len(truths)),
                'top5_n': int(base5.sum()), 'top5_pct': R.pct(base5.sum(), len(truths)),
                'dev_top1_pct': R.pct(base1[td['dev_q']].sum(), len(td['dev_q'])) if len(td['dev_q']) else 0,
                'dev_top5_pct': R.pct(base5[td['dev_q']].sum(), len(td['dev_q'])) if len(td['dev_q']) else 0,
                'test_top1_pct': R.pct(base1[td['test_q']].sum(), len(td['test_q'])) if len(td['test_q']) else 0,
                'test_top5_pct': R.pct(base5[td['test_q']].sum(), len(td['test_q'])) if len(td['test_q']) else 0,
                'cross_top1_pct': R.pct(base1[cross].sum(), cross.sum()) if cross.any() else None,
                'cross_top5_pct': R.pct(base5[cross].sum(), cross.sum()) if cross.any() else None,
                'gallery_storage_exact_bytes': base_bytes,
                'gallery_storage_kb': round(base_bytes / 1024.0, 1),
                'gallery_codes_mean': round(float(np.mean(lens)), 2),
                'gallery_codes_min_max': [int(min(lens)), int(max(lens))],
            },
            'families': {},
        }
        for fam in FAMS:
            fn = R.WORK / f'pred_{track}_{fam}.npz'
            if not fn.exists():
                continue
            z = np.load(fn)
            c1, c5 = z['correct_top1'], z['correct_top5']
            a = json.loads((R.RESULTS / f'axis1_{track}.json').read_text())['families'][fam]['selected']
            rec = {
                'selected_cfg': a['selected_cfg'],
                'dev_selection': a['dev_selection'],
                'metrics': a['metrics'],
                'gallery_storage': a['gallery_storage'],
                'vs_baseline': {
                    'top1': R.compare_pair(c1, base1),
                    'top5': R.compare_pair(c5, base5),
                    'cross_top1': R.compare_pair(c1, base1, cross) if cross.any() else None,
                    'cross_top5': R.compare_pair(c5, base5, cross) if cross.any() else None,
                    'test_top1': R.compare_pair(c1, base1, np.isin(np.arange(len(truths)), td['test_q'])),
                    'test_top5': R.compare_pair(c5, base5, np.isin(np.arange(len(truths)), td['test_q'])),
                },
                'top1_correct': c1.tolist(),
                'top5_correct': c5.tolist(),
            }
            # C latency measured here (A/B timing comes from VTLN alpha=1 row)
            if fam == 'C':
                t0 = time.perf_counter()
                G, Q = make_features(td, a['selected_cfg'])
                t_feat = time.perf_counter() - t0
                t0 = time.perf_counter()
                _ = score(Q, G, a['selected_cfg'], a['selected_cfg']['metric'])
                t_score = time.perf_counter() - t0
                N = len(truths)
                mdur = tinfo['mean_query_duration_ms']
                rec['timing'] = {
                    'feat_ms_per_q': round(1000 * t_feat / N, 4),
                    'score_ms_per_q': round(1000 * t_score / N, 4),
                    'total_ms_per_q': round(1000 * (t_feat + t_score) / N, 4),
                    'rtf': round((t_feat + t_score) / N / (mdur / 1000.0), 6),
                }
            tinfo['families'][fam] = rec
        out['tracks'][track] = tinfo

    # VTLN summaries
    for track, fam in VTRACKS:
        jf = R.RESULTS / f'axis2_vtln_{track}_{fam}.json'
        if not jf.exists():
            continue
        j = json.loads(jf.read_text())
        vf = R.WORK / f'vtln_{track}_{fam}.npz'
        z = np.load(vf)
        td = td_cache[track]
        cross = td['cross']
        b = np.load(R.WORK / f'pred_{track}_baseline.npz')
        base1, base5 = b['correct_top1'], b['correct_top5']
        rule = j['dev_selected_combination_rule']
        r1, r5 = z['top1_rule'], z['top5_rule']
        d1, d5 = z['top1_dev_alpha'], z['top5_dev_alpha']
        m1, m5 = z['top1_min'], z['top5_min']
        a1, a5 = z['top1_alpha1'], z['top5_alpha1']
        # single path alpha=1 timing is in individual_alpha row alpha=1.0
        row1 = [r for r in j['individual_alpha'] if abs(r['alpha'] - 1.0) < 1e-9][0]
        v = {
            'selected_cfg': j['selected_cfg'],
            'alphas': j['alphas'],
            'gallery_storage': j['gallery_storage'],
            'mean_query_duration_ms': j['mean_query_duration_ms'],
            'alpha1_row': row1,
            'baseline_alpha1_metrics': j['baseline_alpha1'],
            'raw_min_metrics': j['multi_hypothesis_pairwise_min'],
            'combination_rules': j['combination_rules'],
            'dev_selected_combination_rule': rule,
            'dev_selected_combination_metrics': j['dev_selected_combination_metrics'],
            'dev_selected_single_alpha': j['dev_selected_single_alpha'],
            'dev_selected_single_alpha_metrics': j['dev_selected_single_alpha_metrics'],
            'best_single_alpha': j['best_single_alpha'],
            'oracle_truth_alpha_diagnostic': j['oracle_truth_alpha_diagnostic'],
            'total_parallel_ms_per_q_sum_14': j['total_parallel_ms_per_q_sum_14'],
            'total_parallel_rtf_sum_14': j['total_parallel_rtf_sum_14'],
            'mean_track_ms_per_q': j['mean_track_ms_per_q'],
            'mean_track_rtf': j['mean_track_rtf'],
            'alpha_top1_winner_counts_all': j['alpha_top1_winner_counts_all'],
            'individual_alpha': j['individual_alpha'],
            'paired': {
                'raw_min_vs_alpha1_top1': R.compare_pair(m1, a1),
                'raw_min_vs_alpha1_top5': R.compare_pair(m5, a5),
                'raw_min_vs_alpha1_cross_top5': R.compare_pair(m5, a5, cross) if cross.any() else None,
                'rule_vs_alpha1_top1': R.compare_pair(r1, a1),
                'rule_vs_alpha1_top5': R.compare_pair(r5, a5),
                'rule_vs_alpha1_cross_top1': R.compare_pair(r1, a1, cross) if cross.any() else None,
                'rule_vs_alpha1_cross_top5': R.compare_pair(r5, a5, cross) if cross.any() else None,
                'rule_vs_rank15_base_top1': R.compare_pair(r1, base1),
                'rule_vs_rank15_base_top5': R.compare_pair(r5, base5),
                'rule_vs_rank15_base_cross_top5': R.compare_pair(r5, base5, cross) if cross.any() else None,
                'dev_alpha_vs_alpha1_top1': R.compare_pair(d1, a1),
                'dev_alpha_vs_alpha1_top5': R.compare_pair(d5, a5),
                'dev_alpha_vs_alpha1_cross_top5': R.compare_pair(d5, a5, cross) if cross.any() else None,
            },
        }
        out['vtln'][f'{track}_{fam}'] = v

    # aggregate: 14-alpha parallel track table for primary best family per language (B for all three)
    out['parallel_tracks'] = {'alphas': [0.82, 0.85, 0.88, 0.91, 0.94, 0.97, 1.00, 1.03, 1.06, 1.09, 1.12, 1.15, 1.18, 1.21],
                              'primary_family': 'B', 'count_tracks_3lang': 42, 'count_tracks_2lang': 28,
                              'rows': []}
    for track in TRACKS:
        v = out['vtln'].get(f'{track}_B')
        if not v:
            continue
        for r in v['individual_alpha']:
            out['parallel_tracks']['rows'].append({
                'track': track, 'family': 'B', 'alpha': r['alpha'],
                'top1_pct': r['top1_pct'], 'top5_pct': r['top5_pct'],
                'cross_top1_pct': r['cross_top1_pct'], 'cross_top5_pct': r['cross_top5_pct'],
                'ms_per_q': r['total_ms_per_q'], 'rtf': r['rtf'],
            })
    # totals across primary tracks
    out['parallel_tracks']['sum_ms_per_q_all_42'] = round(sum(r['ms_per_q'] for r in out['parallel_tracks']['rows']), 3)
    out['parallel_tracks']['sum_ms_per_q_ko_en_28'] = round(sum(r['ms_per_q'] for r in out['parallel_tracks']['rows'] if r['track'] in ('ko', 'en_fleurs')), 3)

    (R.RESULTS / 'summary.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('wrote', R.RESULTS / 'summary.json')

    # print a compact markdown dump for report writing
    lines = []
    for track in TRACKS:
        t = out['tracks'][track]
        lines.append(f'## {track} (M={t["n_gallery"]}, N={t["n_queries"]}, cross={t["n_cross_gender_queries"]}, mean_dur={t["mean_query_duration_ms"]}ms)')
        b = t['baseline_rank15']
        lines.append(f'baseline Rank15: top1 {b["top1_pct"]}% ({b["top1_n"]}) top5 {b["top5_pct"]}% ({b["top5_n"]}) test {b["test_top1_pct"]}/{b["test_top5_pct"]} cross {b["cross_top1_pct"]}/{b["cross_top5_pct"]} storage {b["gallery_storage_kb"]}KB')
        for fam, r in t['families'].items():
            m = r['metrics']
            lines.append(f'{fam}: all {m["all"]["top1_pct"]}%/{m["all"]["top5_pct"]}% (n {m["all"]["top1_n"]}/{m["all"]["top5_n"]}) test {m["test"]["top1_pct"]}/{m["test"]["top5_pct"]} cross {m["cross_gender"]["top1_pct"]}/{m["cross_gender"]["top5_pct"]} storage {r["gallery_storage"]["total_kb"]}KB cfg={r["selected_cfg"]}')
        v = out['vtln'].get(f'{track}_B')
        if v:
            lines.append(f'  VTLN B raw_min {v["raw_min_metrics"]["all"]["top1_pct"]}/{v["raw_min_metrics"]["all"]["top5_pct"]} rule {v["dev_selected_combination_rule"]} {v["dev_selected_combination_metrics"]["all"]["top1_pct"]}/{v["dev_selected_combination_metrics"]["all"]["top5_pct"]} dev_alpha {v["dev_selected_single_alpha"]} {v["dev_selected_single_alpha_metrics"]["all"]["top1_pct"]}/{v["dev_selected_single_alpha_metrics"]["all"]["top5_pct"]} oracle {v["oracle_truth_alpha_diagnostic"]["top1_pct"]}/{v["oracle_truth_alpha_diagnostic"]["top5_pct"]} sum14 {v["total_parallel_ms_per_q_sum_14"]}ms/q rtf {v["total_parallel_rtf_sum_14"]}')
        v = out['vtln'].get(f'{track}_A')
        if v:
            lines.append(f'  VTLN A raw_min {v["raw_min_metrics"]["all"]["top1_pct"]}/{v["raw_min_metrics"]["all"]["top5_pct"]} rule {v["dev_selected_combination_rule"]} {v["dev_selected_combination_metrics"]["all"]["top1_pct"]}/{v["dev_selected_combination_metrics"]["all"]["top5_pct"]} dev_alpha {v["dev_selected_single_alpha"]} {v["dev_selected_single_alpha_metrics"]["all"]["top1_pct"]}/{v["dev_selected_single_alpha_metrics"]["all"]["top5_pct"]} oracle {v["oracle_truth_alpha_diagnostic"]["top1_pct"]}/{v["oracle_truth_alpha_diagnostic"]["top5_pct"]} sum14 {v["total_parallel_ms_per_q_sum_14"]}ms/q rtf {v["total_parallel_rtf_sum_14"]}')
    (R.RESULTS / 'tables.md').write_text('\n'.join(lines))
    print('\n'.join(lines))


if __name__ == '__main__':
    main()
