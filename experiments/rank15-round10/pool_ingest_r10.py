#!/usr/bin/env python3
"""Ingest round-10 samples into the shared Rank15 main pool DB.

Origin = R10_VAD_VOCODER, round = 'r10-vad-vocoder'.  All rows are NOISY
(noise='noisy', tags include "잡음포함" + "noise:<kind>" + "snr:<x>dB").

  * sentence stress set (135): noise-only interference clips (noise_z),
    135 VAD-gated noise-only clips, 135 VAD-gated mixtures
  * syllable test mixes (4,680 = 260 labels x 2 modes x 9): VAD-gated audio
    outputs (10 ms hop blocks zeroed by the VAD gate)  -> tags 'vad-gated', 'derived'
  * gate noise tokens (700): generated noise-only clips used by the axis-2
    3-class mode gate (3 interference kinds + white + pink, syllable-length set)

Idempotent: sha256 key includes origin + origin_row (INSERT OR IGNORE).
No pruning / representative selection / deletion.  Release originals untouched.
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
STRESS = str(EXP / 'speech-sep-light' / 'work' / 'stress.sqlite')
R8_BASE = str(EXP / 'rank15-round8' / 'work' / 'r8_base.sqlite')
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(POOL))
sys.path.insert(0, str(EXP / 'speech-sep-light'))
import pool_ingest as pi  # noqa: E402
import vad_gate as VG  # noqa: E402
import interference as IF  # noqa: E402
import axis2_gate as GATE  # noqa: E402

SEED = 20261228
ORIGIN = 'R10_VAD_VOCODER'
ROUND = 'r10-vad-vocoder'
M_PRIMARY, M_FAST = 200, 60
FFMPEG = '/usr/local/bin/ffmpeg'


def _sha(b):
    import hashlib
    return hashlib.sha256(b).hexdigest()


def _atempo3(pcm):
    raw = np.asarray(pcm, dtype='<i2').tobytes()
    out = subprocess.run([FFMPEG, '-nostdin', '-v', 'error', '-f', 's16le', '-ar', '16000',
                          '-ac', '1', '-i', 'pipe:0', '-af', 'atempo=2,atempo=1.5',
                          '-ar', '16000', '-ac', '1', '-c:a', 'pcm_s16le', '-f', 's16le',
                          'pipe:1'], input=raw, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, check=True).stdout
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
    fsha = _sha(blob)
    return {'lang': 'ko', 'label': label, 'codepoint': codepoint, 'mode': mode,
            'noise': noise, 'speed': speed, 'stretch_kind': skind,
            'tags': json.dumps(tags, ensure_ascii=False), 'frames_blob': blob,
            'code_count': len(codes), 'frames_sha256': fsha,
            'pcm_sha256': _sha(np.asarray(pcm_out, dtype='<i2').tobytes()),
            'rate_requested': rate, 'extra': json.dumps(extra, ensure_ascii=False)}


def rows_from_stress(model):
    conn = sqlite3.connect(STRESS)
    clips = {r[0]: r for r in conn.execute(
        'SELECT clip_id, sentence, text, voice, mode, speed, stretch_kind, pcm_z FROM clips')}
    mixes = conn.execute('SELECT mix_id, clip_id, interference, snr, mix_z, noise_z FROM mixes '
                         'ORDER BY mix_id').fetchall()
    meta = json.loads((pathlib.Path(STRESS).parent / 'stress_meta.json').read_text())
    cond_of = {int(k): v['cond'] for k, v in meta['clip_meta'].items()}
    conn.close()
    rows = []
    for mid, cid, kind, snr, mz, nz in mixes:
        c = clips[cid]
        sent, text, voice, mode, speed, skind = c[1], c[2], c[3], c[4], c[5], c[6]
        mixp = np.frombuffer(zlib.decompress(mz), dtype='<i2')
        noisep = np.frombuffer(zlib.decompress(nz), dtype='<i2')
        base_tags = ['r10-vad-vocoder', 'sentence-stress', f'cond:{cond_of[cid]}',
                     f'sentence:{sent}', f'noise:{kind}', f'snr:{snr:g}dB']
        # noise-only clip (unchanged)
        tg = pi.tags_for('noisy', base_tags + ['noise-only', 'derived'])
        r = _mkrow(text, None, mode, 'noisy', speed, skind, tg, noisep,
                   {'sentence': sent, 'cond': cond_of[cid], 'interference': kind,
                    'snr_db': snr, 'variant': 'noise_only', 'mix_id': int(mid)}, float(speed))
        if r: rows.append(r)
        # noise-only clip after VAD audio gate
        gn = VG.audio_gate(noisep, model)
        tg = pi.tags_for('noisy', base_tags + ['noise-only', 'derived', 'vad-gated',
                                               'vad:energy_spectral_logistic'])
        r = _mkrow(text, None, mode, 'noisy', speed, skind, tg, gn,
                   {'sentence': sent, 'cond': cond_of[cid], 'interference': kind,
                    'snr_db': snr, 'variant': 'noise_only_vad_gated', 'mix_id': int(mid)},
                   float(speed))
        if r: rows.append(r)
        # mixture after VAD audio gate
        gm = VG.audio_gate(mixp, model)
        tg = pi.tags_for('noisy', base_tags + ['derived', 'vad-gated', 'vad:energy_spectral_logistic'])
        r = _mkrow(text, None, mode, 'noisy', speed, skind, tg, gm,
                   {'sentence': sent, 'cond': cond_of[cid], 'interference': kind,
                    'snr_db': snr, 'variant': 'mixture_vad_gated', 'mix_id': int(mid)},
                   float(speed))
        if r: rows.append(r)
    return rows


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
            gp = VG.audio_gate(mixp, model)
            btags = ['r10-vad-vocoder', 'syllable-mix', f'noise:{kind}', f'snr:{snr:g}dB',
                     'derived', 'vad-gated', 'vad:energy_spectral_logistic']
            r = _mkrow(label, int(cp), mode_name, 'noisy', speed, skind,
                       pi.tags_for('noisy', btags), gp,
                       {'codepoint': int(cp), 'syllable': label, 'rate': rate,
                        'interference': kind, 'snr_db': snr, 'variant': 'mixture_vad_gated'},
                       float(speed))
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
        # ordered map -> deterministic row order -> deterministic origin_row / sha256
        for res in pool.map(_syll_block, tasks, chunksize=4):
            rows.extend(res)
    print('syllable rows', len(rows), round(time.time() - t0, 1), 's', flush=True)
    return rows


def rows_from_gate_noise():
    rows = []
    for i, (kind, pcm) in enumerate(GATE.gen_noise_clips()):
        tags = pi.tags_for('noisy', ['r10-vad-vocoder', 'gate-noise', 'noise-only', 'derived',
                                     f'noise:{kind}'])
        r = _mkrow(f'noise-{kind}', None, 'normal', 'noisy', '1', 'none', tags, pcm,
                   {'variant': 'gate_noise_token', 'kind': kind, 'index': int(i)}, 1.0)
        if r is not None:
            rows.append(r)
    return rows


def main():
    t0 = time.time()
    model = VG.load_model()
    pi.init()
    rows_stress = rows_from_stress(model)
    print('stress rows', len(rows_stress), flush=True)
    rows_syll = rows_from_syllables(model)
    rows_noise = rows_from_gate_noise()
    print('gate noise rows', len(rows_noise), flush=True)
    rows = rows_stress + rows_syll + rows_noise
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
                     ('last_ingest_r10_vad_vocoder_utc', pi.now_utc()))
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
               'tag_violations': viol, 'breakdown': {'stress': len(rows_stress),
                                                      'syllable_vad_gated': len(rows_syll),
                                                      'gate_noise': len(rows_noise)},
               'elapsed_s': round(time.time() - t0, 1)}
    print(json.dumps(summary, ensure_ascii=False))
    (HERE / 'pool-ingest-r10.json').write_text(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
