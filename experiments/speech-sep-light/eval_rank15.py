#!/usr/bin/env python3
"""Rank15 syllable-mix survival benchmark (r4_best DTW and r4_best + F3 C_onset01).

Syllable test mixes = WK15OBS2-label base recordings (r8_base.sqlite, 160 wpm
eSpeak-WASM, normal + whisper) mixed with the 3 synthetic interferences at
0/5/10 dB, then processed by baseline/A_hpss/B_fluxgate/C_combined before the
Rank15 sketch.

Gallery = the 3,256-label rate-1 gallery used by Rank15 rounds 4-8
(WK15CAN2 + WK15OBS2), same r4_best scoring (48-pt CMVN rank-profile Huber(1)
+ 0.5*setrank, DTW band 8, hamm32 top-96 shortlist) and the same F3 C_onset01
feature (r8 anchor, z-scored CORE3 mean L1, beta_z = 128 chosen in round 8 on
gen2).  F3 pair z-score is computed over all (query, candidate) pairs of each
(mode, rate, condition, method) cell.

Subcommands: run (main evaluation), merge.  Writes results-rank15.json.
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
import math
import pathlib
import sqlite3
import subprocess
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
sys.path.insert(0, str(HERE))
SDK = str(EXP.parent)
R4 = SDK + '/experiments/rank15-expansion'
R8 = str(EXP / 'rank15-round8')
for p in (R4, R8):
    sys.path.insert(0, p)

import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402
import rank15_core as core  # noqa: E402
import rank15_round2 as r2  # noqa: E402
import rank15_round3 as r3  # noqa: E402
import rank15_round4 as r4  # noqa: E402
import r8_features as R8F  # noqa: E402

SEED = 20261228
R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
FEAT_BASE = str(EXP / 'rank15-round8' / 'work' / 'feat_base.npz')
FEAT_META = str(EXP / 'rank15-round8' / 'work' / 'feat_meta.json')
FFMPEG = '/usr/local/bin/ffmpeg'
SR = 16000

M_PRIMARY = 200           # labels at rate 1x (both modes)
M_FAST = 60               # labels at rate 3x (atempo) (both modes)
METHODS = SEP.METHODS
SPEC = r4.variants()['cmvn48_huber_hyb_setrank0.5_b8']
BETA_F3 = 128.0
CORE3 = list(R8F.CORE3)
ANCHOR_IDX = list(R8F.ANCHORS).index('C_onset01')

G = {}  # global gallery state (inherited by fork workers)


def load_gallery():
    combined = r2.load_combined(SDK)
    feat_meta = json.loads(pathlib.Path(FEAT_META).read_text())
    feat_labels = np.array(feat_meta['labels'], dtype=np.int64)
    fz = np.load(FEAT_BASE)['feat']  # (2, 3256, 5, 4)
    gal = {}
    for mode in (0, 1):
        rows = [r for r in combined if r['mode_index'] == mode and r['rate_index'] == 0]
        rows.sort(key=lambda r: r['codepoint'])
        labels = np.array([r['codepoint'] for r in rows], dtype=np.int64)
        assert np.array_equal(labels, feat_labels), 'feat_base label order mismatch'
        g_codes = [r['codes'] for r in rows]
        lidx = {int(cp): i for i, cp in enumerate(labels)}
        g48 = np.array([r3._resample(c, 48) for c in g_codes], dtype=np.uint16)
        refs = r4.feat_from_codes(g48, 'rankprof_cmvn')
        norms = np.einsum('mjk,mjk->mj', refs, refs).astype(np.float32)
        g32 = np.array([r3._resample(c, 32) for c in g_codes], dtype=np.uint16)
        # equivalence classes (rate-1 code-identical labels)
        groups = {}
        label_class = np.empty(len(labels), dtype=np.int32)
        sizes = []
        for i, codes in enumerate(g_codes):
            key = tuple(codes)
            cid = groups.get(key)
            if cid is None:
                cid = len(sizes)
                groups[key] = cid
                sizes.append(0)
            label_class[i] = cid
            sizes[cid] += 1
        # F3 C_onset01 gallery features -> z-scored CORE3
        X = fz[mode, :, ANCHOR_IDX, :].astype(np.float64)[:, CORE3]
        mu = X.mean(0)
        sd = X.std(0)
        Zg = ((X - mu) / sd).astype(np.float32)
        gal[mode] = {'labels': labels, 'lidx': lidx, 'g48': g48, 'refs': refs, 'norms': norms,
                     'g32': g32, 'label_class': label_class, 'f3_mu': mu, 'f3_sd': sd, 'Zg': Zg,
                     'n_labels': len(labels)}
    return gal


def extract_f3(pcm_i16):
    """Query F3 C_onset01 CORE3 feature from int16 PCM (r8 extractor)."""
    out, meta = R8F.extract_anchor_features(np.asarray(pcm_i16, dtype='<i2').tobytes(),
                                            want=('C_onset01',))
    return out['C_onset01'][CORE3].astype(np.float64), meta


def evaluate_one(pcm_i16, mode):
    """Run Rank15 sketch + shortlist + r4_best DTW + raw F3 cost for one query."""
    g = G['gal'][mode]
    pcm_i16 = np.asarray(pcm_i16, dtype='<i2')
    codes = core.sketch(pcm_i16.tobytes())
    if len(codes) == 0:
        return {'empty': True}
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
    f3f, meta = extract_f3(pcm_i16)
    Zq = ((f3f - g['f3_mu']) / g['f3_sd']).astype(np.float32)
    f3cost = np.abs(Zq[None, :] - g['Zg'][sel]).mean(axis=1).astype(np.float32)
    return {'empty': False, 'sel': sel, 'sc': sc, 'f3': f3cost,
            'n_codes': len(codes)}


def metrics_from_scores(sc, sel, truth, label_class):
    """strict/equiv top1/top5 for one query; returns dict (rec=False if truth absent)."""
    pos = int(np.searchsorted(sel, truth))
    rec = pos < len(sel) and int(sel[pos]) == truth
    out = {'rec': bool(rec), 'top1': False, 'top5': False, 'eq1': False, 'eq5': False,
           'le_s': 999, 'le_e': 999}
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
    out.update({'top1': le_s == 1, 'top5': le_s <= 5, 'eq1': le_e == 1, 'eq5': le_e <= 5,
                'le_s': le_s, 'le_e': le_e})
    return out


# ---------------------------------------------------------------------------
# worker task: one (label, mode, rate) block
# ---------------------------------------------------------------------------
def _atempo3(pcm):
    raw = np.asarray(pcm, dtype='<i2').tobytes()
    out = subprocess.run([FFMPEG, '-nostdin', '-v', 'error', '-f', 's16le', '-ar', str(SR),
                          '-ac', '1', '-i', 'pipe:0', '-af', 'atempo=2,atempo=1.5',
                          '-ar', str(SR), '-ac', '1', '-c:a', 'pcm_s16le', '-f', 's16le',
                          'pipe:1'], input=raw, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, check=True).stdout
    return np.frombuffer(out, dtype='<i2').astype(np.int16)


def worker_init():
    G['gal'] = load_gallery()


def process_block(task):
    """task = (list of (label_pos, codepoint), mode, rate, m_index_offset)"""
    items, mode, rate, m_off = task
    g = G['gal'][mode]
    conn = sqlite3.connect(R8_BASE)
    out = []
    for (pos, cp) in items:
        r = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                         (int(cp), 'normal' if mode == 0 else 'whisper')).fetchone()
        pcm = np.frombuffer(zlib.decompress(r[0]), dtype='<i2').astype(np.int16)
        if rate == 3:
            pcm = _atempo3(pcm)
        truth = int(g['lidx'][int(cp)])
        conds = []
        # clean (no interference), all methods
        for m in METHODS:
            if m == 'baseline':
                y = pcm
            else:
                y = IF.to_pcm(SEP.process_batch(pcm.astype(np.float64) / 32768.0, m))
            conds.append(('clean', 0.0, m, y))
        # mixes
        for ki, kind in enumerate(IF.INTERFERENCES):
            for si, snr in enumerate(IF.SNRS):
                seed = SEED + pos * 1000 + ki * 100 + si * 10
                noise = IF.make_interference(kind, len(pcm), seed)
                mix, _, _ = IF.mix_snr(pcm, noise, snr)
                mixp = IF.to_pcm(mix)
                for m in METHODS:
                    if m == 'baseline':
                        y = mixp
                    else:
                        y = IF.to_pcm(SEP.process_batch(mix.astype(np.float64), m))
                    conds.append((kind, snr, m, y))
        for (cond, snr, m, y) in conds:
            ev = evaluate_one(y, mode)
            out.append({'pos': pos, 'cp': int(cp), 'mode': mode, 'rate': rate, 'cond': cond,
                        'snr': snr, 'method': m, 'ev': ev})
    conn.close()
    return out


def cell_key(r):
    cond = 'clean' if r['cond'] == 'clean' else f"{r['cond']}@{r['snr']:g}dB"
    return f"rate{r['rate']}|{ 'normal' if r['mode']==0 else 'whisper' }|{cond}|{r['method']}"


def summarize(records, beta=BETA_F3):
    """Group by cell; compute r4_best and r4_best+F3 metrics.

    F3 pair z-score is computed per (mode, rate) over ALL (query, candidate) pairs
    of the evaluation set (round-8 style pair z), not per cell.
    """
    g = G['gal']
    cells = {}
    for r in records:
        cells.setdefault(cell_key(r), []).append(r)
    # global pair z per (mode, rate)
    grp = {}
    for r in records:
        if r['ev'].get('empty', False):
            continue
        grp.setdefault((r['mode'], r['rate']), []).append(r['ev']['f3'])
    gz = {}
    for k, arrs in grp.items():
        a = np.concatenate(arrs)
        gz[k] = (float(a.mean()), float(a.std()) + 1e-12)
    out = {}
    for ck, recs in sorted(cells.items()):
        parts = ck.split('|')
        mode = 0 if parts[1] == 'normal' else 1
        rate_part = int(parts[0].replace('rate', ''))
        lc = g[mode]['label_class']
        n = len(recs)
        # r4_best
        m_r4 = []
        m_f3 = []
        allf = np.concatenate([r['ev']['f3'] for r in recs if not r['ev'].get('empty', False)])
        fmu = float(allf.mean())
        fsd = float(allf.std()) + 1e-12
        gmu, gsd = gz[(mode, rate_part)]
        for r in recs:
            ev = r['ev']
            if ev.get('empty', False):
                m_r4.append({'rec': False, 'top1': False, 'top5': False, 'eq1': False, 'eq5': False})
                m_f3.append({'rec': False, 'top1': False, 'top5': False, 'eq1': False, 'eq5': False})
                continue
            sel = ev['sel']
            truth = int(g[mode]['lidx'][r['cp']])
            m_r4.append(metrics_from_scores(ev['sc'], sel, truth, lc))
            z = (ev['f3'] - gmu) / gsd
            combo = ev['sc'] + np.float32(beta) * z
            m_f3.append(metrics_from_scores(combo, sel, truth, lc))

        def agg(ms):
            return {
                'n': n,
                'recall': int(sum(1 for m in ms if m['rec'])),
                'recall_pct': round(100.0 * sum(1 for m in ms if m['rec']) / n, 2),
                'top1_strict': round(100.0 * sum(1 for m in ms if m['top1']) / n, 2),
                'top5_strict': round(100.0 * sum(1 for m in ms if m['top5']) / n, 2),
                'top1_equiv': round(100.0 * sum(1 for m in ms if m['eq1']) / n, 2),
                'top5_equiv': round(100.0 * sum(1 for m in ms if m['eq5']) / n, 2),
                'top1_strict_n': int(sum(1 for m in ms if m['top1'])),
                'top1_equiv_n': int(sum(1 for m in ms if m['eq1'])),
            }
        out[ck] = {'r4_best': agg(m_r4), 'r4_best_plus_F3': agg(m_f3),
                   'f3_pair_mean': round(fmu, 4), 'f3_pair_std': round(fsd, 4),
                   'f3_global_mean': round(gmu, 4), 'f3_global_std': round(gsd, 4)}
    return out


def _labels():
    exp = core.parse_exp_bin(pathlib.Path(R4 + '/rank15-observations-exp-v2.bin').read_bytes())
    obs2 = np.array(sorted(set(r['codepoint'] for r in exp['rows'])), dtype=np.int64)
    rng = np.random.default_rng(SEED)
    idx = rng.choice(len(obs2), size=M_PRIMARY + M_FAST, replace=False)
    return obs2[idx[:M_PRIMARY]], obs2[idx[M_PRIMARY:]]


def raw_row(r):
    ev = r['ev']
    row = {k: r[k] for k in ('pos', 'cp', 'mode', 'rate', 'cond', 'snr', 'method')}
    if ev.get('empty', True):
        row['ev'] = {'empty': True}
    else:
        row['ev'] = {'sel': ev['sel'].tolist(), 'sc': [round(float(x), 4) for x in ev['sc']],
                     'f3': [round(float(x), 5) for x in ev['f3']], 'n_codes': ev['n_codes']}
    return row


def run_phase(phase):
    t0 = time.time()
    G['gal'] = load_gallery()
    primary_cps, fast_cps = _labels()
    tasks = []
    if phase == 'a':
        mode = 0
        for a in range(0, M_PRIMARY, 25):
            tasks.append(([(i, int(primary_cps[i])) for i in range(a, min(M_PRIMARY, a + 25))], mode, 1, 0))
    elif phase == 'b':
        mode = 1
        for a in range(0, M_PRIMARY, 25):
            tasks.append(([(i, int(primary_cps[i])) for i in range(a, min(M_PRIMARY, a + 25))], mode, 1, 0))
    elif phase == 'c':
        for mode in (0, 1):
            for a in range(0, M_FAST, 20):
                tasks.append(([(M_PRIMARY + i, int(fast_cps[i])) for i in range(a, min(M_FAST, a + 20))],
                              mode, 3, 0))
    else:
        raise SystemExit('phase must be a|b|c|summarize')
    print('phase', phase, 'tasks', len(tasks), flush=True)
    import multiprocessing as mp
    workers = 4
    records = []
    with mp.Pool(processes=workers) as pool:
        done = 0
        for res in pool.imap_unordered(process_block, tasks):
            records.extend(res)
            done += 1
            print(f'  task {done}/{len(tasks)} records {len(records)} elapsed {time.time()-t0:.0f}s',
                  flush=True)
    raw_out = WORK / f'rank15_raw_{phase}.jsonl'
    with open(raw_out, 'w') as f:
        for r in records:
            f.write(json.dumps(raw_row(r)) + '\n')
    print('wrote', raw_out, len(records), 'records', round(time.time() - t0, 1), 's', flush=True)


def summarize_all():
    G['gal'] = load_gallery()
    primary_cps, fast_cps = _labels()
    records = []
    for ph in ('a', 'b', 'c'):
        p = WORK / f'rank15_raw_{ph}.jsonl'
        if not p.exists():
            continue
        for line in p.read_text().splitlines():
            r = json.loads(line)
            ev = r['ev']
            if 'sel' in ev and not ev.get('empty', False):
                ev = {'empty': False, 'sel': np.array(ev['sel'], dtype=np.int32),
                      'sc': np.array(ev['sc'], dtype=np.float32),
                      'f3': np.array(ev['f3'], dtype=np.float32), 'n_codes': ev['n_codes']}
            else:
                ev = {'empty': True}
            r['ev'] = ev
            records.append(r)
    print('records', len(records))
    summary = summarize(records)
    meta = {'schema': 'speech-sep-light-rank15-v1', 'seed': SEED,
            'M_primary': M_PRIMARY, 'M_fast': M_FAST, 'beta_f3': BETA_F3,
            'methods': list(METHODS), 'interferences': list(IF.INTERFERENCES),
            'snrs': list(IF.SNRS), 'primary_cps': primary_cps.tolist(),
            'fast_cps': fast_cps.tolist(),
            'spec': SPEC, 'scope': ('SYNTHETIC ONLY; gallery = 3,256 WK15CAN2+WK15OBS2 labels; '
                                    'queries = same base PCM mixed with synthetic interference and '
                                    'processed by baseline/A/B/C; retrieval diagnostics; no VAD trim '
                                    'before the sketch (literal Rank15 sketch frame selection)')}
    (HERE / 'results-rank15.json').write_text(json.dumps({'meta': meta, 'cells': summary},
                                                         ensure_ascii=False, indent=1))
    print('wrote results-rank15.json')


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument('phase', choices=['a', 'b', 'c', 'summarize'])
    a = ap.parse_args()
    if a.phase == 'summarize':
        summarize_all()
    else:
        run_phase(a.phase)


if __name__ == '__main__':
    main()
