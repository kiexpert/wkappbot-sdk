#!/usr/bin/env python3
"""Shared Rank15 main pool DB (one SQLite file for ko / en-us and all rounds).

DB:  main_pool.sqlite next to this script (experiments/rank15-pool/main_pool.sqlite)
     PRAGMA journal_mode=WAL; PRAGMA busy_timeout=15000;   (parallel-safe)

Rules (user steering, 2026-12-28):
  * Never prune / cluster / select representatives below 1,000,000 rows.
    The only de-duplication is the sha256 idempotent key (UNIQUE).
  * Release originals (rank15-public-syllables-v2.bin, WK15OBS2) are read-only;
    only copies are inserted here.
  * Clean tokens: noise='clean' AND tags contains "무노이즈".
    Noisy tokens:  noise='noisy' AND tags contains "잡음포함"
                   (+ noise kind tag when known, e.g. "noise:white", "snr:10dB").

Columns (see SCHEMA.md):
  id, sha256 UNIQUE, lang, label, codepoint, mode, noise, speed, stretch_kind,
  source, synth_ver, round, tags(JSON), frames_blob(BLOB), created_at,
  origin, origin_row, code_count, frames_sha256, pcm_sha256, rate_requested,
  rate_observed, canonical_id, extra(JSON)

Subcommands: init | ingest-ko-r6 | stats.  No arguments -> usage.
"""
import argparse
import hashlib
import json
import os
import pathlib
import sqlite3
import struct
import sys
import time
from pool_candidate_contract import validate_row, UNMEASURED

HERE = pathlib.Path(__file__).resolve().parent
DB_PATH = HERE / 'main_pool.sqlite'
SDK = HERE.parents[1]  # repo root (this file is <repo>/experiments/rank15-pool)
ASSETS = SDK / 'android-appbot/app/src/main/assets/dictation-candidates'
R4 = SDK / 'experiments/rank15-expansion'
sys.path.insert(0, str(R4))

try:  # rank15_core tolerates a missing numpy; keep usage/stats working on a bare download
    import rank15_core as core  # noqa: E402
except ImportError:
    core = None

SYNTH_WASM = 'espeak-ng-wasm-1.52-dev (npm espeak-ng@1.0.2)'
SYNTH_NATIVE = 'espeak-ng-native-1.51'
SOURCE_WASM = 'espeak-wasm'
SOURCE_NATIVE = 'espeak-native'

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS tokens (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  sha256 TEXT NOT NULL UNIQUE,            -- idempotent key (see SCHEMA.md)
  lang TEXT NOT NULL,                     -- 'ko' | 'en-us'
  label TEXT NOT NULL,                    -- syllable / word text
  codepoint INTEGER,                      -- Unicode codepoint (ko syllables)
  mode TEXT NOT NULL,                     -- 'normal' | 'whisper'
  noise TEXT NOT NULL DEFAULT 'clean',    -- 'clean' | 'noisy' | review-only 'unknown'
  speed TEXT,                             -- '1','1.5','2','3','4' ...
  stretch_kind TEXT,                      -- 'atempo' | 'none' | 'warp:...' ...
  source TEXT,                            -- 'espeak-wasm' | 'espeak-native' ...
  synth_ver TEXT,                         -- generator version string
  round TEXT,                             -- 'r6' etc
  tags TEXT NOT NULL DEFAULT '[]',        -- JSON array (contains 무노이즈 / 잡음포함)
  frames_blob BLOB NOT NULL,              -- Rank15 raw bytes (u16le code sequence)
  created_at TEXT NOT NULL,               -- ISO-8601 UTC
  origin TEXT,                            -- WK15OBS2 | WK15OBS1 | WK15CAN2 | R6_VARWARP
  origin_row INTEGER,                     -- row ordinal inside origin
  code_count INTEGER,
  frames_sha256 TEXT,
  pcm_sha256 TEXT,
  rate_requested REAL,
  rate_observed REAL,
  canonical_id INTEGER,
  extra TEXT                              -- free JSON
);
CREATE INDEX IF NOT EXISTS idx_tokens_lang_round ON tokens(lang, round);
CREATE INDEX IF NOT EXISTS idx_tokens_label_mode ON tokens(lang, label, mode);
CREATE INDEX IF NOT EXISTS idx_tokens_noise ON tokens(noise);
CREATE INDEX IF NOT EXISTS idx_tokens_origin ON tokens(origin);
CREATE INDEX IF NOT EXISTS idx_tokens_mode ON tokens(lang, mode, noise);

