#!/usr/bin/env python3
"""Ingest rhythm-bezier-PLL experiment samples into the shared main pool DB.

Source:  experiments/rhythm-bezier-pll/work/rhythm_samples.sqlite
Target:  experiments/rank15-pool/main_pool.sqlite  (WAL, busy_timeout=15000)

Rules (SCHEMA.md / rank15-main-pool-spec.md):
  * clean  -> noise='clean'  and tags includes "무노이즈"
  * noisy  -> noise='noisy'  and tags includes "잡음포함" (+ noise kind / snr tags)
  * idempotent via the pool sha256 key (INSERT OR IGNORE); no pruning/deletion.
  * origin='RHYTHM_PLL', round='rr1'.
"""

# No-argument run: this script needs explicit sub-commands and local experiment helpers.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        print(__file__, ': no arguments; see REPORT.md for the reproducible commands')
        raise SystemExit(0)
import hashlib
import json
import pathlib
import sqlite3
import sys
import zlib

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
POOL = HERE.parent / 'rank15-pool'
R4 = HERE.parent / 'rank15-expansion'
sys.path.insert(0, str(POOL))
sys.path.insert(0, str(R4))
import pool_ingest as P      # noqa: E402
import rank15_core as core   # noqa: E402

ORIGIN = 'RHYTHM_PLL'
ROUND = 'rr1'
SYNTH = 'espeak-ng-wasm-1.52-dev (npm espeak-ng@1.0.2) + rhythm-bezier-pll rr1 (resample/noise mixes)'


def build_rows():
    c = sqlite3.connect(str(WORK / 'rhythm_samples.sqlite'))
    rows_db = c.execute('SELECT id, kind, label, codepoint, mode, noise, speed, stretch_kind, tags, '
                        'pcm_z, pcm_sha256, samples, extra FROM samples ORDER BY id').fetchall()
    c.close()
    out = []
    skipped = []
    for (sid, kind, label, cp, mode, noise, speed, skind, tags_json, pcm_z, psha, samples, extra_json) in rows_db:
        raw = zlib.decompress(pcm_z)
        if len(raw) % 2 or len(raw) < 640:  # core.sketch needs >= 512-sample window (1024 bytes)
            skipped.append((sid, kind, 'too_short'))
            continue
        try:
            codes = core.sketch(raw)
        except Exception as e:  # noqa: BLE001
            skipped.append((sid, kind, f'sketch_error:{e}'))
            continue
        if not codes:
            skipped.append((sid, kind, 'no_codes'))
            continue
        blob = core.pack_codes(codes)
        fsha = hashlib.sha256(blob).hexdigest()
        tags = json.loads(tags_json)
        # enforce the tag rule
        if noise == 'clean':
            tags = [t for t in tags if t != '잡음포함']
            if '무노이즈' not in tags:
                tags.insert(0, '무노이즈')
        else:
            tags = [t for t in tags if t != '무노이즈']
            if '잡음포함' not in tags:
                tags.insert(0, '잡음포함')
        # de-dup tags preserving order
        seen = set()
        tags = [t for t in tags if not (t in seen or seen.add(t))]
        sha = P.sha_key('ko', label, mode, noise, speed, skind, fsha, ORIGIN, sid)
        extra = json.loads(extra_json) if extra_json else {}
        extra.update({'kind': kind, 'samples': samples,
                      'pcm_sha256': psha, 'sample_db_id': sid})
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': label, 'codepoint': cp,
            'mode': mode, 'noise': noise, 'speed': speed, 'stretch_kind': skind,
            'source': 'espeak-wasm', 'synth_ver': SYNTH, 'round': ROUND,
            'tags': json.dumps(tags, ensure_ascii=False), 'frames_blob': blob,
            'created_at': P.now_utc(), 'origin': ORIGIN, 'origin_row': sid,
            'code_count': len(codes), 'frames_sha256': fsha, 'pcm_sha256': psha,
            'rate_requested': float(speed) if _is_float(speed) else None,
            'rate_observed': None, 'canonical_id': None,
            'extra': json.dumps(extra, ensure_ascii=False),
        })
    return out, skipped


def _is_float(s):
    try:
        float(s)
        return True
    except (TypeError, ValueError):
        return False


def stats(conn):
    total = conn.execute('SELECT COUNT(*) FROM tokens').fetchone()[0]
    by_group = [list(r) for r in conn.execute(
        'SELECT round, origin, lang, noise, COUNT(*) FROM tokens GROUP BY 1,2,3,4 ORDER BY 5 DESC')]
    return total, by_group


def main():
    P.init()
    conn = P.connect()
    try:
        before_total, before = stats(conn)
        rows, skipped = build_rows()
        ins, skip = P.insert_rows(conn, rows)
        after_total, after = stats(conn)
        conn.execute('INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)',
                     ('last_ingest_rhythm_pll_utc', P.now_utc()))
        conn.commit()
        origin_stats = [list(r) for r in conn.execute(
            "SELECT noise, COUNT(*) FROM tokens WHERE origin=? GROUP BY 1", (ORIGIN,))]
        tag_check = {
            'clean_without_munnoise': conn.execute(
                "SELECT COUNT(*) FROM tokens WHERE origin=? AND noise='clean' AND tags NOT LIKE '%무노이즈%'",
                (ORIGIN,)).fetchone()[0],
            'noisy_without_jabum': conn.execute(
                "SELECT COUNT(*) FROM tokens WHERE origin=? AND noise='noisy' AND tags NOT LIKE '%잡음포함%'",
                (ORIGIN,)).fetchone()[0],
        }
        print(f'rows={len(rows)} inserted={ins} skipped_existing={skip} skipped_invalid={len(skipped)}')
        print(f'total before={before_total} after={after_total}')
        print('origin RHYTHM_PLL by noise:', origin_stats, 'tag_check:', tag_check)
        rec = {'rows': len(rows), 'inserted': ins, 'skipped_existing': skip,
               'skipped_invalid': skipped[:20], 'total_before': before_total,
               'total_after': after_total, 'origin_by_noise': origin_stats,
               'tag_check': tag_check, 'by_group_after': after}
        (HERE / 'pool-ingest-rhythm.json').write_text(json.dumps(rec, ensure_ascii=False, indent=1),
                                                      encoding='utf-8')
    finally:
        conn.close()


if __name__ == '__main__':
    main()
