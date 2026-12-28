#!/usr/bin/env python3
"""Round-11 axis 2 — VAD auto-bypass on very-low-noise (clean / 3x fast) input.

Round-10 loss: the VAD active-frame gate (vad_gate.py) recovers noisy syllable
recognition massively but costs clean speech (rate1 normal 100→98.0,
rate3 normal 58.3→50.0).  Round-11 adds a noise-floor detector on the SAME
frame features (no extra FFT) that bypasses the VAD gate when the clip looks
clean (uses the production POWER_FLOOR-only sketch instead).

Noise-floor proxies (per clip, from vad_gate.frame_features + vad_model):
  off_ratio_db  = 10log10( sum pw[~mask] / sum pw[mask] )        (VAD-off energy)
  rej_ratio_db  = 10log10( sum pw[above & ~mask] / sum pw[above & mask] )
  rej_frac      = #(above & ~mask) / #above
  gate_frac     = mean(mask)

Rule: bypass (use baseline sketch) if proxy < thr, else VAD sketch.
Threshold and proxy chosen on DEV labels (100 primary / 30 fast), reported on
TEST labels (100 primary / 30 fast) with paired McNemar.

Reuses the round-10 axis-1 raw records (r10_axis1_raw_{a,b,c}.jsonl, 19,760
records incl. baseline and vad front-end results) unchanged.
Writes results-axis2-bypass.json, work/axis2_proxy.npz.
"""

# No-argument run on a bare runner (numpy unavailable): nothing to benchmark here, exit 0.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        try:
            import numpy  # noqa: F401
        except ImportError:
            print(__file__, ': no-argument run skipped (numpy unavailable); see REPORT.md for the full commands')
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
R10 = str(EXP / 'rank15-round10')
sys.path.insert(0, str(EXP / 'speech-sep-light'))
sys.path.insert(0, str(EXP / 'rank15-round8'))
sys.path.insert(0, str(EXP / 'rank15-expansion'))
sys.path.insert(0, R10)
sys.path.insert(0, str(HERE))
import rank15_core as core  # noqa: E402
import interference as IF  # noqa: E402
import eval_rank15 as E  # noqa: E402
import vad_gate as VG  # noqa: E402

SEED = E.SEED
M_PRIMARY, M_FAST = 200, 60
SPLIT_SEED = 20261228
PROXIES = ('off_ratio_db', 'rej_ratio_db', 'rej_frac', 'gate_frac', 'pad_noise_db', 'pad_frac')


def clip_proxies(y_i16, model):
    xf = np.asarray(y_i16, dtype=np.float64) / 32768.0
    feat = VG.frame_features(xf)
    p, floor = VG.vad_prob(feat, model)
    mask = VG.smooth_mask(p, model['thr'], model['minrun'], model['hang'])
    pw = feat['pw']
    F = len(pw)
    above = pw >= core.POWER_FLOOR
    psum = pw.sum() + 1e-30
    on = mask
    off = ~mask
    rej = above & ~mask
    keep = above & mask
    def db(x, y):
        return float(10.0 * np.log10((x + 1e-12) / (y + 1e-12)))
    # pad-region noise floor: frames outside the above-floor speech span
    ai = np.flatnonzero(above)
    if len(ai) == 0:
        pad_noise_db, pad_frac = -120.0, 1.0
    else:
        t0, t1 = int(ai[0]), int(ai[-1])
        pad = np.ones(F, dtype=bool)
        pad[t0:t1 + 1] = False
        pad_frac = float(pad.mean())
        if pad.sum() == 0:
            pad_noise_db = 0.0
        else:
            pad_noise_db = max(-120.0, db(pw[pad].mean(), pw[above].mean()))
    return {
        'off_ratio_db': db(pw[off].sum(), pw[on].sum()),
        'rej_ratio_db': db(pw[rej].sum(), pw[keep].sum()),
        'rej_frac': float(rej.sum() / max(1, int(above.sum()))),
        'gate_frac': float(mask.mean()),
        'pad_noise_db': pad_noise_db,
        'pad_frac': pad_frac,
    }


