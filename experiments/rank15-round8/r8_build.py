#!/usr/bin/env python3
"""Rank15 round-8 data build: large-pool base PCM (speed 160) and independent
realisation (gen2, eSpeak speed 120 / 200 wpm) for all 3,256 Korean labels
(619 WK15CAN2 public-bank labels + 2,637 WK15OBS2 labels).

The synthesis recipe is identical to WK15OBS2 / round-7 (eSpeak-NG WASM
1.52-dev via npm espeak-ng@1.0.2, 16 kHz mono s16le, 200 ms zero padding each
side).  For the normal mode this is deterministic and reproduces the WK15OBS2
rate-1 PCM bit-for-bit; whisper (`ko+whisper`) is non-deterministic in eSpeak
(clock-seeded breath noise), so a newly synthesised whisper take is an
independent realisation.

Subcommands (all resumable, --time-budget seconds per call):
  base-synth   speed 160, all 3,256 labels x 2 modes -> work/r8_base.sqlite
  gen2-synth   speeds 120, 200 (independent realisation) -> work/r8_gen2.sqlite
  verify       compare base normal PCM sha / codes against WK15OBS2 rate-1
  stats        print row counts
No arguments -> usage.  Original bins are only read (never written).
"""

# No-argument run: this script needs explicit sub-commands and local experiment helpers.
if __name__ == '__main__':
    import sys as _wk_sys
    if len(_wk_sys.argv) == 1:
        print(__file__, ': no arguments; see REPORT.md for the reproducible commands')
        raise SystemExit(0)
import argparse
import concurrent.futures as cf
import hashlib
import json
import multiprocessing as mp
import os
import pathlib
import sqlite3
import sys
import time
import zlib

HERE = pathlib.Path(__file__).resolve().parent  # <repo>/experiments
EXP = HERE.parent
WORK = HERE / 'work'
R7 = HERE.parent / 'rank15-round7'
R4 = pathlib.Path(str(EXP / 'rank15-expansion'))
SDK = pathlib.Path(str(EXP.parent))
sys.path.insert(0, str(R7))
sys.path.insert(0, str(R4))
import r7_build as B  # noqa: E402  (synth_pcm / atempo / core)
import rank15_core as core  # noqa: E402
import rank15_round2 as r2  # noqa: E402

VOICES = B.VOICES
BASE_DB = WORK / 'r8_base.sqlite'
GEN2_DB = WORK / 'r8_gen2.sqlite'
GEN2_SPEEDS = ('120', '200')


def sha256(b):
    return hashlib.sha256(b).hexdigest()


def all_labels():
    """Sorted codepoints: WK15CAN2 (619) + WK15OBS2 (2,637), 0 overlap."""
    raw = (SDK / r2.ASSET_REL).read_bytes()
    bank = core.parse_can2(raw)
    exp = core.parse_exp_bin(r2.EXP_BIN.read_bytes())['rows']
    can = {r['codepoint'] for r in bank}
    obs = {r['codepoint'] for r in exp}
    assert can.isdisjoint(obs), 'unexpected CAN2/OBS2 label overlap'
    return sorted(can | obs)


def db_base():
    WORK.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(str(BASE_DB), timeout=30)
    c.execute('PRAGMA journal_mode=WAL')
    c.execute('PRAGMA busy_timeout=15000')
    c.execute('''CREATE TABLE IF NOT EXISTS base(
        codepoint INTEGER NOT NULL, mode TEXT NOT NULL,
        speed INTEGER NOT NULL DEFAULT 160,
        samples INTEGER NOT NULL, pcm_sha256 TEXT NOT NULL, pcm_z BLOB NOT NULL,
        codes_blob BLOB NOT NULL, code_count INTEGER NOT NULL,
        frames_sha256 TEXT NOT NULL, created_at TEXT NOT NULL,
        PRIMARY KEY(codepoint, mode, speed)) WITHOUT ROWID''')
    c.commit()
    return c


