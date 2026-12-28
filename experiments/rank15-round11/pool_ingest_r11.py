#!/usr/bin/env python3
"""Ingest round-11 generated samples into the shared Rank15 main pool DB.

Origin = R11_3SEG_BYPASS, round = 'r11-3seg-bypass'.  All rows are NOISY
(noise='noisy', tags include "잡음포함" + "noise:<kind>" + "snr:<x>dB").

  * syllable mix outputs under the round-11 VAD auto-bypass rule (4,680 rows =
    260 labels [200 @1x + 60 @3x atempo] x 2 modes x 9 mixtures):
      pad_frac > 0.25 (axis-2 clean detector) -> un-gated mixture (bypass),
      else -> VAD audio-gated mixture.  tags: 'vad-bypass-rule', 'syllable-mix',
      'derived', noise/snr; plus 'bypass:clean-pad_frac' or 'vad-gated'.
  * fresh calibration noise-only clips for the bypass detector sanity check
    (3 interference kinds x 30 seeds, 0.6-1.6 s, RMS -30/-24/-18 dBFS -> 90
    rows; tags 'bypass-calib-noise', 'noise-only', 'derived', 'noise:<kind>').

Idempotent: sha256 key includes origin + origin_row (INSERT OR IGNORE).
No pruning / deletion.  Release originals untouched.
Writes pool-ingest-r11.json.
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
import subprocess
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
POOL = HERE.parent / 'rank15-pool'
R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(POOL))
sys.path.insert(0, str(EXP / 'speech-sep-light'))
sys.path.insert(0, str(EXP / 'rank15-expansion'))
sys.path.insert(0, str(EXP / 'rank15-round10'))
import pool_ingest as pi  # noqa: E402
import vad_gate as VG  # noqa: E402
import interference as IF  # noqa: E402
import eval_rank15 as E  # noqa: E402
import axis2_gate as GATE  # noqa: E402
import r11_axis2_bypass as BY  # noqa: E402

SEED = 20261228
ORIGIN = 'R11_3SEG_BYPASS'
ROUND = 'r11-3seg-bypass'
M_PRIMARY, M_FAST = 200, 60
PAD_THR = 0.25


def _sha(b):
    import hashlib
    return hashlib.sha256(b).hexdigest()


def _atempo3(pcm):
    raw = np.asarray(pcm, dtype='<i2').tobytes()
    out = subprocess.run(['/usr/local/bin/ffmpeg', '-nostdin', '-v', 'error', '-f', 's16le',
                          '-ar', '16000', '-ac', '1', '-i', 'pipe:0', '-af', 'atempo=2,atempo=1.5',
                          '-ar', '16000', '-ac', '1', '-c:a', 'pcm_s16le', '-f', 's16le', 'pipe:1'],
                         input=raw, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                         check=True).stdout
    return np.frombuffer(out, dtype='<i2').astype(np.int16)


def _labels():
    exp = pi.core.parse_exp_bin((pathlib.Path(str(EXP / 'rank15-expansion'))
                                 / 'rank15-observations-exp-v2.bin').read_bytes())
    obs2 = np.array(sorted(set(x['codepoint'] for x in exp['rows'])), dtype=np.int64)
    rng = np.random.default_rng(SEED)
    idx = rng.choice(len(obs2), size=M_PRIMARY + M_FAST, replace=False)
    return obs2[idx[:M_PRIMARY]], obs2[idx[M_PRIMARY:]]


def _mkrow(label, codepoint, mode, noise, speed, skind, tags, pcm_out, extra, rate):
    codes = pi.core.sketch(np.asarray(pcm_out, dtype='<i2').tobytes())
    if not codes:
        return None
    blob = pi.core.pack_codes(codes)
    return {'lang': 'ko', 'label': label, 'codepoint': codepoint, 'mode': mode,
            'noise': noise, 'speed': speed, 'stretch_kind': skind,
            'tags': json.dumps(tags, ensure_ascii=False), 'frames_blob': blob,
            'code_count': len(codes), 'frames_sha256': _sha(blob),
            'pcm_sha256': _sha(np.asarray(pcm_out, dtype='<i2').tobytes()),
            'rate_requested': rate, 'extra': json.dumps(extra, ensure_ascii=False)}


def _syll_block(task):
    pos, cp, mode, rate, model = task
    conn = sqlite3.connect(R8_BASE)
    pz = conn.execute('SELECT pcm_z FROM base WHERE codepoint=? AND mode=? AND speed=160',
                      (int(cp), 'normal' if mode == 0 else 'whisper')).fetchone()[0]
    conn.close()
    pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2').astype(np.int16)
    if rate == 3:
        pcm = _atempo3(pcm)
    label = chr(int(cp))
    mode_name = 'normal' if mode == 0 else 'whisper'
    speed = '1' if rate == 1 else '3'
    skind = 'none' if rate == 1 else 'atempo'
    out = []
    for ki, kind in enumerate(IF.INTERFERENCES):
        for si, snr in enumerate(IF.SNRS):
            seed = SEED + pos * 1000 + ki * 100 + si * 10
            noise = IF.make_interference(kind, len(pcm), seed)
            mix, _, _ = IF.mix_snr(pcm, noise, snr)
            mixp = IF.to_pcm(mix)
            pf = BY.clip_proxies(mixp, model)['pad_frac']
            bypass = pf > PAD_THR
            if bypass:
                outp = mixp
                btags = ['vad-bypass-rule', 'syllable-mix', 'derived', 'bypass:clean-pad_frac']
            else:
                outp = VG.audio_gate(mixp, model)
                btags = ['vad-bypass-rule', 'syllable-mix', 'derived', 'vad-gated',
                         'vad:energy_spectral_logistic']
            btags = ['r11-3seg-bypass', f'noise:{kind}', f'snr:{snr:g}dB'] + btags
            r = _mkrow(label, int(cp), mode_name, 'noisy', speed, skind,
                       pi.tags_for('noisy', btags), outp,
                       {'codepoint': int(cp), 'syllable': label, 'rate': rate,
                        'interference': kind, 'snr_db': snr,
                        'variant': 'mixture_bypass' if bypass else 'mixture_vad_gated',
                        'pad_frac': round(float(pf), 4)}, float(speed))
            if r is not None:
                out.append(r)
    return out


def rows_from_syllables(model):
    primary, fast = _labels()
    tasks = []
    for pos, cp in enumerate(primary):
        for mode in (0, 1):
            tasks.append((int(pos), int(cp), mode, 1, model))
    for i, cp in enumerate(fast):
        for mode in (0, 1):
            tasks.append((M_PRIMARY + i, int(cp), mode, 3, model))
    print('syllable blocks', len(tasks), flush=True)
    import multiprocessing as mp
    rows = []
    t0 = time.time()
    with mp.Pool(4) as pool:
        for res in pool.map(_syll_block, tasks, chunksize=4):
            rows.extend(res)
    print('syllable rows', len(rows), round(time.time() - t0, 1), 's', flush=True)
    return rows


def rows_from_calib_noise(model):
    """Fresh noise-only clips (new seed base) + bypass detector sanity check."""
    rng = np.random.RandomState(SEED + 11111)
    rows = []
    det = {}
    for ki, kind in enumerate(IF.INTERFERENCES):
        n_noise = n_tot = 0
        for s in range(30):
            L = int(rng.uniform(0.6, 1.6) * 16000)
            y = IF.make_interference(kind, L, SEED + 13000 + ki * 1000 + s)
            rms_t = 10 ** (rng.choice([-30.0, -24.0, -18.0]) / 20.0)
            y = y / (np.sqrt(np.mean(y ** 2)) + 1e-12) * rms_t
            pcm = IF.to_pcm(np.clip(y, -0.999, 0.999))
            pf = BY.clip_proxies(pcm, model)['pad_frac']
            detected_noise = pf <= PAD_THR
            n_tot += 1
            n_noise += int(detected_noise)
            tags = pi.tags_for('noisy', ['r11-3seg-bypass', 'bypass-calib-noise', 'noise-only',
                                         'derived', f'noise:{kind}'])
            r = _mkrow(f'calib-noise-{kind}', None, 'normal', 'noisy', '1', 'none', tags, pcm,
                       {'variant': 'bypass_calib_noise', 'kind': kind, 'index': int(ki * 30 + s),
                        'pad_frac': round(float(pf), 4), 'detected_noise': bool(detected_noise)}, 1.0)
            if r is not None:
                rows.append(r)
        det[kind] = {'n': n_tot, 'detected_noise_pct': round(100.0 * n_noise / max(1, n_tot), 1)}
    return rows, det


def main():
    t0 = time.time()
    model = VG.load_model()
    pi.init()
    rows_syll = rows_from_syllables(model)
    rows_calib, det = rows_from_calib_noise(model)
    print('calib noise rows', len(rows_calib), 'detector', det, flush=True)
    rows = rows_syll + rows_calib
    for r_i, d in enumerate(rows):
        d['sha256'] = pi.sha_key(d['lang'], d['label'], d['mode'], d['noise'], d['speed'],
                                 d['stretch_kind'], d['frames_sha256'], ORIGIN, r_i)
        d['origin'] = ORIGIN
        d['origin_row'] = r_i
        d['created_at'] = pi.now_utc()
        d['source'] = pi.SOURCE_WASM
        d['synth_ver'] = pi.SYNTH_WASM
        d['round'] = ROUND
    conn = pi.connect()
    try:
        ins, skip = pi.insert_rows(conn, rows)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('last_ingest_r11_3seg_bypass_utc', pi.now_utc()))
        conn.commit()
    finally:
        conn.close()
    c = pi.connect()
    n_total = c.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    n_orig = c.execute('SELECT COUNT(*) FROM tokens WHERE origin=?', (ORIGIN,)).fetchone()[0]
    viol = c.execute("SELECT COUNT(*) FROM tokens WHERE origin=? AND (noise!='noisy' OR tags NOT LIKE '%잡음포함%')",
                     (ORIGIN,)).fetchone()[0]
    c.close()
    summary = {'origin': ORIGIN, 'round': ROUND, 'rows_built': len(rows), 'inserted': ins,
               'skipped_existing': skip, 'pool_total_rows': n_total, 'origin_rows': n_orig,
               'tag_violations': viol,
               'breakdown': {'syllable_bypass': len(rows_syll), 'calib_noise': len(rows_calib)},
               'calib_noise_detector': det,
               'elapsed_s': round(time.time() - t0, 1)}
    print(json.dumps(summary, ensure_ascii=False))
    (HERE / 'pool-ingest-r11.json').write_text(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