CREATE TABLE IF NOT EXISTS pool_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
"""


def connect():
    conn = sqlite3.connect(str(DB_PATH), timeout=15.0)
    conn.execute('PRAGMA journal_mode=WAL')
    conn.execute('PRAGMA busy_timeout=15000')
    conn.execute('PRAGMA synchronous=NORMAL')
    return conn


def init():
    HERE.mkdir(parents=True, exist_ok=True)
    conn = connect()
    try:
        conn.executescript(SCHEMA_SQL)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('schema_version', 'rank15-pool-v1'))
        conn.execute("INSERT OR IGNORE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('created_at', time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())))
        conn.commit()
    finally:
        conn.close()
    print('init ok:', DB_PATH)


def now_utc():
    return time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())


def sha_key(lang, label, mode, noise, speed, stretch_kind, frames_sha, origin, origin_row):
    """Idempotent record key: content identity + origin + origin row."""
    parts = [str(x) for x in (lang, label, mode, noise, speed, stretch_kind,
                              frames_sha, origin, origin_row)]
    return hashlib.sha256('\x1f'.join(parts).encode('utf-8')).hexdigest()


def tags_for(noise='clean', extra_tags=(), noise_kind=None):
    tags = []
    if noise == 'clean':
        tags.append('무노이즈')
    elif noise == 'noisy':
        tags.append('잡음포함')
        if noise_kind:
            tags.append(f'noise:{noise_kind}')
    elif noise == 'unknown' and noise_kind is None:
        tags.append(UNMEASURED)
    else:
        raise ValueError('unsupported noise or noise kind')
    for t in extra_tags:
        if t and t not in tags:
            tags.append(t)
    return tags


def insert_rows(conn, rows):
    """rows: list of dicts with token columns. Returns (inserted, skipped)."""
    rows = list(rows)
    for r in rows:
        validate_row(r)
    cols = ['sha256', 'lang', 'label', 'codepoint', 'mode', 'noise', 'speed',
            'stretch_kind', 'source', 'synth_ver', 'round', 'tags', 'frames_blob',
            'created_at', 'origin', 'origin_row', 'code_count', 'frames_sha256',
            'pcm_sha256', 'rate_requested', 'rate_observed', 'canonical_id', 'extra']
    sql = ('INSERT OR IGNORE INTO tokens (' + ','.join(cols) + ') VALUES (' +
           ','.join('?' * len(cols)) + ')')
    before = conn.total_changes
    buf = []
    for r in rows:
        buf.append(tuple(r.get(c) for c in cols))
        if len(buf) >= 2000:
            conn.executemany(sql, buf)
            buf = []
    if buf:
        conn.executemany(sql, buf)
    conn.commit()
    inserted = conn.total_changes - before
    return inserted, len(rows) - inserted


# --- source readers -------------------------------------------------------
def read_can2():
    raw = (ASSETS / 'rank15-public-syllables-v2.bin').read_bytes()
    if core.sha256(raw) != core.CAN2_SHA:
        raise SystemExit('WK15CAN2 sha mismatch')
    return core.parse_can2(raw)


def read_obs1():
    raw = (ASSETS / 'rank15-observations-v1.bin').read_bytes()
    if core.sha256(raw) != core.OBS1_SHA:
        raise SystemExit('WK15OBS1 sha mismatch')
    return core.parse_obs1(raw)['rows']


def read_obs2():
    raw = (R4 / 'rank15-observations-exp-v2.bin').read_bytes()
    return core.parse_exp_bin(raw)['rows']


MODE_MAP = {0: 'normal', 1: 'whisper'}


def rows_from_can2():
    out = []
    for i, r in enumerate(read_can2()):
        blob = core.pack_codes(r['codes'])
        fsha = hashlib.sha256(blob).hexdigest()
        speed = r['rate']
        skind = 'atempo' if speed != '1' else 'none'
        mode = MODE_MAP[r['mode_index']]
        sha = sha_key('ko', r['spelling'], mode, 'clean', speed, skind, fsha, 'WK15CAN2', i)
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': r['spelling'], 'codepoint': r['codepoint'],
            'mode': mode, 'noise': 'clean', 'speed': speed, 'stretch_kind': skind,
            'source': SOURCE_NATIVE, 'synth_ver': SYNTH_NATIVE, 'round': 'r6',
            'tags': json.dumps(tags_for('clean', ['wk15can2', 'synthetic']), ensure_ascii=False),
            'frames_blob': blob, 'created_at': now_utc(),
            'origin': 'WK15CAN2', 'origin_row': i, 'code_count': len(r['codes']),
            'frames_sha256': fsha, 'pcm_sha256': None,
            'rate_requested': float(speed), 'rate_observed': None,
            'canonical_id': r['canonical_id'],
            'extra': json.dumps({'can2_source': r['source'], 'rate_index': r['rate_index']}),
        })
    return out


def rows_from_obs2():
    out = []
    for r in read_obs2():
        blob = core.pack_codes(r['codes'])
        fsha = hashlib.sha256(blob).hexdigest()
        speed = r['rate']
        skind = 'atempo' if speed != '1' else 'none'
        mode = MODE_MAP[r['mode_index']]
        sha = sha_key('ko', r['spelling'], mode, 'clean', speed, skind, fsha,
                      'WK15OBS2', r['ordinal'])
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': r['spelling'], 'codepoint': r['codepoint'],
            'mode': mode, 'noise': 'clean', 'speed': speed, 'stretch_kind': skind,
            'source': SOURCE_WASM, 'synth_ver': SYNTH_WASM, 'round': 'r6',
            'tags': json.dumps(tags_for('clean', ['wk15obs2', 'synthetic']), ensure_ascii=False),
            'frames_blob': blob, 'created_at': now_utc(),
            'origin': 'WK15OBS2', 'origin_row': r['ordinal'], 'code_count': len(r['codes']),
            'frames_sha256': fsha, 'pcm_sha256': r['pcm_sha256'],
            'rate_requested': r['requested_rate'], 'rate_observed': r['observed_rate'],
            'canonical_id': r['canonical_id'],
            'extra': json.dumps({'outcome': r['outcome'], 'object': r['object']}),
        })
    return out


def rows_from_obs1():
    out = []
    for r in read_obs1():
        blob = core.pack_codes(r['codes'])
        fsha = hashlib.sha256(blob).hexdigest()
        speed = f"{r['requested_rate']:g}"
        skind = 'atempo' if abs(r['requested_rate'] - 1.0) > 1e-9 else 'none'
        mode = MODE_MAP[r['mode_index']]
        sha = sha_key('ko', r['spelling'], mode, 'clean', speed, skind, fsha,
                      'WK15OBS1', r['ordinal'])
        out.append({
            'sha256': sha, 'lang': 'ko', 'label': r['spelling'], 'codepoint': r['codepoint'],
            'mode': mode, 'noise': 'clean', 'speed': speed,
            'stretch_kind': ('requested_rate' if skind == 'atempo' else 'none'),
            'source': SOURCE_WASM, 'synth_ver': SYNTH_WASM, 'round': 'r6',
            'tags': json.dumps(tags_for('clean', ['wk15obs1', 'synthetic']), ensure_ascii=False),
            'frames_blob': blob, 'created_at': now_utc(),
            'origin': 'WK15OBS1', 'origin_row': r['ordinal'], 'code_count': len(r['codes']),
            'frames_sha256': fsha, 'pcm_sha256': r['pcm_sha256'],
            'rate_requested': r['requested_rate'], 'rate_observed': r['observed_rate'],
            'canonical_id': r['canonical_id'],
            'extra': json.dumps({'role': r['role'], 'status': r['status'],
                                 'object': r['object'], 'source': r['source']}),
        })
    return out


def rows_from_varwarp():
    """Round-6 generated variable-rate stress queries (piecewise time warp of
    WK15OBS2 held-out rate-3x observations).  Deterministic (same as round 4)."""
    sys.path.insert(0, str(SDK / 'experiments' / 'rank15-round5'))
    import rank15_round5 as r5
    r4 = r5.r4
    stress = r4._build_var_state(str(SDK))
    out = []
    row = 0
    warps = {w['id']: w for w in r4.WARPS}
    wid_of_group = stress['groups']
    for mode in (0, 1):
        m = stress['modes'][mode]
        labels = m['labels']
        q_codes = m['q_codes']
        q_truth = m['q_truth']
        q_group = m['q_group']
        for i, codes in enumerate(q_codes):
            cp = int(labels[int(q_truth[i])])
            label = chr(cp)
            wid = wid_of_group[int(q_group[i])]
            w = warps[wid]
            blob = core.pack_codes([int(c) for c in codes])
            fsha = hashlib.sha256(blob).hexdigest()
            speed = '3'
            skind = f'warp:{wid}'
            mm = MODE_MAP[mode]
            sha = sha_key('ko', label, mm, 'clean', speed, skind, fsha, 'R6_VARWARP', row)
            out.append({
                'sha256': sha, 'lang': 'ko', 'label': label, 'codepoint': cp,
                'mode': mm, 'noise': 'clean', 'speed': speed, 'stretch_kind': skind,
                'source': SOURCE_WASM, 'synth_ver': SYNTH_WASM, 'round': 'r6',
                'tags': json.dumps(tags_for('clean', ['r6-varwarp', 'derived', wid]),
                                   ensure_ascii=False),
                'frames_blob': blob, 'created_at': now_utc(),
                'origin': 'R6_VARWARP', 'origin_row': row, 'code_count': len(codes),
                'frames_sha256': fsha, 'pcm_sha256': None,
                'rate_requested': 3.0, 'rate_observed': None, 'canonical_id': None,
                'extra': json.dumps({'warp_id': wid, 'bounds': w['bounds'],
                                     'shares': w['shares'], 'length_scale': 1.6,
                                     'source_rate': '3', 'source': 'WK15OBS2'}),
            })
            row += 1
    return out


def ingest_ko_r6():
    init()
    conn = connect()
    try:
        total = 0
        for name, fn in (('WK15CAN2', rows_from_can2), ('WK15OBS1', rows_from_obs1),
                         ('WK15OBS2', rows_from_obs2), ('R6_VARWARP', rows_from_varwarp)):
            t0 = time.time()
            rows = fn()
            ins, skip = insert_rows(conn, rows)
            total += ins
            print(f'{name}: rows {len(rows)} inserted {ins} skipped(existing) {skip} '
                  f'({time.time() - t0:.1f}s)', flush=True)
        conn.execute("INSERT OR REPLACE INTO pool_meta(key, value) VALUES (?, ?)",
                     ('last_ingest_ko_r6_utc', now_utc()))
        conn.commit()
        print('total inserted now:', total)
    finally:
        conn.close()


def stats():
    conn = connect()
    try:
        cur = conn.execute('SELECT COUNT(*), SUM(LENGTH(frames_blob)) FROM tokens')
        n, nbytes = cur.fetchone()
        print('rows', n, 'frames_blob bytes', nbytes)
        print('by lang/round:')
        for r in conn.execute('SELECT lang, round, COUNT(*) FROM tokens GROUP BY 1,2 ORDER BY 1,2'):
            print('  ', r)
        print('by origin:')
        for r in conn.execute('SELECT origin, COUNT(*) FROM tokens GROUP BY 1 ORDER BY 2 DESC'):
            print('  ', r)
        print('by noise/mode:')
        for r in conn.execute('SELECT noise, mode, COUNT(*) FROM tokens GROUP BY 1,2 ORDER BY 1,2'):
            print('  ', r)
        print('by noise tags check:')
        print('   clean w/o 무노이즈:', conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE noise='clean' AND tags NOT LIKE '%무노이즈%'").fetchone()[0])
        print('   noisy w/o 잡음포함:', conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE noise='noisy' AND tags NOT LIKE '%잡음포함%'").fetchone()[0])
        print('   unknown candidate count:', conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE noise='unknown'").fetchone()[0])
        print('polyglot check sample:')
        for r in conn.execute('SELECT label, mode, speed, stretch_kind, source, synth_ver, round, tags, code_count FROM tokens ORDER BY id LIMIT 3'):
            print('  ', r)
    finally:
        conn.close()


def main():
    if len(sys.argv) < 2 or sys.argv[1] not in ('init', 'ingest-ko-r6', 'stats'):
        print(__doc__)
        return 0
    cmd = sys.argv[1]
    if cmd == 'init':
        init()
    elif cmd == 'ingest-ko-r6':
        if core is None:
            print('error: experiments/rank15-expansion/rank15_core.py is required for ingest-ko-r6',
                  file=sys.stderr)
            return 1
        ingest_ko_r6()
    elif cmd == 'stats':
        stats()
    return 0


if __name__ == '__main__':
    sys.exit(main())