def _block(task):
    items, mode, rate, model = task
    import sqlite3
    import zlib
    conn = sqlite3.connect(E.R8_BASE)
    out = []
    for (pos, cp) in items:
        r = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                         (int(cp), 'normal' if mode == 0 else 'whisper')).fetchone()
        pcm = np.frombuffer(zlib.decompress(r[0]), dtype='<i2').astype(np.int16)
        if rate == 3:
            pcm = E._atempo3(pcm)
        conds = [('clean', 0.0, pcm)]
        for ki, kind in enumerate(IF.INTERFERENCES):
            for si, snr in enumerate(IF.SNRS):
                seed = SEED + pos * 1000 + ki * 100 + si * 10
                noise = IF.make_interference(kind, len(pcm), seed)
                mix, _, _ = IF.mix_snr(pcm, noise, snr)
                conds.append((kind, snr, IF.to_pcm(mix)))
        for (cond, snr, y) in conds:
            pr = clip_proxies(y, model)
            out.append({'pos': pos, 'cp': int(cp), 'mode': mode, 'rate': rate,
                        'cond': cond, 'snr': float(snr), 'proxies': pr})
    conn.close()
    return out


def cmd_proxy():
    t0 = time.time()
    primary, fast = E._labels()
    model = VG.load_model()
    tasks = []
    for a in range(0, M_PRIMARY, 20):
        tasks.append(([(i, int(primary[i])) for i in range(a, min(M_PRIMARY, a + 20))], 0, 1, model))
    for a in range(0, M_PRIMARY, 20):
        tasks.append(([(i, int(primary[i])) for i in range(a, min(M_PRIMARY, a + 20))], 1, 1, model))
    for mode in (0, 1):
        for a in range(0, M_FAST, 10):
            tasks.append(([(M_PRIMARY + i, int(fast[i])) for i in range(a, min(M_FAST, a + 10))],
                          mode, 3, model))
    import multiprocessing as mp
    recs = []
    with mp.Pool(4) as pool:
        for k, res in enumerate(pool.imap_unordered(_block, tasks)):
            recs.extend(res)
            print(f'  task {k + 1}/{len(tasks)} recs {len(recs)} {time.time() - t0:.0f}s', flush=True)
    keys = []
    for r in recs:
        keys.append((r['pos'], r['mode'], r['rate'], r['cond'], r['snr']))
    arr = {name: np.array([r['proxies'][name] for r in recs], dtype=np.float64) for name in PROXIES}
    np.savez_compressed(WORK / 'axis2_proxy.npz',
                        pos=np.array([r['pos'] for r in recs], dtype=np.int32),
                        cp=np.array([r['cp'] for r in recs], dtype=np.int64),
                        mode=np.array([r['mode'] for r in recs], dtype=np.int8),
                        rate=np.array([r['rate'] for r in recs], dtype=np.int8),
                        cond=np.array([r['cond'] for r in recs], dtype=object),
                        snr=np.array([r['snr'] for r in recs], dtype=np.float32), **arr)
    print('wrote axis2_proxy.npz', len(recs), round(time.time() - t0, 1), 's')


# ----------------------------------------------------------------------------
# evaluation on the round-10 axis-1 records
# ----------------------------------------------------------------------------
def mcnemar_p(g, l):
    n = g + l
    if n == 0:
        return 1.0
    k = min(g, l)
    s = sum(math.comb(n, i) for i in range(k + 1))
    logp = math.log(s) + math.log(2.0) - n * math.log(2.0)
    return 1.0 if logp >= 0 else math.exp(logp)


def metrics_at(ev, truth, lc):
    sel = ev['sel']
    sc = ev['sc']
    pos = int(np.searchsorted(sel, truth))
    rec = pos < len(sel) and int(sel[pos]) == truth
    out = {'rec': bool(rec), 'eq1': False, 'eq5': False, 'st1': False}
    if not rec:
        return out
    ts = float(sc[pos])
    le_s = int((sc <= ts).sum())
    cl = lc[sel]
    tcl = int(lc[truth])
    cmin = {}
    for c, v in zip(cl.tolist(), sc.tolist()):
        if c not in cmin or v < cmin[c]:
            cmin[c] = v
    tv = cmin[tcl]
    le_e = int(sum(1 for v in cmin.values() if v <= tv))
    out.update({'eq1': le_e == 1, 'eq5': le_e <= 5, 'st1': le_s == 1})
    return out


