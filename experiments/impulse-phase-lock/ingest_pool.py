#!/usr/bin/env python3
"""Ingest the Impulse-Phase-Lock benchmark panel PCMs into the shared Rank15 main pool DB.

Origin = IMPULSE_PHASE_LOCK, round = 'ipl-1'.  Idempotent: sha256 key includes origin +
origin_row (INSERT OR IGNORE).  No pruning / representative selection (pool < 1,000,000 rows).
Tag rule: clean -> noise='clean' + '무노이즈'; noisy -> noise='noisy' + '잡음포함' +
'noise:<kind>' + 'snr:<x>dB'.

Rows (from work/panel.sqlite, built by run_bench.py):
  * interference-only clips     : noisy, noise-only (beat 135bpm / tap_irregular / impulse / wind_gust)
  * synth sentence clean/mixes  : eSpeak-WASM sentences (4) + 4 kinds x 3 SNR mixes
  * FLEURS ko_kr clean/mixes    : CC-BY-4.0 real human speech (20 clips) + mixes
  * plosive/non-plosive syllables: r8_base eSpeak syllables (normal/whisper), clean
"""
# No-argument run: skip cleanly when local (unpublished) inputs or packages are missing.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        import importlib.util as _wk_util
        import pathlib as _wk_path
        _wk_exp = _wk_path.Path(__file__).resolve().parents[1]
        _wk_missing = [m for m in ['numpy'] if _wk_util.find_spec(m) is None]
        _wk_missing += [f for f in ['rank15-pool/pool_ingest.py',
                                    'impulse-phase-lock/work/panel.sqlite']
                        if not (_wk_exp / f).exists()]
        if _wk_missing:
            print(__file__, ': no-argument run skipped, missing:', ', '.join(_wk_missing))
            raise SystemExit(0)

import hashlib
import json
import pathlib
import sqlite3
import sys
import time
import zlib

import numpy as np

HERE = pathlib.Path(__file__).resolve().parent
POOL = HERE.parent / 'rank15-pool'
sys.path.insert(0, str(POOL))
import pool_ingest as pi  # noqa: E402

ORIGIN = 'IMPULSE_PHASE_LOCK'
ROUND = 'ipl-1'
KIND_TAG = {'beat': 'percussive_135bpm', 'tap_irregular': 'tap_irregular',
            'impulse': 'impulse', 'wind_gust': 'wind_gust'}


def _sha(b):
    return hashlib.sha256(b).hexdigest()


def main():
    pi.init()
    conn_panel = sqlite3.connect(str(HERE / 'work' / 'panel.sqlite'))
    rows = []
    r = 0
    skipped_empty = 0
    for gname, split, tag, meta_s, pcm_z in conn_panel.execute(
            'SELECT group_name, split, tag, meta, pcm_z FROM items ORDER BY item_id'):
        meta = json.loads(meta_s)
        pcm = np.frombuffer(zlib.decompress(pcm_z), dtype='<i2')
        codes = pi.core.sketch(np.asarray(pcm, dtype='<i2').tobytes())
        if not codes:
            skipped_empty += 1
            continue
        blob = pi.core.pack_codes(codes)
        fsha = _sha(blob)
        noise, kind, snr, label, mode, cp, source = 'clean', None, None, tag, 'normal', None, pi.SOURCE_WASM
        synth_ver = pi.SYNTH_WASM
        speed, stretch = '1', 'none'
        extra = {'split': split, 'bench': 'impulse-phase-lock', 'group': gname}
        extra.update(meta or {})
        if gname == 'interference':
            noise = 'noisy'
            kind = KIND_TAG.get(meta.get('kind'), meta.get('kind'))
            label = f"interference:{kind}:seed{meta.get('seed')}"
            source = 'synthetic'
            extra['variant'] = 'interference-only'
        elif gname in ('synth_clean', 'synth_mix'):
            mode = 'whisper' if meta.get('key', '').endswith('|whisper') else 'normal'
            label = meta.get('label') or meta.get('key', '').split('|')[0]
            if gname == 'synth_mix':
                noise = 'noisy'
                kind = KIND_TAG.get(meta.get('kind'), meta.get('kind'))
                snr = meta.get('snr')
                extra['variant'] = 'mixture'
        elif gname in ('real_clean', 'real_mix'):
            label = tag
            source = 'fleurs-ko_kr'
            synth_ver = 'google/fleurs ko_kr dev (CC-BY-4.0)'
            mode = 'normal'
            if gname == 'real_mix':
                noise = 'noisy'
                kind = KIND_TAG.get(meta.get('kind'), meta.get('kind'))
                snr = meta.get('snr')
                extra['variant'] = 'mixture'
                extra.pop('key', None)
        elif gname.startswith('plosive_'):
            cp = int(meta['cp'])
            label = chr(cp)
            mode = meta['mode']
            extra['initial_group'] = meta.get('group')
        else:
            raise ValueError(gname)
        extra_tags = ['impulse-phase-lock', 'ipl-bench', f'split:{split}', f'group:{gname}']
        if snr is not None:
            extra_tags.append(f'snr:{snr:g}dB')
        tags = pi.tags_for(noise, extra_tags, noise_kind=kind)
        sha = pi.sha_key('ko', label, mode, noise, speed, stretch, fsha, ORIGIN, r)
        rows.append({
            'sha256': sha, 'lang': 'ko', 'label': label, 'codepoint': cp, 'mode': mode,
            'noise': noise, 'speed': speed, 'stretch_kind': stretch, 'source': source,
            'synth_ver': synth_ver, 'round': ROUND, 'tags': json.dumps(tags, ensure_ascii=False),
            'frames_blob': blob, 'created_at': pi.now_utc(), 'origin': ORIGIN, 'origin_row': r,
            'code_count': len(codes), 'frames_sha256': fsha,
            'pcm_sha256': _sha(np.asarray(pcm, dtype='<i2').tobytes()),
            'rate_requested': None, 'rate_observed': None, 'canonical_id': None,
            'extra': json.dumps(extra, ensure_ascii=False),
        })
        r += 1
    conn_panel.close()
    conn = pi.connect()
    try:
        ins, skip = pi.insert_rows(conn, rows)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('last_ingest_impulse_phase_lock_utc', pi.now_utc()))
        conn.commit()
        n_total = conn.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
        n_orig = conn.execute('SELECT COUNT(*) FROM tokens WHERE origin=?', (ORIGIN,)).fetchone()[0]
        bad_clean = conn.execute("SELECT COUNT(*) FROM tokens WHERE origin=? AND noise='clean' "
                                 "AND tags NOT LIKE '%무노이즈%'", (ORIGIN,)).fetchone()[0]
        bad_noisy = conn.execute("SELECT COUNT(*) FROM tokens WHERE origin=? AND noise='noisy' "
                                 "AND tags NOT LIKE '%잡음포함%'", (ORIGIN,)).fetchone()[0]
    finally:
        conn.close()
    summary = {'origin': ORIGIN, 'round': ROUND, 'rows_built': len(rows), 'inserted': ins,
               'skipped_existing': skip, 'skipped_empty_sketch': skipped_empty,
               'pool_total_rows': n_total, 'origin_rows': n_orig,
               'clean_without_munnoise': bad_clean, 'noisy_without_jabum': bad_noisy}
    print(json.dumps(summary, ensure_ascii=False))
    (HERE / 'pool-ingest-impulse.json').write_text(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
