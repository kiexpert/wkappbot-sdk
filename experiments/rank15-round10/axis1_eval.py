#!/usr/bin/env python3
"""Round-10 axis 1 — VAD active-frame gate + active F3 anchor (Rank15 survival).

Same evaluation set as speech-sep-light (round 9) `eval_rank15.py`:
  * gallery = 3,256 rate-1 labels (WK15CAN2 + WK15OBS2), same r4_best DTW
    (cmvn48_huber_hyb_setrank0.5_b8, hamm32 top-96 shortlist) — DTW untouched.
  * queries = 260 WK15OBS2 labels (200 primary @1x + 60 fast @3x atempo),
    both modes (normal / whisper), mixed with the 3 synthetic interferences at
    0/5/10 dB (same seed rule) + clean.
  * F3 auxiliary cost outside the DTW: final = r4_best + 128 * z_pair(F3), with
    two anchors:
      C_onset01        r8/r9 anchor: pad-stripped grid frames 0,1 (noise-corrupted
                       under continuous noise -> the round-9 negative result)
      active_onset01   first two frames that pass the VAD active-frame gate on
                       the pad-stripped grid (new: active-region anchor)
  * sketch front-ends (frame selection):
      baseline   production rank15_core.sketch (POWER_FLOOR -60 dBFS only)
      vad        same sketch arithmetic but frames must pass the VAD gate
      B_fluxgate round-9 separation method B output (not gated)
      B_vad      B output + VAD gate
  Round-9 reference: per-cell r4_best and +F3(C_onset01) numbers are stored in
  ../speech-sep-light/results-rank15.json.

Subcommands: run a|b|c | summarize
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
import json
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(EXP / 'speech-sep-light'))
sys.path.insert(0, str(EXP / 'rank15-round8'))
sys.path.insert(0, str(EXP / 'rank15-expansion'))

import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402
import rank15_core as core  # noqa: E402
import rank15_round3 as r3  # noqa: E402
import rank15_round4 as r4  # noqa: E402
import r8_features as R8F  # noqa: E402
import eval_rank15 as E  # noqa: E402
import vad_gate as VG  # noqa: E402

SEED = E.SEED
R8_BASE = E.R8_BASE
M_PRIMARY = E.M_PRIMARY
M_FAST = E.M_FAST
SPEC = E.SPEC
BETA_F3 = 128.0
CORE3 = list(R8F.CORE3)
G = {}


def _code_from_be(be):
    order = sorted(range(8), key=lambda b: (-float(be[b]), b))[:5]
    code = 0
    for b in order:
        code = (code << 3) | b
    return code


def sketch_from_feat(feat, mask=None):
    F = len(feat['pw'])
    step = (F + core.MAX_CODES - 1) // core.MAX_CODES
    pw = feat['pw']
    be = feat['be']
    out = []
    for f in range(0, F, step):
        if float(pw[f]) < core.POWER_FLOOR:
            continue            # silence guard (kept: VAD must not add sub-floor frames)
        if mask is not None and not mask[f]:
            continue            # VAD active-frame gate
        out.append(_code_from_be(be[f]))
    return out


def score_from_codes(codes, mode):
    if len(codes) == 0:
        return None
    g = G['gal'][mode]
    q32 = r3._resample(codes, 32)
    d = core.POPCOUNT[np.bitwise_xor(g['g32'], q32)].sum(axis=1, dtype=np.int32)
    cut = np.partition(d, 95)[95]
    sel = np.flatnonzero(d <= cut).astype(np.int32)
    q48 = r3._resample(codes, 48)
    qf = r4.feat_from_codes(q48, 'rankprof_cmvn')
    qn = np.einsum('ik,ik->i', qf, qf).astype(np.float32)
    C = r4.feat_cost(qf, g['refs'][sel], 'huber', 1.0, qn, g['norms'][sel])
    C = C + np.float32(0.5) * r4._setrank_fast(q48, g['g48'][sel], 2.0)
    sc = r4.fast_dtw(C, SPEC, 48).astype(np.float32)
    return sel, sc


def f3_cost_from_feats(f4, sel, mode):
    """f4: 4-vector (hb47,hb57,centroid,tilt) -> mean L1 z-cost vs gal Zg[sel]."""
    g = G['gal'][mode]
    x = np.asarray(f4, dtype=np.float64)[CORE3]
    Zq = ((x - g['f3_mu']) / g['f3_sd']).astype(np.float32)
    return np.abs(Zq[None, :] - g['Zg'][sel]).mean(axis=1).astype(np.float32)


def pad_stripped_feats(x):
    """r8 C_onset01 grid: strip leading/trailing zero samples of the float clip."""
    nz = np.flatnonzero(x != 0)
    if len(nz) == 0:
        return None
    speech = x[nz[0]:nz[-1] + 1]
    return VG.frame_features(speech)


def anchor_c_from_stripped(feat_s):
    if feat_s is None:
        return np.zeros(4)
    be = feat_s['be']
    F = len(be)
    return R8F._spectrum_feats(be[[0, min(1, F - 1)]])


def anchor_active_from_stripped(feat_s, model):
    if feat_s is None:
        return np.zeros(4)
    mask, _, _ = VG.gate_frames(feat_s, model)
    a = np.flatnonzero(mask)
    if len(a) == 0:
        # fall back to first above-floor frame, else first frame
        be = feat_s['be']
        above = np.flatnonzero(feat_s['pw'] >= core.POWER_FLOOR)
        t0 = int(above[0]) if len(above) else 0
    else:
        t0 = int(a[0])
    be = feat_s['be']
    F = len(be)
    return R8F._spectrum_feats(be[[t0, min(t0 + 1, F - 1)]])


def evaluate_output(y_i16, mode, model, with_b=False):
    """Evaluate one front-end output (int16 PCM) -> dict of sketch outputs."""
    y = np.asarray(y_i16, dtype='<i2')
    xf = y.astype(np.float64) / 32768.0
    feat = VG.frame_features(xf)
    mask, _, _ = VG.gate_frames(feat, model)
    feat_s = pad_stripped_feats(xf)  # same as frame_features at nz[0]=0 for noisy
    if feat_s is None:
        feat_s = feat
    f3c4 = anchor_c_from_stripped(feat_s)
    f3a4 = anchor_active_from_stripped(feat_s, model)
    out = {}
    for key, codes in (('base', sketch_from_feat(feat, None)),
                       ('vad', sketch_from_feat(feat, mask))):
        if len(codes) == 0:
            out[key] = {'empty': True}
            continue
        sc_pair = score_from_codes(codes, mode)
        if sc_pair is None:
            out[key] = {'empty': True}
            continue
        sel, sc = sc_pair
        out[key] = {'empty': False, 'sel': sel, 'sc': sc,
                    'f3C': f3_cost_from_feats(f3c4, sel, mode),
                    'f3A': f3_cost_from_feats(f3a4, sel, mode), 'n_codes': len(codes)}
    return out


def worker_init():
    G['gal'] = E.load_gallery()
    G['model'] = VG.load_model()


def process_block(task):
    items, mode, rate = task
    g = G['gal'][mode]
    model = G['model']
    conn = sqlite3.connect(R8_BASE)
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
            ev = evaluate_output(y, mode, model)
            for fe, key in (('base', 'baseline'), ('vad', 'vad')):
                e = ev[fe]
                out.append(_rec(pos, cp, mode, rate, cond, snr, key, e))
            if cond != 'clean':
                yf = y.astype(np.float64) / 32768.0
                yb = IF.to_pcm(SEP.process_batch(yf, 'B_fluxgate'))
                evb = evaluate_output(yb, mode, model)
                for fe, key in (('base', 'B_fluxgate'), ('vad', 'B_vad')):
                    out.append(_rec(pos, cp, mode, rate, cond, snr, key, evb[fe]))
    conn.close()
    return out


def _rec(pos, cp, mode, rate, cond, snr, frontend, e):
    row = {'pos': pos, 'cp': int(cp), 'mode': mode, 'rate': rate, 'cond': cond,
           'snr': snr, 'fe': frontend}
    if e.get('empty', True):
        row['ev'] = {'empty': True}
    else:
        row['ev'] = {'sel': e['sel'].tolist(),
                     'sc': [round(float(x), 4) for x in e['sc']],
                     'f3C': [round(float(x), 5) for x in e['f3C']],
                     'f3A': [round(float(x), 5) for x in e['f3A']],
                     'n_codes': int(e['n_codes'])}
    return row


def run_phase(phase):
    t0 = time.time()
    G['gal'] = E.load_gallery()
    G['model'] = VG.load_model()
    primary, fast = E._labels()
    tasks = []
    if phase == 'a':
        for a in range(0, M_PRIMARY, 20):
            tasks.append(([(i, int(primary[i])) for i in range(a, min(M_PRIMARY, a + 20))], 0, 1))
    elif phase == 'b':
        for a in range(0, M_PRIMARY, 20):
            tasks.append(([(i, int(primary[i])) for i in range(a, min(M_PRIMARY, a + 20))], 1, 1))
    elif phase == 'c':
        for mode in (0, 1):
            for a in range(0, M_FAST, 10):
                tasks.append(([(M_PRIMARY + i, int(fast[i])) for i in range(a, min(M_FAST, a + 10))],
                              mode, 3))
    else:
        raise SystemExit('phase a|b|c|summarize')
    print('phase', phase, 'tasks', len(tasks), flush=True)
    import multiprocessing as mp
    recs = []
    with mp.Pool(processes=4) as pool:
        done = 0
        for res in pool.imap_unordered(process_block, tasks):
            recs.extend(res)
            done += 1
            print(f'  task {done}/{len(tasks)} recs {len(recs)} {time.time()-t0:.0f}s', flush=True)
    outp = WORK / f'r10_axis1_raw_{phase}.jsonl'
    with open(outp, 'w') as f:
        for r in recs:
            f.write(json.dumps(r) + '\n')
    print('wrote', outp, len(recs), round(time.time() - t0, 1), 's', flush=True)


def metrics_from_scores(sc, sel, truth, label_class):
    pos = int(np.searchsorted(sel, truth))
    rec = pos < len(sel) and int(sel[pos]) == truth
    out = {'rec': bool(rec), 'top1': False, 'top5': False, 'eq1': False, 'eq5': False}
    if not rec:
        return out
    ts = float(sc[pos])
    le_s = int((sc <= ts).sum())
    cl = label_class[sel]
    tcl = int(label_class[truth])
    cmin = {}
    for c, v in zip(cl.tolist(), sc.tolist()):
        if c not in cmin or v < cmin[c]:
            cmin[c] = v
    tv = cmin[tcl]
    le_e = int(sum(1 for v in cmin.values() if v <= tv))
    out.update({'top1': le_s == 1, 'top5': le_s <= 5, 'eq1': le_e == 1, 'eq5': le_e <= 5})
    return out


def cell_key(r):
    cond = 'clean' if r['cond'] == 'clean' else f"{r['cond']}@{r['snr']:g}dB"
    return f"rate{r['rate']}|{'normal' if r['mode']==0 else 'whisper'}|{cond}|{r['fe']}"


def load_records():
    recs = []
    for ph in ('a', 'b', 'c'):
        p = WORK / f'r10_axis1_raw_{ph}.jsonl'
        if not p.exists():
            continue
        for line in p.read_text().splitlines():
            r = json.loads(line)
            ev = r['ev']
            if not ev.get('empty', False):
                ev = {'empty': False, 'sel': np.array(ev['sel'], dtype=np.int32),
                      'sc': np.array(ev['sc'], dtype=np.float32),
                      'f3C': np.array(ev['f3C'], dtype=np.float32),
                      'f3A': np.array(ev['f3A'], dtype=np.float32),
                      'n_codes': ev['n_codes']}
            else:
                ev = {'empty': True}
            r['ev'] = ev
            recs.append(r)
    return recs


BETA_SWEEP = (4.0, 16.0, 32.0, 64.0, 128.0)


def summarize():
    t0 = time.time()
    G['gal'] = E.load_gallery()
    recs = load_records()
    print('records', len(recs), flush=True)
    g = G['gal']
    # global pair z per (mode, rate) per anchor, over all records (r9 convention)
    grp = {}
    for r in recs:
        if not r['ev'].get('empty', False):
            grp.setdefault((r['mode'], r['rate']), {'C': [], 'A': []})
            grp[(r['mode'], r['rate'])]['C'].append(r['ev']['f3C'])
            grp[(r['mode'], r['rate'])]['A'].append(r['ev']['f3A'])
    gz = {}
    for k, d in grp.items():
        gz[k] = {}
        for an in ('C', 'A'):
            a = np.concatenate(d[an])
            gz[k][an] = (float(a.mean()), float(a.std()) + 1e-12)
    cells = {}
    for r in recs:
        cells.setdefault(cell_key(r), []).append(r)
    out = {}
    masks = {}   # (key query, variant) -> bool array per cell
    cell_records = {}
    for ck, recs_c in sorted(cells.items()):
        parts = ck.split('|')
        mode = 0 if parts[1] == 'normal' else 1
        rate_part = int(parts[0].replace('rate', ''))
        lc = g[mode]['label_class']
        n = len(recs_c)
        gmu_c, gsd_c = gz[(mode, rate_part)]['C']
        gmu_a, gsd_a = gz[(mode, rate_part)]['A']
        res_variants = {'r4_best': [], 'plus_f3C': [], 'plus_f3A': []}
        sweep_res = {(an, b): [] for an in ('C', 'A') for b in BETA_SWEEP}
        ncodes = []
        for r in recs_c:
            ev = r['ev']
            truth = int(g[mode]['lidx'][r['cp']])
            if ev.get('empty', False):
                fails = {'rec': False, 'top1': False, 'top5': False, 'eq1': False, 'eq5': False}
                for k in res_variants:
                    res_variants[k].append(fails)
                for k in sweep_res:
                    sweep_res[k].append(fails)
                ncodes.append(0)
                continue
            ncodes.append(ev['n_codes'])
            sel = ev['sel']
            res_variants['r4_best'].append(metrics_from_scores(ev['sc'], sel, truth, lc))
            for an, mu_, sd_, k in (('C', gmu_c, gsd_c, 'plus_f3C'), ('A', gmu_a, gsd_a, 'plus_f3A')):
                z = (ev['f3' + an] - mu_) / sd_
                combo = ev['sc'] + np.float32(BETA_F3) * z
                res_variants[k].append(metrics_from_scores(combo, sel, truth, lc))
                if BETA_F3 in BETA_SWEEP:
                    sweep_res[(an, BETA_F3)].append(res_variants[k][-1])
                for b in BETA_SWEEP:
                    if b == BETA_F3:
                        continue
                    sweep_res[(an, b)].append(
                        metrics_from_scores(ev['sc'] + np.float32(b) * z, sel, truth, lc))

        def agg(ms):
            return {'n': n,
                    'recall_pct': round(100.0 * sum(1 for m in ms if m['rec']) / n, 2),
                    'top1_strict': round(100.0 * sum(1 for m in ms if m['top1']) / n, 2),
                    'top5_strict': round(100.0 * sum(1 for m in ms if m['top5']) / n, 2),
                    'top1_equiv': round(100.0 * sum(1 for m in ms if m['eq1']) / n, 2),
                    'top5_equiv': round(100.0 * sum(1 for m in ms if m['eq5']) / n, 2),
                    'top1_equiv_n': int(sum(1 for m in ms if m['eq1']))}
        cell_out = {k: agg(v) for k, v in res_variants.items()}
        cell_out['n_codes_mean'] = round(float(np.mean(ncodes)), 2)
        cell_out['n_codes_median'] = float(np.median(ncodes))
        sw = {}
        for (an, b) in sweep_res:
            v = sweep_res[(an, b)]
            sw.setdefault(f'plus_f3{an}', {})[f'{b:g}'] = {
                'top1_equiv': round(100.0 * sum(1 for m in v if m['eq1']) / n, 2),
                'top5_equiv': round(100.0 * sum(1 for m in v if m['eq5']) / n, 2)}
        cell_out['beta_sweep'] = sw
        out[ck] = cell_out
        mask_d = {}
        for k, v in res_variants.items():
            mask_d[k] = {'eq1': np.array([m['eq1'] for m in v]), 'eq5': np.array([m['eq5'] for m in v]),
                         'st1': np.array([m['top1'] for m in v])}
        masks[ck] = mask_d
        cell_records[ck] = [(r['pos'], r['cp'], r['mode'], r['rate'], r['cond'], r['snr']) for r in recs_c]

    # paired McNemar: per (rate, mode, cond) compare each front-end to baseline
    def mcnemar_p(gain, loss):
        n = gain + loss
        if n == 0:
            return 1.0
        k = min(gain, loss)
        s = sum(__import__('math').comb(n, i) for i in range(k + 1))
        logp = __import__('math').log(s) + __import__('math').log(2.0) - n * __import__('math').log(2.0)
        return 1.0 if logp >= 0 else __import__('math').exp(logp)

    paired = {}
    groups = {}
    for ck, keys in cell_records.items():
        rate, mode_s, cond, fe = ck.split('|')
        groups.setdefault((rate, mode_s, cond), {})[fe] = keys
    for gk, fe_dict in sorted(groups.items()):
        base_fe = 'baseline'
        if base_fe not in fe_dict:
            continue
        for fe, keys in fe_dict.items():
            if fe == base_fe:
                continue
            if keys != fe_dict[base_fe]:
                continue  # must be same query order
            for var in ('r4_best', 'plus_f3C', 'plus_f3A'):
                for met in ('eq1', 'eq5'):
                    a_key = f"{gk[0]}|{gk[1]}|{gk[2]}|{base_fe}"
                    b_key = f"{gk[0]}|{gk[1]}|{gk[2]}|{fe}"
                    a = masks[a_key][var][met]
                    b = masks[b_key][var][met]
                    gain = int((~a & b).sum())
                    loss = int((a & ~b).sum())
                    paired.setdefault(f'{gk[0]}|{gk[1]}|{gk[2]}|{fe}', {}).setdefault(var, {})[met] = {
                        'gain': gain, 'loss': loss, 'net': gain - loss,
                        'p_two_sided': float(f'{mcnemar_p(gain, loss):.4g}')}

    res = {'meta': {'schema': 'rank15-r10-axis1-v1', 'seed': SEED,
                    'M_primary': M_PRIMARY, 'M_fast': M_FAST, 'beta_f3': BETA_F3,
                    'interferences': list(IF.INTERFERENCES), 'snrs': list(IF.SNRS),
                    'primary_cps': E._labels()[0].tolist(), 'fast_cps': E._labels()[1].tolist(),
                    'vad_model_meta': VG.load_model()['meta'],
                    'f3_pair_z_global': {f'{k[0]}|{k[1]}': {a: {'mean': round(gz[k][a][0], 5),
                                                                 'std': round(gz[k][a][1], 5)}
                                                              for a in ('C', 'A')} for k in gz},
                    'scope': ('SYNTHETIC ONLY (eSpeak-WASM syllable base PCM + synthetic interference); '
                              'gallery = 3,256 WK15CAN2+WK15OBS2 labels; r4_best DTW unchanged; F3 added '
                              'outside DTW as +128*z_pair; VAD = logistic 14-dim frame gate trained on 120 '
                              'disjoint dev labels')},
           'cells': out, 'paired_vs_baseline': paired}
    (HERE / 'results-axis1.json').write_text(json.dumps(res, ensure_ascii=False, indent=1))
    print('wrote results-axis1.json', round(time.time() - t0, 1), 's')


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument('phase', choices=['a', 'b', 'c', 'summarize'])
    a = ap.parse_args()
    if a.phase == 'summarize':
        summarize()
    else:
        run_phase(a.phase)


if __name__ == '__main__':
    main()
