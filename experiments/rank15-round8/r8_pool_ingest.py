#!/usr/bin/env python3
"""Ingest round-8 generated clean samples into the shared main pool DB.

  A) work/r8_base.sqlite  (base speed-160 wpm synthesis, 3,256 labels x 2 modes = 6,512)
  B) work/r8_gen2.sqlite  (gen2 independent realisations, speed 120/200 wpm,
                           3,256 labels x 2 modes x 2 speeds = 13,024)

All clean synthetic eSpeak-WASM data: noise='clean', tags include "무노이즈",
round='r8-f3scale', origin='R8_F3SCALE'.  Idempotent via the pool sha256 key
(INSERT OR IGNORE).  No pruning / deletion (pool < 1,000,000 rows).
"""

# Writes to the shared pool database only with an explicit --ingest.
if __name__ == '__main__':
    import sys as _wk_sys
    if '--ingest' not in _wk_sys.argv[1:]:
        print('usage: python3 r8_pool_ingest.py --ingest  (nothing is written without --ingest)')
        raise SystemExit(0)
import json
import pathlib
import sqlite3
import sys

HERE = pathlib.Path(__file__).resolve().parent
WORK = HERE / 'work'
POOL = HERE.parent / 'rank15-pool'
sys.path.insert(0, str(POOL))
import pool_ingest as P  # noqa: E402

ORIGIN = 'R8_F3SCALE'
ROUND = 'r8-f3scale'
SYNTH = 'espeak-ng-wasm-1.52-dev (npm espeak-ng@1.0.2)'
SOURCE = 'espeak-wasm'


def build_rows():
    out = []
    idx = 0
    c = sqlite3.connect(str(WORK / 'r8_base.sqlite'))
    for cp, mode, wpm, samples, psha, blob, cc, fsha in c.execute(
            'SELECT codepoint, mode, speed, samples, pcm_sha256, codes_blob, code_count, '
            'frames_sha256 FROM base ORDER BY codepoint, mode'):
        label = chr(cp)
        sha = P.sha_key('ko', label, mode, 'clean', '1', 'none', fsha, ORIGIN, idx)
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': label, 'codepoint': cp, 'mode': mode,
            'noise': 'clean', 'speed': '1', 'stretch_kind': 'none', 'source': SOURCE,
            'synth_ver': SYNTH, 'round': ROUND,
            'tags': json.dumps(P.tags_for('clean', ['r8-f3scale', 'synthetic',
                                                     'f3-spectrum-scale', 'base-s160']),
                               ensure_ascii=False),
            'frames_blob': blob, 'created_at': P.now_utc(), 'origin': ORIGIN, 'origin_row': idx,
            'code_count': cc, 'frames_sha256': fsha, 'pcm_sha256': psha,
            'rate_requested': 1.0, 'rate_observed': None, 'canonical_id': None,
            'extra': json.dumps({'set': 'round-8 large pool (619 CAN2 + 2,637 OBS2 labels)',
                                 'wpm': wpm, 'samples': samples,
                                 'pcm_stored_in': 'experiments/rank15-round8/work/r8_base.sqlite',
                                 'tag_note': 'base speed-160 synthesis for F3 gallery features'}),
        })
        idx += 1
    c.close()
    c = sqlite3.connect(str(WORK / 'r8_gen2.sqlite'))
    for cp, mode, speed, wpm, samples, psha, blob, cc, fsha in c.execute(
            'SELECT codepoint, mode, speed, wpm, samples, pcm_sha256, codes_blob, code_count, '
            'frames_sha256 FROM obs ORDER BY codepoint, mode, speed'):
        label = chr(cp)
        sha = P.sha_key('ko', label, mode, 'clean', f'wpm{speed}', 'none', fsha, ORIGIN, idx)
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': label, 'codepoint': cp, 'mode': mode,
            'noise': 'clean', 'speed': f'wpm{speed}', 'stretch_kind': 'none', 'source': SOURCE,
            'synth_ver': SYNTH, 'round': ROUND,
            'tags': json.dumps(P.tags_for('clean', ['r8-f3scale', 'synthetic',
                                                     'f3-spectrum-scale', 'gen2-independent',
                                                     f'wpm:{speed}']), ensure_ascii=False),
            'frames_blob': blob, 'created_at': P.now_utc(), 'origin': ORIGIN, 'origin_row': idx,
            'code_count': cc, 'frames_sha256': fsha, 'pcm_sha256': psha,
            'rate_requested': float(wpm), 'rate_observed': None, 'canonical_id': None,
            'extra': json.dumps({'set': 'round-8 gen2 independent realisation',
                                 'wpm': wpm, 'samples': samples,
                                 'pcm_stored_in': 'experiments/rank15-round8/work/r8_gen2.sqlite',
                                 'tag_note': 'gen2 speed 120/200 wpm independent synthesis'}),
        })
        idx += 1
    c.close()
    return out


def stats(conn):
    rows = conn.execute('SELECT round, origin, lang, noise, COUNT(*) FROM tokens GROUP BY 1,2,3,4 '
                        'ORDER BY 5 DESC').fetchall()
    total = conn.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    return total, [list(r) for r in rows]


def main():
    P.init()
    conn = P.connect()
    try:
        before_total, before = stats(conn)
        rows = build_rows()
        ins, skip = P.insert_rows(conn, rows)
        after_total, after = stats(conn)
        conn.execute('INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)',
                     ('last_ingest_r8_f3scale_utc', P.now_utc()))
        conn.commit()
        bad_clean = conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE noise='clean' AND tags NOT LIKE '%무노이즈%'").fetchone()[0]
        bad_noisy = conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE noise='noisy' AND tags NOT LIKE '%잡음포함%'").fetchone()[0]
        print(f'rows={len(rows)} inserted={ins} skipped_existing={skip}')
        print(f'total before={before_total} after={after_total} tag_violations clean={bad_clean} noisy={bad_noisy}')
        for r in after:
            print('  ', r)
        rec = {'rows': len(rows), 'inserted': ins, 'skipped': skip, 'total_before': before_total,
               'total_after': after_total, 'by_group_after': after,
               'tag_violations': {'clean_missing': int(bad_clean), 'noisy_missing': int(bad_noisy)}}
        (HERE / 'r8-pool-ingest.json').write_text(json.dumps(rec, ensure_ascii=False, indent=1))
    finally:
        conn.close()


if __name__ == '__main__':
    main()
