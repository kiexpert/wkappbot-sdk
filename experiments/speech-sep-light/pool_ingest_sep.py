#!/usr/bin/env python3
"""Ingest the speech-separation benchmark samples into the shared Rank15 main pool DB.

Origin = R9_SPEECH_SEP, round = 'r9-sep-light'.

Rows:
  * sentence stress set (work/stress.sqlite)
      - 15 clean clips            noise='clean', tags include '무노이즈'
      - 135 interference mixtures noise='noisy', tags include '잡음포함', 'noise:<kind>', 'snr:<x>dB'
      - 405 separated outputs     noise='noisy' (residual noise), tags + 'sep:<method>', 'derived'
  * syllable test mixes (same deterministic labels as eval_rank15.py: 200 primary @1x + 60 fast @3x,
    both modes)
      - clean syllable clips      noise='clean'   -> '무노이즈'
      - 9 mixtures per clip       noise='noisy'   -> '잡음포함', 'noise:<kind>', 'snr:<x>dB'
      - separated outputs         noise='noisy'   -> + 'sep:<method>'

Idempotent: sha256 key includes origin + origin_row (INSERT OR IGNORE).
No pruning / representative selection.  Release originals untouched (read only).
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
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(POOL))
import pool_ingest as pi  # noqa: E402
import sep_core as SEP  # noqa: E402
import interference as IF  # noqa: E402

R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
SEED = 20261228
ORIGIN = 'R9_SPEECH_SEP'
ROUND = 'r9-sep-light'
M_PRIMARY = 200
M_FAST = 60
FFMPEG = '/usr/local/bin/ffmpeg'


def _sha(b):
    import hashlib
    return hashlib.sha256(b).hexdigest()


def _sketch(pcm_i16):
    codes = pi.core.sketch(np.asarray(pcm_i16, dtype='<i2').tobytes())
    return codes


def _atempo3(pcm):
    raw = np.asarray(pcm, dtype='<i2').tobytes()
    out = subprocess.run([FFMPEG, '-nostdin', '-v', 'error', '-f', 's16le', '-ar', '16000',
                          '-ac', '1', '-i', 'pipe:0', '-af', 'atempo=2,atempo=1.5',
                          '-ar', '16000', '-ac', '1', '-c:a', 'pcm_s16le', '-f', 's16le',
                          'pipe:1'], input=raw, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, check=True).stdout
    return np.frombuffer(out, dtype='<i2').astype(np.int16)


def _row(origin_row, lang, label, codepoint, mode, noise, speed, stretch_kind, tags,
         pcm_i16, extra, rate=None):
    codes = _sketch(pcm_i16)
    if not codes:
        raise RuntimeError(f'empty sketch row {origin_row} {label} {mode} {noise}')
    blob = pi.core.pack_codes(codes)
    fsha = _sha(blob)
    sha = pi.sha_key(lang, label, mode, noise, speed, stretch_kind, fsha, ORIGIN, origin_row)
    return {
        'sha256': sha, 'lang': lang, 'label': label, 'codepoint': codepoint, 'mode': mode,
        'noise': noise, 'speed': speed, 'stretch_kind': stretch_kind,
        'source': pi.SOURCE_WASM, 'synth_ver': pi.SYNTH_WASM, 'round': ROUND,
        'tags': json.dumps(tags, ensure_ascii=False), 'frames_blob': blob,
        'created_at': pi.now_utc(), 'origin': ORIGIN, 'origin_row': origin_row,
        'code_count': len(codes), 'frames_sha256': fsha,
        'pcm_sha256': _sha(np.asarray(pcm_i16, dtype='<i2').tobytes()),
        'rate_requested': rate, 'rate_observed': None, 'canonical_id': None,
        'extra': json.dumps(extra, ensure_ascii=False),
    }


def rows_from_stress():
    conn = sqlite3.connect(str(WORK / 'stress.sqlite'))
    clips = conn.execute('SELECT clip_id, sentence, text, voice, mode, speed, stretch_kind, '
                         'syllables, pcm_z FROM clips ORDER BY clip_id').fetchall()
    meta = json.loads((WORK / 'stress_meta.json').read_text())
    cond_of = {int(k): v['cond'] for k, v in meta['clip_meta'].items()}
    rows = []
    r = 0
    # clean clips
    for cid, sent, text, voice, mode, speed, skind, syl, pz in clips:
        pcm = np.frombuffer(zlib.decompress(pz), dtype='<i2')
        tags = pi.tags_for('clean', ['r9-sep-light', 'sentence-stress', f'cond:{cond_of[cid]}',
                                     f'sentence:{sent}', f'voice:{voice}'])
        rows.append(_row(r, 'ko', text, None, mode, 'clean', speed, skind, tags, pcm,
                         {'sentence': sent, 'cond': cond_of[cid], 'syllables': int(syl),
                          'samples': int(len(pcm)), 'voice': voice}, rate=float(speed)))
        r += 1
    # mixtures + separated outputs
    mixes = conn.execute('SELECT mix_id, clip_id, interference, snr, mix_z FROM mixes ORDER BY mix_id').fetchall()
    outs = {}
    for mid, method, pz in conn.execute('SELECT mix_id, method, pcm_z FROM outputs'):
        outs[(mid, method)] = pz
    clip_by_id = {c[0]: c for c in clips}
    for mid, cid, kind, snr, mix_z in mixes:
        c = clip_by_id[cid]
        sent, text, voice, mode, speed, skind = c[1], c[2], c[3], c[4], c[5], c[6]
        mixp = np.frombuffer(zlib.decompress(mix_z), dtype='<i2')
        base_tags = ['r9-sep-light', 'sentence-stress', f'cond:{cond_of[cid]}', f'sentence:{sent}',
                     f'noise:{kind}', f'snr:{snr:g}dB']
        tags = pi.tags_for('noisy', base_tags)
        rows.append(_row(r, 'ko', text, None, mode, 'noisy', speed, skind, tags, mixp,
                         {'sentence': sent, 'cond': cond_of[cid], 'interference': kind,
                          'snr_db': snr, 'variant': 'mixture'}, rate=float(speed)))
        r += 1
        for method in ('A_hpss', 'B_fluxgate', 'C_combined'):
            pz = outs.get((mid, method))
            if pz is None:
                continue
            yp = np.frombuffer(zlib.decompress(pz), dtype='<i2')
            tg = pi.tags_for('noisy', base_tags + [f'sep:{method}', 'derived'])
            rows.append(_row(r, 'ko', text, None, mode, 'noisy', speed, skind, tg, yp,
                             {'sentence': sent, 'cond': cond_of[cid], 'interference': kind,
                              'snr_db': snr, 'variant': f'sep_{method}'}, rate=float(speed)))
            r += 1
    conn.close()
    return rows


def _labels():
    exp = pi.core.parse_exp_bin((pathlib.Path(str(EXP / 'rank15-expansion'))
                                 / 'rank15-observations-exp-v2.bin').read_bytes())
    obs2 = np.array(sorted(set(x['codepoint'] for x in exp['rows'])), dtype=np.int64)
    rng = np.random.default_rng(SEED)
    idx = rng.choice(len(obs2), size=M_PRIMARY + M_FAST, replace=False)
    return obs2[idx[:M_PRIMARY]], obs2[idx[M_PRIMARY:]]


def _syll_block(task):
    """process one (pos, cp, mode, rate) -> list of row dicts (without origin_row)."""
    pos, cp, mode, rate = task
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

    def add(noise, kind, snr, tags, pcm_out, variant, method=None):
        codes = _sketch(pcm_out)
        if not codes:
            return None
        blob = pi.core.pack_codes(codes)
        fsha = _sha(blob)
        extra = {'codepoint': int(cp), 'syllable': label, 'rate': rate,
                 'interference': kind, 'snr_db': snr, 'variant': variant}
        if method:
            extra['method'] = method
        return {'lang': 'ko', 'label': label, 'codepoint': int(cp), 'mode': mode_name,
                'noise': noise, 'speed': speed, 'stretch_kind': skind, 'tags': json.dumps(tags, ensure_ascii=False),
                'frames_blob': blob, 'code_count': len(codes), 'frames_sha256': fsha,
                'pcm_sha256': _sha(np.asarray(pcm_out, dtype='<i2').tobytes()),
                'rate_requested': float(speed), 'extra': json.dumps(extra, ensure_ascii=False)}

    # clean
    tags = pi.tags_for('clean', ['r9-sep-light', 'syllable-mix', 'clean-query'])
    out.append(add('clean', None, None, tags, pcm, 'clean'))
    for ki, kind in enumerate(IF.INTERFERENCES):
        for si, snr in enumerate(IF.SNRS):
            seed = SEED + pos * 1000 + ki * 100 + si * 10
            noise = IF.make_interference(kind, len(pcm), seed)
            mix, _, _ = IF.mix_snr(pcm, noise, snr)
            mixp = IF.to_pcm(mix)
            btags = ['r9-sep-light', 'syllable-mix', f'noise:{kind}', f'snr:{snr:g}dB']
            out.append(add('noisy', kind, snr, pi.tags_for('noisy', btags), mixp, 'mixture'))
            for method in ('A_hpss', 'B_fluxgate', 'C_combined'):
                y = IF.to_pcm(SEP.process_batch(mix.astype(np.float64), method))
                out.append(add('noisy', kind, snr,
                               pi.tags_for('noisy', btags + [f'sep:{method}', 'derived']),
                               y, f'sep_{method}', method))
    return [x for x in out if x is not None]


def rows_from_syllables():
    primary, fast = _labels()
    tasks = []
    for pos, cp in enumerate(primary):
        for mode in (0, 1):
            tasks.append((int(pos), int(cp), mode, 1))
    for i, cp in enumerate(fast):
        for mode in (0, 1):
            tasks.append((M_PRIMARY + i, int(cp), mode, 3))
    print('syllable blocks', len(tasks), flush=True)
    import multiprocessing as mp
    blocks = []
    t0 = time.time()
    with mp.Pool(4) as pool:
        for res in pool.imap_unordered(_syll_block, tasks):
            blocks.append(res)
    print('blocks done', len(blocks), round(time.time() - t0, 1), 's', flush=True)
    rows = []
    r = 0
    for res in blocks:
        for d in res:
            d['sha256'] = None
            d['origin'] = ORIGIN
            d['origin_row'] = r
            d['created_at'] = pi.now_utc()
            d['source'] = pi.SOURCE_WASM
            d['synth_ver'] = pi.SYNTH_WASM
            d['round'] = ROUND
            r += 1
            rows.append(d)
    return rows


def main():
    pi.init()
    t0 = time.time()
    rows_stress = rows_from_stress()
    print('stress rows', len(rows_stress), flush=True)
    for i, d in enumerate(rows_stress):
        d['sha256'] = pi.sha_key(d['lang'], d['label'], d['mode'], d['noise'], d['speed'],
                                 d['stretch_kind'], d['frames_sha256'], ORIGIN, d['origin_row'])
    rows_syll = rows_from_syllables()
    print('syllable rows', len(rows_syll), flush=True)
    for i, d in enumerate(rows_syll):
        d['sha256'] = pi.sha_key(d['lang'], d['label'], d['mode'], d['noise'], d['speed'],
                                 d['stretch_kind'], d['frames_sha256'], ORIGIN, d['origin_row'])
    rows = rows_stress + rows_syll
    conn = pi.connect()
    try:
        # unique origin_row across both sets
        ins, skip = pi.insert_rows(conn, rows)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('last_ingest_r9_sep_utc', pi.now_utc()))
        conn.commit()
    finally:
        conn.close()
    n_total = conn_total = None
    c = pi.connect()
    n_total = c.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    n_orig = c.execute('SELECT COUNT(*) FROM tokens WHERE origin=?', (ORIGIN,)).fetchone()[0]
    c.close()
    summary = {'origin': ORIGIN, 'round': ROUND, 'rows_built': len(rows), 'inserted': ins,
               'skipped_existing': skip, 'pool_total_rows': n_total, 'origin_rows': n_orig,
               'elapsed_s': round(time.time() - t0, 1)}
    print(json.dumps(summary, ensure_ascii=False))
    (HERE / 'pool-ingest-sep.json').write_text(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
