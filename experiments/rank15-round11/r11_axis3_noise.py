#!/usr/bin/env python3
"""Round-11 axis 3 — F3(active_onset01) + bc[1..6] under noise (adaptive β).

Uses the round-10 axis-1 evaluation records (5,200 query x condition clips:
260 labels (200 rate1 + 60 rate3-atempo) x {normal, whisper} x {clean + 3
interferences x 0/5/10 dB}) for the `vad` front-end unchanged:
  ev: sel (shortlist), sc (r4_best DTW scores), f3A (raw F3 active_onset01
      pair cost), f3C (raw F3 C_onset01 pair cost).

New: token-level bc[1..6] (round-10 vocoder_feats) computed from each clip
with the VAD active-frame mask (`frame_mask`, r10 §2.3: required under noise)
plus the plain variant; gallery bc from the clean base PCM (r10
voc_feat_base.npz).  Pair cost = mean L1 z-distance over the 6 dims (gallery
z-stats), pair-z fitted on DEV records (mode x rate) and applied to TEST.

Strict dev/test: 260 labels split 50/50 (100 primary / 30 fast each) — beta
selection on DEV only; TEST reported with paired McNemar.

Configs: r4_best(vad) baseline; +F3A beta; +bc beta; adaptive rule from the
axis-2 clean/noise detector: clean -> (betaF3=128, beta_bc), noise ->
(betaF3=16, beta_bc) selected on dev.
Writes results-axis3-noise.json, work/axis3_bc.npz.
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
import sqlite3
import sys
import time
import zlib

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
import interference as IF  # noqa: E402
import eval_rank15 as E  # noqa: E402
import vad_gate as VG  # noqa: E402
import vocoder_feats as VF  # noqa: E402

SEED = E.SEED
M_PRIMARY, M_FAST = 200, 60
SPLIT_SEED = 20261228
PROXY_NPZ = WORK / 'axis2_proxy.npz'


def _bc_block(task):
    items, mode, rate, model = task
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
            xf = np.asarray(y, dtype=np.float64) / 32768.0
            feat = VG.frame_features(xf)
            mask, _, _ = VG.gate_frames(feat, model)
            o_plain = VF.token_features(y)
            o_vad = VF.token_features(y, frame_mask=mask)
            out.append({'pos': pos, 'cp': int(cp), 'mode': mode, 'rate': rate,
                        'cond': cond, 'snr': float(snr),
                        'bc_plain': o_plain['bc'], 'bc_vad': o_vad['bc'],
                        'n_active_vad': int(o_vad['n_active'])})
    conn.close()
    return out


def cmd_feats():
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
        for k, res in enumerate(pool.imap_unordered(_bc_block, tasks)):
            recs.extend(res)
            if (k + 1) % 4 == 0:
                print(f'  task {k + 1}/{len(tasks)} recs {len(recs)} {time.time() - t0:.0f}s', flush=True)
    # deterministic order for storage: sort by (pos, mode, rate, cond, snr)
    recs.sort(key=lambda r: (r['pos'], r['mode'], r['rate'], r['cond'], r['snr']))
    np.savez_compressed(
        WORK / 'axis3_bc.npz',
        pos=np.array([r['pos'] for r in recs], dtype=np.int32),
        cp=np.array([r['cp'] for r in recs], dtype=np.int64),
        mode=np.array([r['mode'] for r in recs], dtype=np.int8),
        rate=np.array([r['rate'] for r in recs], dtype=np.int8),
        cond=np.array([r['cond'] for r in recs], dtype=object),
        snr=np.array([r['snr'] for r in recs], dtype=np.float32),
        bc_plain=np.array([r['bc_plain'] for r in recs], dtype=np.float32),
        bc_vad=np.array([r['bc_vad'] for r in recs], dtype=np.float32),
        n_active_vad=np.array([r['n_active_vad'] for r in recs], dtype=np.int32))
    print('wrote axis3_bc.npz', len(recs), round(time.time() - t0, 1), 's')


# ----------------------------------------------------------------------------
def mcnemar_p(g, l):
    n = g + l
    if n == 0:
        return 1.0
    k = min(g, l)
    s = sum(math.comb(n, i) for i in range(k + 1))
    logp = math.log(s) + math.log(2.0) - n * math.log(2.0)
    return 1.0 if logp >= 0 else math.exp(logp)


def score_metrics(sel, sc, truth, lc):
    pos = int(np.searchsorted(sel, truth))
    rec = pos < len(sel) and int(sel[pos]) == truth
    out = {'rec': False, 'eq1': False, 'eq5': False, 'st1': False}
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
    out.update({'rec': True, 'eq1': le_e == 1, 'eq5': le_e <= 5, 'st1': le_s == 1})
    return out


def cmd_eval():
    t0 = time.time()
    gal = E.load_gallery()
    # gallery bc (clean base) -> gallery z per mode
    vb = np.load(R10 + '/work/voc_feat_base.npz')
    gal_bc = vb['feat'][:, :, :6].astype(np.float64)         # (2, 3256, 6)
    Zg = {}
    for mode in (0, 1):
        mu = gal_bc[mode].mean(0)
        sd = gal_bc[mode].std(0) + 1e-12
        Zg[mode] = ((gal_bc[mode] - mu) / sd).astype(np.float32)

    bz = np.load(WORK / 'axis3_bc.npz', allow_pickle=True)
    bc_map = {}
    for i in range(len(bz['pos'])):
        key = (int(bz['pos'][i]), int(bz['mode'][i]), int(bz['rate'][i]),
               str(bz['cond'][i]), round(float(bz['snr'][i]), 2))
        bc_map[key] = {'plain': bz['bc_plain'][i], 'vad': bz['bc_vad'][i],
                       'n_active_vad': int(bz['n_active_vad'][i])}
    # noise proxy for adaptive clean/noise decision (axis-2 detector)
    pz = np.load(PROXY_NPZ, allow_pickle=True)
    pad_frac = {}
    for i in range(len(pz['pos'])):
        key = (int(pz['pos'][i]), int(pz['mode'][i]), int(pz['rate'][i]),
               str(pz['cond'][i]), round(float(pz['snr'][i]), 2))
        pad_frac[key] = float(pz['pad_frac'][i])

    # r10 axis-1 records for the vad front-end
    recs = {}
    for ph in ('a', 'b', 'c'):
        for line in (pathlib.Path(R10) / 'work' / f'r10_axis1_raw_{ph}.jsonl').read_text().splitlines():
            r = json.loads(line)
            if r['fe'] != 'vad':
                continue
            key = (r['pos'], r['mode'], r['rate'], r['cond'], round(float(r['snr']), 2))
            e = r['ev']
            if e.get('empty', False):
                recs[key] = {'empty': True}
            else:
                recs[key] = {'empty': False,
                             'sel': np.array(e['sel'], dtype=np.int32),
                             'sc': np.array(e['sc'], dtype=np.float32),
                             'f3A': np.array(e['f3A'], dtype=np.float32),
                             'f3C': np.array(e['f3C'], dtype=np.float32),
                             'n_codes': int(e['n_codes'])}
    print('records', len(recs), round(time.time() - t0, 1), 's', flush=True)

    # label split 50/50 (primary / fast) by codepoint
    cp_of = {k[0]: int(bz['cp'][i]) for i, k in enumerate(
        zip(bz['pos'], bz['mode'], bz['rate'], bz['cond'], bz['snr']))}
    prim_cps = sorted({cp_of[p] for p in range(M_PRIMARY)})
    fast_cps = sorted({cp_of[p] for p in range(M_PRIMARY, M_PRIMARY + M_FAST)})
    rng = np.random.default_rng(SPLIT_SEED)
    dev_prim = set(np.array(prim_cps)[rng.permutation(len(prim_cps))[:len(prim_cps) // 2]].tolist())
    rng2 = np.random.default_rng(SPLIT_SEED + 1)
    dev_fast = set(np.array(fast_cps)[rng2.permutation(len(fast_cps))[:len(fast_cps) // 2]].tolist())

    keys = sorted(recs.keys())

    def is_dev(k):
        cp = cp_of[k[0]]
        return cp in (dev_fast if k[2] == 3 else dev_prim)

    # per-record bc pair cost (gallery z L1) using vad-masked bc and plain bc
    for k in keys:
        r = recs[k]
        if r['empty']:
            r['bc_vad'] = np.zeros(0, dtype=np.float32)
            r['bc_plain'] = np.zeros(0, dtype=np.float32)
            continue
        sel = r['sel']
        for tag in ('vad', 'plain'):
            q = np.asarray(bc_map[k][tag], dtype=np.float64)
            mu = gal_bc[k[1]].mean(0)
            sd = gal_bc[k[1]].std(0) + 1e-12
            zq = ((q - mu) / sd).astype(np.float32)
            r['bc_' + tag] = np.abs(zq[None, :] - Zg[k[1]][sel]).mean(axis=1).astype(np.float32)
    # z-fit on DEV records per (mode, rate): f3A and bc_vad
    zstat = {}
    for mode in (0, 1):
        for rate in (1, 3):
            devk = [k for k in keys if k[1] == mode and k[2] == rate and is_dev(k) and not recs[k]['empty']]
            for tag in ('f3A', 'bc_vad', 'bc_plain'):
                vals = np.concatenate([recs[k][tag] for k in devk])
                zstat[(tag, mode, rate)] = (float(vals.mean()), float(vals.std()) + 1e-12)
    for k in keys:
        r = recs[k]
        if r['empty']:
            continue
        for tag in ('f3A', 'bc_vad', 'bc_plain'):
            mu, sd = zstat[(tag, k[1], k[2])]
            r['z_' + tag] = ((r[tag].astype(np.float64) - mu) / sd).astype(np.float32)

    def record_metrics(k, bf3, bbc, tag='bc_vad'):
        r = recs[k]
        truth = int(gal[k[1]]['lidx'][cp_of[k[0]]])
        lc = gal[k[1]]['label_class']
        if r['empty']:
            return {'rec': False, 'eq1': False, 'eq5': False, 'st1': False, 'n_codes': 0}
        sc = r['sc'].astype(np.float64).copy()
        if bf3:
            sc = sc + bf3 * r['z_f3A'].astype(np.float64)
        if bbc:
            sc = sc + bbc * r['z_' + tag].astype(np.float64)
        m = score_metrics(r['sel'], sc, truth, lc)
        m['n_codes'] = r['n_codes']
        return m

    def aggregate(keyset, metric_fn):
        """metric_fn(k) -> metrics dict; returns cells + masks"""
        cells, masks = {}, {}
        for k in keyset:
            m = metric_fn(k)
            cell = (k[2], k[1], k[3], k[4])
            c = cells.setdefault(cell, {'n': 0, 'eq1': 0, 'eq5': 0, 'st1': 0, 'rec': 0, 'n_codes': 0})
            c['n'] += 1
            for x in ('eq1', 'eq5', 'st1', 'rec'):
                c[x] += int(m[x])
            c['n_codes'] += m['n_codes']
            masks[k] = bool(m['eq1'])
        return cells, masks

    def summarize(cells):
        s = {}
        for cell, c in cells.items():
            rate, mode, cond, snr = cell
            s[f'rate{rate}|{"normal" if mode == 0 else "whisper"}|{cond}@{snr:g}dB'] = {
                'n': c['n'], 'eq1_pct': round(100.0 * c['eq1'] / c['n'], 2),
                'eq5_pct': round(100.0 * c['eq5'] / c['n'], 2),
                'st1_pct': round(100.0 * c['st1'] / c['n'], 2),
                'rec_pct': round(100.0 * c['rec'] / c['n'], 2)}
        for rate in (1, 3):
            for mode in (0, 1):
                mn = 'normal' if mode == 0 else 'whisper'
                for kind in IF.INTERFERENCES:
                    xs = [100.0 * cells[(rate, mode, kind, round(float(s), 2))]['eq1'] /
                          cells[(rate, mode, kind, round(float(s), 2))]['n']
                          for s in IF.SNRS if (rate, mode, kind, round(float(s), 2)) in cells]
                    if len(xs) == 3:
                        s[f'mean3|rate{rate}|{mn}|{kind}'] = round(sum(xs) / 3, 2)
                cc = cells.get((rate, mode, 'clean', 0.0))
                if cc:
                    s[f'clean|rate{rate}|{mn}'] = round(100.0 * cc['eq1'] / cc['n'], 2)
        return s

    dev_keys = [k for k in keys if is_dev(k)]
    test_keys = [k for k in keys if not is_dev(k)]
    out = {'schema': 'rank15-r11-axis3-noise-v1',
           'split': {'seed': SPLIT_SEED, 'dev_primary': len(dev_prim), 'dev_fast': len(dev_fast),
                     'test_primary': len(prim_cps) - len(dev_prim),
                     'test_fast': len(fast_cps) - len(dev_fast)},
           'dev_sweep': {}, 'test': {}}

    # ---- dev sweeps ----
    # (a) bc_vad beta marginal on top of r4_best (no F3), noise and clean separately
    def sweep(beta_label, fn):
        cells, masks = aggregate(dev_keys, fn)
        d = summarize(cells)
        noise_keys = [k for k in dev_keys if k[3] != 'clean']
        clean_keys = [k for k in dev_keys if k[3] == 'clean']
        n_eq = sum(masks[k] for k in noise_keys) / max(1, len(noise_keys))
        c_eq = sum(masks[k] for k in clean_keys) / max(1, len(clean_keys))
        avg_noise = float(np.mean([v for k, v in d.items() if k.startswith('mean3|')]))
        out['dev_sweep'][beta_label] = {
            'noise_eq1_pct': round(100.0 * n_eq, 3), 'clean_eq1_pct': round(100.0 * c_eq, 3),
            'mean3_avg': round(avg_noise, 3), 'cells': d}
        return avg_noise, round(100.0 * n_eq, 3), round(100.0 * c_eq, 3)

    # baseline r4_best
    sweep('r4_best', lambda k: record_metrics(k, 0, 0))
    for b in (4, 8, 16, 32, 64, 128):
        sweep(f'f3A_b{b}', lambda k, b=b: record_metrics(k, b, 0))
    for b in (4, 8, 16, 32, 64, 128):
        sweep(f'bcv_b{b}', lambda k, b=b: record_metrics(k, 0, b, 'bc_vad'))
    for b in (4, 8, 16, 32, 64):
        sweep(f'bcp_b{b}', lambda k, b=b: record_metrics(k, 0, b, 'bc_plain'))
    for bf3 in (4, 8, 16, 32):
        for bbc in (4, 8, 16, 32, 64):
            sweep(f'f3A_b{bf3}+bcv_b{bbc}', lambda k, a=bf3, b=bbc: record_metrics(k, a, b, 'bc_vad'))

    # adaptive rule: clean (pad_frac > 0.25) -> (bf3_clean, bbc_clean); noise -> (bf3_noise, bbc_noise)
    # pick (bf3_noise, bbc_noise) best on DEV noise; (bf3_clean, bbc_clean) best on DEV clean
    def adaptive_fn(bfc, bbc_c, bfn, bbc_n):
        def fn(k):
            clean = pad_frac[k] > 0.25
            if clean:
                return record_metrics(k, bfc, bbc_c, 'bc_vad')
            return record_metrics(k, bfn, bbc_n, 'bc_vad')
        return fn

    # dev candidates for adaptive
    best_noise = None
    best_clean = None
    for bfn in (0, 4, 8, 16, 32):
        for bbc_n in (0, 4, 8, 16, 32, 64):
            fn = adaptive_fn(0, 0, bfn, bbc_n)
            nk = [k for k in dev_keys if k[3] != 'clean']
            cells, masks = aggregate(nk, fn)
            avg = float(np.mean([100.0 * c['eq1'] / c['n'] for c in cells.values()]))
            key = (bfn, bbc_n)
            out['dev_sweep'][f'noise_only|f3A_b{bfn}+bcv_b{bbc_n}'] = {'mean_eq1_pct': round(avg, 3)}
            if best_noise is None or avg > best_noise[0]:
                best_noise = (avg, key)
    for bfc in (0, 32, 64, 128, 256):
        for bbc_c in (0, 8, 16, 32, 64):
            fn = adaptive_fn(bfc, bbc_c, 0, 0)
            ck = [k for k in dev_keys if k[3] == 'clean']
            cells, masks = aggregate(ck, fn)
            avg = float(np.mean([100.0 * c['eq1'] / c['n'] for c in cells.values()]))
            key = (bfc, bbc_c)
            out['dev_sweep'][f'clean_only|f3A_b{bfc}+bcv_b{bbc_c}'] = {'mean_eq1_pct': round(avg, 3)}
            if best_clean is None or avg > best_clean[0]:
                best_clean = (avg, key)
    bfn, bbc_n = best_noise[1]
    bfc, bbc_c = best_clean[1]
    out['adaptive_chosen'] = {'clean': {'f3A_beta': bfc, 'bc_beta': bbc_c, 'dev_mean_eq1': best_clean[0]},
                              'noise': {'f3A_beta': bfn, 'bc_beta': bbc_n, 'dev_mean_eq1': best_noise[0]},
                              'clean_detector': 'pad_frac > 0.25 (axis-2)'}
    print('adaptive chosen', out['adaptive_chosen'], flush=True)

    # ---- TEST evaluation ----
    test_cfgs = {
        'r4_best': lambda k: record_metrics(k, 0, 0),
        'f3A_b16': lambda k: record_metrics(k, 16, 0),
        'f3A_b128': lambda k: record_metrics(k, 128, 0),
        'f3A_b16+bcv_b16': lambda k: record_metrics(k, 16, 16, 'bc_vad'),
        'f3A_b16+bcv_b32': lambda k: record_metrics(k, 16, 32, 'bc_vad'),
        'f3A_b16+bcv_b64': lambda k: record_metrics(k, 16, 64, 'bc_vad'),
        'adaptive': adaptive_fn(bfc, bbc_c, bfn, bbc_n),
    }
    store_masks = {}
    for name, fn in test_cfgs.items():
        cells, masks = aggregate(test_keys, fn)
        out['test'][name] = summarize(cells)
        store_masks[name] = masks

    def paired(a_name, b_name, pred=None):
        a, b = store_masks[a_name], store_masks[b_name]
        ks = [k for k in test_keys if (pred is None or pred(k))]
        g = sum(1 for k in ks if (not a[k]) and b[k])
        l = sum(1 for k in ks if a[k] and (not b[k]))
        return {'n': len(ks), 'gain': g, 'loss': l, 'net': g - l,
                'p_two_sided': float(f'{mcnemar_p(g, l):.4g}')}

    out['test']['paired'] = {
        'adaptive_vs_r4_best_noise': paired('r4_best', 'adaptive', lambda k: k[3] != 'clean'),
        'adaptive_vs_r4_best_clean': paired('r4_best', 'adaptive', lambda k: k[3] == 'clean'),
        'adaptive_vs_f3A128_noise': paired('f3A_b128', 'adaptive', lambda k: k[3] != 'clean'),
        'f3A16_bc16_vs_f3A16_noise': paired('f3A_b16', 'f3A_b16+bcv_b16', lambda k: k[3] != 'clean'),
        'f3A16_bc32_vs_f3A16_noise': paired('f3A_b16', 'f3A_b16+bcv_b32', lambda k: k[3] != 'clean'),
    }
    (HERE / 'results-axis3-noise.json').write_text(json.dumps(out, ensure_ascii=False, indent=1))

    for name in test_cfgs:
        rows = {k: v for k, v in out['test'][name].items() if k.startswith('mean3|')}
        cl = {k: v for k, v in out['test'][name].items() if k.startswith('clean|')}
        print(name, 'mean3 avg', round(float(np.mean(list(rows.values()))), 2), cl)
        for rk, rv in rows.items():
            print('   ', rk, rv)
    print('paired', json.dumps(out['test']['paired'], indent=1))
    print('done', round(time.time() - t0, 1), 's')


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['feats', 'eval'])
    a = ap.parse_args()
    if a.cmd == 'feats':
        cmd_feats()
    else:
        cmd_eval()
