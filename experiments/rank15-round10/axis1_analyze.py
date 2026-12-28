#!/usr/bin/env python3
"""Round-10 axis-1 report aggregates from results-axis1.json (+ McNemar sums)."""

# No-argument run: this script needs explicit sub-commands and local experiment helpers.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        print(__file__, ': no arguments; see REPORT.md for the reproducible commands')
        raise SystemExit(0)
import json
import math
import pathlib

HERE = pathlib.Path(__file__).resolve().parent
R = json.loads((HERE / 'results-axis1.json').read_text())
C = R['cells']
KINDS = ('percussive_135bpm', 'tap_irregular', 'wind_gust')
FES = ('baseline', 'vad', 'B_fluxgate', 'B_vad')


def mcnemar_p(g, l):
    n = g + l
    if n == 0:
        return 1.0
    k = min(g, l)
    s = sum(math.comb(n, i) for i in range(k + 1))
    logp = math.log(s) + math.log(2.0) - n * math.log(2.0)
    return 1.0 if logp >= 0 else math.exp(logp)


def cell(rate, mode, cond, fe):
    return C.get(f'rate{rate}|{mode}|{cond}|{fe}')


def mean(xs):
    xs = [x for x in xs if x is not None]
    return round(sum(xs) / len(xs), 2) if xs else None


out = {'rate1_mean3snr': {}, 'per_snr': {}, 'paired_sum3snr': {}, 'rate3_mean3snr': {},
       'clean': {}, 'code_counts': {}}

for rate in (1, 3):
    key = 'rate1_mean3snr' if rate == 1 else 'rate3_mean3snr'
    for mode in ('normal', 'whisper'):
        for kind in KINDS:
            for fe in FES:
                cs = [cell(rate, mode, f'{kind}@{snr:g}dB', fe) for snr in (0.0, 5.0, 10.0)]
                cs = [c for c in cs if c]
                if len(cs) != 3:
                    continue
                out[key][f'{mode}|{kind}|{fe}'] = {
                    'top1_equiv': mean([c['r4_best']['top1_equiv'] for c in cs]),
                    'top5_equiv': mean([c['r4_best']['top5_equiv'] for c in cs]),
                    'recall': mean([c['r4_best']['recall_pct'] for c in cs]),
                    'top1_strict': mean([c['r4_best']['top1_strict'] for c in cs]),
                    'n_codes': mean([c['n_codes_mean'] for c in cs]),
                    'plus_f3A_b16': mean([c['beta_sweep']['plus_f3A']['16']['top1_equiv'] for c in cs]),
                    'plus_f3A_b128': mean([c['beta_sweep']['plus_f3A']['128']['top1_equiv'] for c in cs]),
                    'plus_f3A_b64': mean([c['beta_sweep']['plus_f3A']['64']['top1_equiv'] for c in cs]),
                    'plus_f3C_b128': mean([c['beta_sweep']['plus_f3C']['128']['top1_equiv'] for c in cs]),
                    'plus_f3C_b16': mean([c['beta_sweep']['plus_f3C']['16']['top1_equiv'] for c in cs]),
                }

for mode in ('normal', 'whisper'):
    for kind in KINDS:
        for snr in (0.0, 5.0, 10.0):
            row = {}
            for fe in ('baseline', 'vad', 'B_vad'):
                c = cell(1, mode, f'{kind}@{snr:g}dB', fe)
                if c:
                    row[fe] = {'top1': c['r4_best']['top1_equiv'], 'top5': c['r4_best']['top5_equiv'],
                               'rec': c['r4_best']['recall_pct'], 'codes': c['n_codes_mean'],
                               'r4_strict': c['r4_best']['top1_strict'],
                               'A16': c['beta_sweep']['plus_f3A']['16']['top1_equiv'],
                               'A128': c['beta_sweep']['plus_f3A']['128']['top1_equiv'],
                               'C128': c['beta_sweep']['plus_f3C']['128']['top1_equiv']}
            out['per_snr'][f'{mode}|{kind}@{snr:g}dB'] = row

# paired sum over the 3 SNR for vad vs baseline (r4_best eq1)
for rate in (1, 3):
    for mode in ('normal', 'whisper'):
        for kind in KINDS:
            g = l = 0
            gA = lA = 0
            for snr in (0.0, 5.0, 10.0):
                k = f'rate{rate}|{mode}|{kind}@{snr:g}dB|vad'
                if k in R['paired_vs_baseline']:
                    g += R['paired_vs_baseline'][k]['r4_best']['eq1']['gain']
                    l += R['paired_vs_baseline'][k]['r4_best']['eq1']['loss']
                    gA += R['paired_vs_baseline'][k]['plus_f3A']['eq1']['gain']
                    lA += R['paired_vs_baseline'][k]['plus_f3A']['eq1']['loss']
            out['paired_sum3snr'][f'rate{rate}|{mode}|{kind}'] = {
                'r4_best': {'gain': g, 'loss': l, 'net': g - l, 'p': float(f'{mcnemar_p(g, l):.3g}')},
                'plus_f3A_b128': {'gain': gA, 'loss': lA, 'net': gA - lA,
                                  'p': float(f'{mcnemar_p(gA, lA):.3g}')}}

for rate in (1, 3):
    for mode in ('normal', 'whisper'):
        for fe in ('baseline', 'vad'):
            c = cell(rate, mode, 'clean', fe)
            if c:
                out['clean'][f'rate{rate}|{mode}|{fe}'] = {
                    'top1_equiv': c['r4_best']['top1_equiv'], 'top5_equiv': c['r4_best']['top5_equiv'],
                    'recall_pct': c['r4_best']['recall_pct'], 'n_codes': c['n_codes_mean'],
                    'plus_f3C_b128': c['beta_sweep']['plus_f3C']['128']['top1_equiv'],
                    'plus_f3A_b128': c['beta_sweep']['plus_f3A']['128']['top1_equiv'],
                    'plus_f3A_b16': c['beta_sweep']['plus_f3A']['16']['top1_equiv']}

for rate in (1, 3):
    for mode in ('normal', 'whisper'):
        cc = cell(rate, mode, 'clean', 'baseline')
        out['code_counts'][f'rate{rate}|{mode}|clean'] = cc['n_codes_mean']
        for kind in KINDS:
            b = [cell(rate, mode, f'{kind}@{snr:g}dB', 'baseline') for snr in (0.0, 5.0, 10.0)]
            v = [cell(rate, mode, f'{kind}@{snr:g}dB', 'vad') for snr in (0.0, 5.0, 10.0)]
            b = [x for x in b if x]
            v = [x for x in v if x]
            if b and v:
                out['code_counts'][f'rate{rate}|{mode}|{kind}'] = {
                    'baseline': mean([x['n_codes_mean'] for x in b]),
                    'vad': mean([x['n_codes_mean'] for x in v])}

(HERE / 'results-axis1-agg.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
print(json.dumps({k: out[k] for k in ('clean', 'code_counts', 'paired_sum3snr')}, ensure_ascii=False, indent=1))