def cmd_eval():
    t0 = time.time()
    gal = E.load_gallery()
    # proxies
    pz = np.load(WORK / 'axis2_proxy.npz', allow_pickle=True)
    pmap = {}
    for i in range(len(pz['pos'])):
        pmap[(int(pz['pos'][i]), int(pz['mode'][i]), int(pz['rate'][i]),
              str(pz['cond'][i]), round(float(pz['snr'][i]), 2))] = \
            {name: float(pz[name][i]) for name in PROXIES}

    # load r10 records -> per (pos, mode, rate, cond, snr) ev for baseline & vad
    evs = {}
    for ph in ('a', 'b', 'c'):
        for line in (pathlib.Path(R10) / 'work' / f'r10_axis1_raw_{ph}.jsonl').read_text().splitlines():
            r = json.loads(line)
            if r['fe'] not in ('baseline', 'vad'):
                continue
            e = r['ev']
            if e.get('empty', False):
                ev_ = {'empty': True}
            else:
                ev_ = {'empty': False, 'sel': np.array(e['sel'], dtype=np.int32),
                       'sc': np.array(e['sc'], dtype=np.float32), 'n_codes': e['n_codes']}
            key = (r['pos'], r['mode'], r['rate'], r['cond'], round(float(r['snr']), 2))
            evs.setdefault(key, {})[r['fe']] = ev_
    print('records grouped', len(evs), round(time.time() - t0, 1), 's', flush=True)

    # label split for primary/fast: dev/test 50/50 by label codepoint (same seed)
    labs = sorted({k[0] for k in evs})
    # determine label universe from codepoints of records
    cps = sorted({int(evs[k]['baseline'].get('cp', 0)) for k in evs if False} or [])
    # use codepoint from precomputed cp array (pos -> cp)
    pos_cp = {}
    for i in range(len(pz['pos'])):
        pos_cp[int(pz['pos'][i])] = int(pz['cp'][i])
    uniq_primary = sorted({pos_cp[p] for p in range(M_PRIMARY)})
    uniq_fast = sorted({pos_cp[p] for p in range(M_PRIMARY, M_PRIMARY + M_FAST)})
    rng = np.random.default_rng(SPLIT_SEED)
    dev_primary = set(np.array(uniq_primary)[rng.permutation(len(uniq_primary))[:len(uniq_primary) // 2]].tolist())
    rng2 = np.random.default_rng(SPLIT_SEED + 1)
    dev_fast = set(np.array(uniq_fast)[rng2.permutation(len(uniq_fast))[:len(uniq_fast) // 2]].tolist())

    # precompute per-key metrics for baseline/vad
    met = {}
    for key, d in evs.items():
        pos, mode, rate, cond, snr = key
        cp = pos_cp[pos]
        truth = int(gal[mode]['lidx'][cp])
        lc = gal[mode]['label_class']
        met[key] = {}
        for fe in ('baseline', 'vad'):
            e = d[fe]
            if e.get('empty', False):
                met[key][fe] = {'rec': False, 'eq1': False, 'eq5': False, 'st1': False}
            else:
                met[key][fe] = metrics_at(e, truth, lc)
            met[key][fe]['n_codes'] = 0 if e.get('empty', False) else e['n_codes']

    def is_dev(key):
        pos, mode, rate, cond, snr = key
        cp = pos_cp[pos]
        return cp in (dev_fast if rate == 3 else dev_primary)

    keys_sorted = sorted(evs.keys())

    # candidate rules: proxy name x threshold grid. Direction: bypass if proxy < thr
    def select(key, proxy, thr, rule='lt'):
        pr = pmap[key][proxy]
        if (pr < thr) if rule == 'lt' else (pr > thr):
            return 'baseline'
        return 'vad'

    out = {'schema': 'rank15-r11-axis2-bypass-v1',
           'split': {'seed': SPLIT_SEED, 'dev_primary_labels': len(dev_primary),
                     'dev_fast_labels': len(dev_fast),
                     'test_primary_labels': len(uniq_primary) - len(dev_primary),
                     'test_fast_labels': len(uniq_fast) - len(dev_fast)},
           'proxy_stats': {}, 'dev_sweep': {}, 'test': {}}

    # proxy separability stats by condition (both dev+test)
    for proxy in PROXIES:
        st_ = {}
        for (cond, snr) in [('clean', 0.0)] + [(k, s) for k in IF.INTERFERENCES for s in IF.SNRS]:
            vals = [pmap[k][proxy] for k in keys_sorted
                    if k[3] == cond and round(k[4], 2) == round(float(snr), 2)]
            if vals:
                st_[f'{cond}@{snr:g}'] = {'p10': round(float(np.percentile(vals, 10)), 3),
                                          'p50': round(float(np.percentile(vals, 50)), 3),
                                          'p90': round(float(np.percentile(vals, 90)), 3)}
        out['proxy_stats'][proxy] = st_

    # dev sweep: threshold grid on each proxy; objective = pooled eq1 over dev records
    # (all conditions equally weighted per record) subject to clean loss 0 vs baseline
    thrs = {
        'off_ratio_db': ('lt', [-60, -50, -40, -35, -30, -25, -20, -15, -12, -10, -8, -6]),
        'rej_ratio_db': ('lt', [-40, -35, -30, -25, -20, -15, -12, -10, -8, -6, -4, -2]),
        'rej_frac': ('lt', [0.005, 0.01, 0.02, 0.03, 0.05, 0.08, 0.12, 0.16, 0.2, 0.25, 0.3, 0.4]),
        'gate_frac': ('gt', [0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.85, 0.9, 0.95]),
        'pad_noise_db': ('lt', [-100, -70, -55, -45, -40, -35, -30, -25, -20, -15, -10]),
        'pad_frac': ('gt', [0.02, 0.05, 0.1, 0.15, 0.2, 0.25, 0.3, 0.35, 0.4, 0.45]),
    }
    dev_keys = [k for k in keys_sorted if is_dev(k)]
    test_keys = [k for k in keys_sorted if not is_dev(k)]
    dev_clean = [k for k in dev_keys if k[3] == 'clean']
    base_clean_dev = round(100.0 * sum(int(met[k]['baseline']['eq1']) for k in dev_clean) / max(1, len(dev_clean)), 3)
    out['baseline_clean_dev_eq1_pct'] = base_clean_dev
    for proxy in PROXIES:
        rule, grid = thrs[proxy]
        for thr in grid:
            acc = 0
            n = 0
            clean_acc = clean_n = 0
            noise_acc = noise_n = 0
            for k in dev_keys:
                fe = select(k, proxy, thr, rule)
                m = met[k][fe]
                acc += int(m['eq1'])
                n += 1
                if k[3] == 'clean':
                    clean_acc += int(m['eq1']); clean_n += 1
                else:
                    noise_acc += int(m['eq1']); noise_n += 1
            key = f'{proxy}|{rule}|{thr:g}'
            out['dev_sweep'][key] = {'eq1_pct': round(100.0 * acc / n, 3),
                                     'clean_eq1_pct': round(100.0 * clean_acc / max(1, clean_n), 3),
                                     'noise_eq1_pct': round(100.0 * noise_acc / max(1, noise_n), 3)}
    # choose: clean loss 0 (clean_eq1_pct >= baseline clean) first, then overall eq1
    valid = [k for k, v in out['dev_sweep'].items() if v['clean_eq1_pct'] >= base_clean_dev]
    if valid:
        best = max(valid, key=lambda k: (out['dev_sweep'][k]['eq1_pct'], out['dev_sweep'][k]['noise_eq1_pct']))
        out['selection'] = 'clean_eq1 >= baseline_clean_dev (no clean loss), then max overall eq1'
    else:
        best = max(out['dev_sweep'], key=lambda k: (out['dev_sweep'][k]['eq1_pct'],
                                                   out['dev_sweep'][k]['clean_eq1_pct']))
        out['selection'] = 'no threshold had zero clean loss; max overall eq1'
    proxy, rule, thr = best.split('|')
    thr = float(thr)
    out['chosen'] = {'proxy': proxy, 'rule': rule, 'threshold': thr, 'key': best,
                     'dev': out['dev_sweep'][best]}

    # helper: aggregate metrics for a rule over a key set, grouped by condition cells
    def evaluate_rule(keys, chooser):
        # returns per-cell agg and mask dict for paired tests
        cells = {}
        masks = {}
        for k in keys:
            pos, mode, rate, cond, snr = k
            fe = chooser(k)
            m = met[k][fe]
            cell = (rate, mode, cond, round(float(snr), 2))
            c = cells.setdefault(cell, {'n': 0, 'eq1': 0, 'eq5': 0, 'st1': 0, 'rec': 0,
                                        'n_codes': 0})
            c['n'] += 1
            for x in ('eq1', 'eq5', 'st1', 'rec'):
                c[x] += int(m[x])
            c['n_codes'] += m['n_codes']
            masks[k] = m['eq1']
        return cells, masks

    out['test'] = {}
    for rname, chooser in (
            ('baseline', lambda k: 'baseline'),
            ('vad', lambda k: 'vad'),
            ('bypass', lambda k: select(k, proxy, thr, rule))):
        cells, masks = evaluate_rule(test_keys, chooser)
        out['test'][rname] = {'cells': {}}
        for cell, c in sorted(cells.items()):
            rate, mode, cond, snr = cell
            out['test'][rname]['cells'][f'rate{rate}|{"normal" if mode == 0 else "whisper"}|{cond}@{snr:g}dB'] = {
                'n': c['n'], 'eq1_pct': round(100.0 * c['eq1'] / c['n'], 2),
                'eq5_pct': round(100.0 * c['eq5'] / c['n'], 2),
                'st1_pct': round(100.0 * c['st1'] / c['n'], 2),
                'rec_pct': round(100.0 * c['rec'] / c['n'], 2),
                'n_codes': round(c['n_codes'] / c['n'], 1)}
        # 3-SNR means per (rate, mode, interference)
        for rate in (1, 3):
            for mode in (0, 1):
                mn = 'normal' if mode == 0 else 'whisper'
                for kind in IF.INTERFERENCES:
                    xs = []
                    for snr in IF.SNRS:
                        cc = cells.get((rate, mode, kind, round(float(snr), 2)))
                        if cc:
                            xs.append(100.0 * cc['eq1'] / cc['n'])
                    if len(xs) == 3:
                        out['test'][rname][f'mean3|rate{rate}|{mn}|{kind}'] = round(sum(xs) / 3, 2)
                cc = cells.get((rate, mode, 'clean', 0.0))
                if cc:
                    out['test'][rname][f'clean|rate{rate}|{mn}'] = round(100.0 * cc['eq1'] / cc['n'], 2)
        out['test'][rname]['masks'] = masks
        # bypass fraction per cell (for bypass rule only)
        if rname == 'bypass':
            bf = {}
            for k in test_keys:
                pos, mode, rate, cond, snr = k
                cell = (rate, mode, cond, round(float(snr), 2))
                d = bf.setdefault(cell, [0, 0])
                d[0] += int(select(k, proxy, thr, rule) == 'baseline')
                d[1] += 1
            out['test']['bypass_fraction_pct'] = {
                f'rate{r}|{"normal" if m == 0 else "whisper"}|{c}@{s:g}dB': round(100.0 * a / b, 1)
                for (r, m, c, s), (a, b) in sorted(bf.items())}

    # paired tests on test keys (eq1)
    mb = out['test']['baseline']['masks']
    mv = out['test']['vad']['masks']
    mp_ = out['test']['bypass']['masks']

    def paired(a, b, filt=None):
        ks = [k for k in test_keys if (filt is None or filt(k))]
        g = sum(1 for k in ks if (not a[k]) and b[k])
        l = sum(1 for k in ks if a[k] and (not b[k]))
        return {'n': len(ks), 'gain': g, 'loss': l, 'net': g - l,
                'p_two_sided': float(f'{mcnemar_p(g, l):.4g}')}

    out['test']['paired'] = {
        'bypass_vs_baseline_clean': paired(mb, mp_, lambda k: k[3] == 'clean'),
        'bypass_vs_vad_clean': paired(mv, mp_, lambda k: k[3] == 'clean'),
        'bypass_vs_baseline_noise': paired(mb, mp_, lambda k: k[3] != 'clean'),
        'bypass_vs_vad_noise': paired(mv, mp_, lambda k: k[3] != 'clean'),
        'bypass_vs_vad_rate3_clean_normal': paired(mv, mp_, lambda k: k[3] == 'clean' and k[2] == 3 and k[1] == 0),
        'vad_vs_baseline_clean': paired(mb, mv, lambda k: k[3] == 'clean'),
    }
    for rname in ('baseline', 'vad', 'bypass'):
        out['test'][rname].pop('masks')
    (HERE / 'results-axis2-bypass.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))
    print('chosen', out['chosen'])
    print('paired', json.dumps(out['test']['paired'], indent=1))
    for rname in ('baseline', 'vad', 'bypass'):
        rows = {k: v for k, v in out['test'][rname].items() if k.startswith('clean|') or k.startswith('mean3|')}
        print(rname, json.dumps(rows, ensure_ascii=False))
    print('bypass frac', json.dumps(out['test']['bypass_fraction_pct'], ensure_ascii=False))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['proxy', 'eval'])
    a = ap.parse_args()
    if a.cmd == 'proxy':
        cmd_proxy()
    else:
        cmd_eval()