def db_gen2():
    WORK.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(str(GEN2_DB), timeout=30)
    c.execute('PRAGMA journal_mode=WAL')
    c.execute('PRAGMA busy_timeout=15000')
    c.execute('''CREATE TABLE IF NOT EXISTS obs(
        codepoint INTEGER NOT NULL, mode TEXT NOT NULL, speed TEXT NOT NULL,
        wpm INTEGER NOT NULL, samples INTEGER NOT NULL,
        pcm_sha256 TEXT NOT NULL, pcm_z BLOB NOT NULL,
        codes_blob BLOB NOT NULL, code_count INTEGER NOT NULL,
        frames_sha256 TEXT NOT NULL, created_at TEXT NOT NULL,
        PRIMARY KEY(codepoint, mode, speed)) WITHOUT ROWID''')
    c.commit()
    return c


def synth_base_one(task):
    cp, mode = task
    try:
        raw = B.synth_pcm(VOICES[mode], chr(cp), '160', '50')
        if len(raw) < 100 or not any(raw):
            raise RuntimeError('empty/silent pcm')
        pcm = bytes(6400) + raw + bytes(6400)
        codes = core.sketch(pcm)
        if not codes:
            raise RuntimeError('no rank15 codes')
        blob = core.pack_codes(codes)
        return (cp, mode, 160, len(pcm) // 2, sha256(pcm), zlib.compress(pcm, 6),
                blob, len(codes), sha256(blob), None)
    except Exception as e:  # noqa: BLE001
        return cp, mode, None, None, None, None, None, None, None, f'{type(e).__name__}: {e}'


def synth_gen2_one(task):
    cp, mode, wpm = task
    try:
        raw = B.synth_pcm(VOICES[mode], chr(cp), str(wpm), '50')
        if len(raw) < 100 or not any(raw):
            raise RuntimeError('empty/silent pcm')
        pcm = bytes(6400) + raw + bytes(6400)
        codes = core.sketch(pcm)
        if not codes:
            raise RuntimeError('no rank15 codes')
        blob = core.pack_codes(codes)
        return (cp, mode, str(wpm), int(wpm), len(pcm) // 2, sha256(pcm),
                zlib.compress(pcm, 6), blob, len(codes), sha256(blob), None)
    except Exception as e:  # noqa: BLE001
        return cp, mode, str(wpm), int(wpm), None, None, None, None, None, None, f'{type(e).__name__}: {e}'


def run_pool(fn, tasks, db_exec, conn, time_budget, workers, label):
    t0 = time.time()
    ctx = mp.get_context('fork')
    errors = 0
    done = 0
    with cf.ProcessPoolExecutor(max_workers=workers, mp_context=ctx) as ex:
        for res in ex.map(fn, tasks, chunksize=1):
            err = res[-1]
            if err:
                errors += 1
                print('ERR', res[:-1], err, flush=True)
            else:
                db_exec(res[:-1])
            done += 1
            if done % 100 == 0:
                conn.commit()
                print(f'{label} progress {done}/{len(tasks)} errors={errors} '
                      f'elapsed={time.time() - t0:.0f}s', flush=True)
            if time.time() - t0 > time_budget:
                print(f'{label} time budget reached after {done}/{len(tasks)}; rerun to continue', flush=True)
                break
    conn.commit()
    return done, errors


def cmd_base_synth(a):
    labels = all_labels()
    c = db_base()
    done_set = {(r[0], r[1]) for r in c.execute('SELECT codepoint, mode FROM base WHERE speed=160')}
    tasks = [(cp, mode) for cp in labels for mode in ('normal', 'whisper') if (cp, mode) not in done_set]
    print(f'base: labels={len(labels)} tasks_total={len(labels) * 2} done={len(done_set)} pending={len(tasks)}', flush=True)
    if not tasks:
        print('BASE_SYNTH_COMPLETE')
        return

    def ex(rec):
        cp, mode, speed, samples, psha, pz, blob, cc, fsha = rec
        c.execute('INSERT OR REPLACE INTO base VALUES(?,?,?,?,?,?,?,?,?,?)',
                  (cp, mode, speed, samples, psha, pz, blob, cc, fsha,
                   time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())))

    run_pool(synth_base_one, tasks, ex, c, a.time_budget, a.workers, 'base')
    n = c.execute('SELECT COUNT(*) FROM base').fetchone()[0]
    print(f'BASE rows={n}/{len(labels) * 2}')
    if n < len(labels) * 2:
        print('BASE_SYNTH_INCOMPLETE rerun --base-synth to continue')
        sys.exit(3)
    print('BASE_SYNTH_COMPLETE')


def cmd_gen2_synth(a):
    labels = all_labels()
    c = db_gen2()
    done_set = {(r[0], r[1], r[2]) for r in c.execute('SELECT codepoint, mode, speed FROM obs')}
    tasks = [(cp, mode, wpm) for cp in labels for mode in ('normal', 'whisper')
             for wpm in GEN2_SPEEDS if (cp, mode, str(wpm)) not in done_set]
    print(f'gen2: labels={len(labels)} tasks_total={len(labels) * 2 * len(GEN2_SPEEDS)} '
          f'done={len(done_set)} pending={len(tasks)}', flush=True)
    if not tasks:
        print('GEN2_SYNTH_COMPLETE')
        return

    def ex(rec):
        cp, mode, speed, wpm, samples, psha, pz, blob, cc, fsha = rec
        c.execute('INSERT OR REPLACE INTO obs VALUES(?,?,?,?,?,?,?,?,?,?,?)',
                  (cp, mode, speed, wpm, samples, psha, pz, blob, cc, fsha,
                   time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())))

    run_pool(synth_gen2_one, tasks, ex, c, a.time_budget, a.workers, 'gen2')
    n = c.execute('SELECT COUNT(*) FROM obs').fetchone()[0]
    print(f'GEN2 rows={n}/{len(labels) * 2 * len(GEN2_SPEEDS)}')
    if n < len(labels) * 2 * len(GEN2_SPEEDS):
        print('GEN2_SYNTH_INCOMPLETE rerun --gen2-synth to continue')
        sys.exit(3)
    print('GEN2_SYNTH_COMPLETE')


def cmd_verify(a):
    """Compare re-synthesised base (160 wpm) against the pinned WK15OBS2 DB."""
    c = db_base()
    o = sqlite3.connect(str(R4 / 'rank15-observations-exp-v2.sqlite'))
    ref = {}
    for cp, mode, rate, psha, rsha, obj, cc in o.execute(
            "SELECT codepoint, mode, rate, pcm_sha256, rank15_sha256, object_index, "
            "length(rank15)/2 FROM observation WHERE rate='1'"):
        ref[(cp, mode, rate)] = (psha, rsha, cc)
    o.close()
    # OBS2 sqlite stores mode as 'normal'/'whisper_variant'
    mm = {'normal': 'normal', 'whisper_variant': 'whisper'}
    refn = {(cp, mm[m], '1'): v for (cp, m, r), v in ref.items() if r == '1'}
    tot = match_pcm = match_codes = 0
    bymode = {}
    for cp, mode, psha, fsha in c.execute('SELECT codepoint, mode, pcm_sha256, frames_sha256 FROM base'):
        key = (cp, mode, '1')
        if key not in refn:
            continue
        tot += 1
        rp, rfs, rcc = refn[key]
        bm = bymode.setdefault(mode, {'n': 0, 'pcm_match': 0, 'codes_match': 0})
        bm['n'] += 1
        if psha == rp:
            match_pcm += 1
            bm['pcm_match'] += 1
        if fsha == rfs:
            match_codes += 1
            bm['codes_match'] += 1
    out = {'obs2_rate1_rows': tot, 'pcm_sha_match': match_pcm, 'frames_sha_match': match_codes,
           'by_mode': bymode, 'note': 'normal expected deterministic match; whisper non-deterministic'}
    print(json.dumps(out, ensure_ascii=False, indent=1))


def cmd_stats(a):
    for nm, db, sql in (('base', db_base(), 'SELECT mode, COUNT(*), AVG(code_count), MIN(code_count), MAX(code_count) FROM base GROUP BY mode'),
                        ('gen2', db_gen2(), 'SELECT mode, speed, COUNT(*), AVG(code_count), MIN(code_count), MAX(code_count) FROM obs GROUP BY mode, speed')):
        print(nm, db.execute(sql).fetchall())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cmd', choices=['base-synth', 'gen2-synth', 'verify', 'stats'])
    ap.add_argument('--workers', type=int, default=4)
    ap.add_argument('--time-budget', type=int, default=240)
    a = ap.parse_args()
    if a.cmd == 'base-synth':
        cmd_base_synth(a)
    elif a.cmd == 'gen2-synth':
        cmd_gen2_synth(a)
    elif a.cmd == 'verify':
        cmd_verify(a)
    elif a.cmd == 'stats':
        cmd_stats(a)


if __name__ == '__main__':
    main()
