"""CC BY 4.0 human whisper acoustic observations; no inferred lexical answer."""
import argparse
from contextlib import closing
import collections
import hashlib
import json
import math
import pathlib
import shutil
import sqlite3
import struct
import sys
import tempfile
import wave

HERE = pathlib.Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent / name) for name in (
    'rank15-expansion', 'rank15-pool', 'pronunciation-rank15-subset')]
import rank15_core as core
from pool_ingest import SCHEMA_SQL, insert_rows, sha_key, tags_for

SOURCE = 'https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr'
REVISION = '1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
ORIGIN = 'HUMAN_WHISPER_HEYLEMON_1aa347ee'
POOL_SHA = 'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
RATES = ('1', '1.5', '2', '3')
CLIPS = (
    '040-slack-whisper',
    '041-slack-whisper',
    '042-slack-whisper',
    '043-slack-whisper',
    '046-slack-whisper',
    '055-google-docs-whisper',
    '058-google-docs-whisper',
    '063-google-docs-whisper',
    '070-notion-whisper',
    '071-notion-whisper',
    '072-notion-whisper',
    '073-notion-whisper',
    '075-notion-whisper',
    '108-claude-code-whisper',
    '115-cursor-whisper',
    '118-cursor-whisper',
)
CLIP_HASHES = (
    'ecc9fbfaf96599064308773375a38c653ce4a86f5891cfbad37a481c00d0dc68',
    'e31a462d6fe88b2efd5539596c2e153ee0c88ef5592ff7321ee00b34df8cdaec',
    '21c5c08682a3282651809e732624bbe2a87669432df7f2dbd446f47f28dcb030',
    '9b39abc5ad31a6c66ccaa53d8f6e9e43872309f948ddc8619b340826061c7bcc',
    '69cd6631684f51694e129cd5458326a8debe89ff5dad6c351d22178e9aaf3ddd',
    'a693eb259a67122c9f9bceeffd818db61cddf4b69eee46079df10d8070040275',
    'a790d651537ace31a00c4e2184d1fbfe273580aa38e7a8f264ece34352e0fe2d',
    '9bc97ae3971f311c86ea5533bf894cc79c247d52e61c8a2b38d1634cd8f41f62',
    'eafd6ae579d0ed6e3547fdbc6813eaaf227a4a82b151f9329c08170687604114',
    '32534cdc36810da9f577be70e7da16863011e0b230f35a979796665884906442',
    'bdfc406df069171ae9afe3677f35f50c5f151313be89291f2b22321fd4430bc0',
    '01a5257ed55ac92d6286814a17895f5762707f0dea4e41bb0baad8a41ecdd41e',
    'b2a9ce8340e810ecca527752a817f0b095c33ae75415088a6f17f9a806e4368a',
    'c990241e39a20499e129cd5aae973576a9c82956b392c2853fc504164547d2e8',
    '721e33e65c75a7dfe4756a0f1fb78949c3c6bf19698e198bb8bec96ed461b7bf',
    'b68bf95627894c7176ab95bb07914a649972444994d35b48687d88c86a1bdb7f',
)
CONFIGS = ('baseline_echo_off', 'lattice5_echo_on')
STAMP = '2026-12-31T16:15:00Z'
EXPANSION_STAMP = '2026-12-31T18:45:00Z'
PILOT_CLIPS = frozenset(('040-slack-whisper', '042-slack-whisper',
                         '070-notion-whisper', '071-notion-whisper'))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def encode(pcm):
    # The existing reference radix-2 implementation keeps the CI self-test
    # executable without NumPy; production pilot uses the existing NumPy port.
    if core.np is None:
        from rank15_subset import sketch
        return core.unpack_codes(sketch(pcm))
    return core.sketch(pcm)


def origin_row(clip, rate, start):
    """Fixed source clip number, rate ordinal, sample index; not filter order."""
    require(clip in CLIPS and rate in RATES, 'unknown pilot clip/rate')
    require(isinstance(start, int) and 0 <= start < 10**9, 'onset out of range')
    return (int(clip[:3]) * 10 + RATES.index(rate)) * 10**9 + start


def candidate(clip, rate, pcm, start, end, configs):
    lo = max(0, start - 320)
    if end - lo < 512:
        return None
    chunk = pcm[lo*2:end*2]
    codes = encode(chunk)
    if not core.valid_sequence(codes):
        return None
    blob = core.pack_codes(codes)
    frame_hash = digest(blob)
    stretch = 'none' if rate == '1' else 'atempo'
    row = origin_row(clip, rate, start)
    tags = tags_for('unmeasured', [
        'human', 'source-described-whisper', 'unverified', 'candidate-only',
        'no-lexical-label', 'CC-BY-4.0', 'same-speaker', 'onset-window'])
    extra = dict(dataset=SOURCE, revision=REVISION, clip=clip, rate=rate,
                 onset_sample=start, window_start=lo, window_end=end,
                 configs=sorted(configs), label_status='unknown',
                 license='CC BY 4.0',
                 attribution='Hey Lemon / Streaming Dictation ASR',
                 noise_status='no augmentation; natural noise unmeasured',
                 exact_syllable_alignment=False, hits=0)
    return dict(sha256=sha_key('en-us', 'unknown', 'whisper', 'unmeasured',
                               rate, stretch, frame_hash, ORIGIN, row),
                lang='en-us', label='unknown', codepoint=None, mode='whisper',
                noise='unmeasured', speed=rate, stretch_kind=stretch,
                source='hey-lemon-human', synth_ver='none',
                round='human-whisper-pilot', tags=json.dumps(tags, ensure_ascii=False),
                frames_blob=blob,
                created_at=STAMP if clip in PILOT_CLIPS else EXPANSION_STAMP,
                origin=ORIGIN, origin_row=row,
                code_count=len(codes), frames_sha256=frame_hash,
                pcm_sha256=digest(chunk), rate_requested=float(rate),
                rate_observed=None, canonical_id=None, extra=json.dumps(extra))


def read_pcm(path):
    with wave.open(str(path)) as w:
        require((w.getnchannels(), w.getsampwidth(), w.getframerate()) ==
                (1, 2, 16000), 'expected 16 kHz mono PCM16')
        return w.readframes(w.getnframes())


def collect(root):
    rows = []
    stats = collections.Counter()
    seen = set()
    for clip, expected in zip(CLIPS, CLIP_HASHES):
        original = root / 'audio' / f'{clip}.wav'
        require(digest(original.read_bytes()) == expected, 'source WAV hash mismatch')
        for rate in RATES:
            stem = f'{clip}-{rate}x'
            wav = original if rate == '1' else root / 'runs' / f'{stem}.wav'
            pcm = read_pcm(wav)
            positions = collections.defaultdict(set)
            for cfg in CONFIGS:
                with (root / 'runs' / f'{stem}-{cfg}.ndjson').open() as f:
                    for line in f:
                        r = json.loads(line)
                        if r['kind'] != 'syllable' or r['status'] != 'active':
                            continue
                        onset = r['t0_ms']
                        if not isinstance(onset, (int, float)) or not math.isfinite(onset):
                            continue
                        sample = round(onset * 16)
                        if 0 <= sample < len(pcm)//2:
                            positions[sample].add(cfg)
            starts = sorted(positions)
            for i, start in enumerate(starts):
                end = min(start + 6400, starts[i+1] if i+1 < len(starts)
                          else len(pcm)//2, len(pcm)//2)
                row = candidate(clip, rate, pcm, start, end, positions[start])
                if row is None:
                    stats['too_short_or_invalid'] += 1
                    continue
                # Content-identical same clip/rate windows are distinct
                # observations at distinct starts, not order-dependent dedup.
                if row['sha256'] in seen:
                    stats['duplicate_identity'] += 1
                    continue
                seen.add(row['sha256'])
                rows.append(row)
                stats[rate] += 1
    require(bool(rows), 'no acoustic candidate rows')
    return rows, stats


def merge(orig, dest, rows, expected_original):
    require(orig.resolve() != dest.resolve(), 'cannot edit original pool')
    if not dest.exists():
        shutil.copy2(orig, dest)
    with closing(sqlite3.connect(dest, uri=True)) as conn, conn:
        conn.execute('PRAGMA busy_timeout=15000')
        conn.execute('PRAGMA journal_mode=WAL')
        conn.execute('ATTACH DATABASE ? AS original', (orig.resolve().as_uri() + "?mode=ro",))
        old = conn.execute('SELECT count(*) FROM original.tokens').fetchone()[0]
        require(old == expected_original, 'unexpected original row count')
        require(conn.execute(
            "SELECT COUNT(*) FROM tokens WHERE origin=? AND noise<>?",
            (ORIGIN, 'unmeasured')).fetchone()[0] == 0,
            'old pilot artifact: use a fresh output copy')
        before = conn.execute('SELECT count(*) FROM tokens').fetchone()[0]
        added, _ = insert_rows(conn, rows)
        after = conn.execute('SELECT count(*) FROM tokens').fetchone()[0]
        require(after == before + added, 'insert count mismatch')
        again, _ = insert_rows(conn, rows)
        require(again == 0, 'repeat insert changed the pool')
        require(conn.execute('SELECT count(*) FROM tokens').fetchone()[0] == after,
                'repeat insert changed count')
        require(conn.execute('SELECT count(*) FROM (SELECT * FROM original.tokens '
                             'EXCEPT SELECT * FROM main.tokens)').fetchone()[0] == 0,
                'original token changed')
        require(conn.execute('SELECT count(*) FROM (SELECT * FROM original.pool_meta '
                             'EXCEPT SELECT * FROM main.pool_meta)').fetchone()[0] == 0,
                'original metadata changed')
        require(conn.execute('PRAGMA integrity_check').fetchone()[0] == 'ok',
                'SQLite integrity failure')
        return dict(original=old, new_rows=after-old, added_this_run=added,
                    final=after, code_positions=sum(r['code_count'] for r in rows),
                    verified_labels=0)


def selftest():
    # Synthetic waveform solely tests encoding and DB identity, not recognition.
    pcm = struct.pack('<' + 'h'*6400, *(int(12000*math.sin(i*0.17)) for i in range(6400)))
    clip = CLIPS[0]
    a = candidate(clip, '1', pcm, 320, 2240, CONFIGS)
    b = candidate(clip, '1', pcm, 2240, 5120, CONFIGS)
    require(a is not None and b is not None, 'synthetic acoustic candidate failed')
    require(a['origin_row'] != b['origin_row'] and a['sha256'] != b['sha256'],
            'distinct onset keys collided')
    require(a['noise'] == 'unmeasured' and '무노이즈' not in a['tags'] and
            '잡음포함' not in a['tags'] and 'noise:unmeasured' in a['tags'],
            'unmeasured mislabeled')
    # Keep strong references so GC cannot hide leaked database handles on
    # POSIX (Windows fails TemporaryDirectory cleanup if handles remain open).
    from unittest.mock import patch
    opened = []
    real_connect = sqlite3.connect

    def track(*args, **kwargs):
        conn = real_connect(*args, **kwargs)
        opened.append(conn)
        return conn

    with tempfile.TemporaryDirectory() as tmp, patch.object(sqlite3, 'connect', track):
        orig = pathlib.Path(tmp) / 'original.sqlite'
        dest = pathlib.Path(tmp) / 'candidate.sqlite'
        with closing(sqlite3.connect(orig)) as conn, conn:
            conn.executescript(SCHEMA_SQL)
        old_hash = digest(orig.read_bytes())
        require(merge(orig, dest, [a], 0)['new_rows'] == 1, 'single row self-test')
        require(merge(orig, dest, [a, b], 0)['new_rows'] == 2, 'second onset missing')
        require(merge(orig, dest, [b], 0)['added_this_run'] == 0,
                'dropping earlier onset duplicated later row')
        require(merge(orig, dest, [b, a], 0)['added_this_run'] == 0,
                'reordering duplicated rows')
        require(digest(orig.read_bytes()) == old_hash, 'original modified')
        try:
            merge(orig, dest, [a], 1)
        except ValueError as exc:
            require(str(exc) == 'unexpected original row count', 'wrong failure')
        else:
            raise ValueError('wrong original count unexpectedly accepted')
        require(len(opened) == 6, 'connection tracking incomplete')
        for db in opened:
            try:
                db.execute('SELECT 1')
            except sqlite3.ProgrammingError:
                pass
            else:
                raise ValueError('SQLite connection left open')
    print('PASS: actual Rank15 candidate, unmeasured noise, exact duplicate, '
          'removed earlier onset, reordered input, original unchanged, all connections closed')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--self-test', action='store_true')
    group.add_argument('--ingest', action='store_true')
    parser.add_argument('--work-dir', type=pathlib.Path, default=pathlib.Path('.'))
    parser.add_argument('--output', type=pathlib.Path)
    args = parser.parse_args()
    if not args.ingest:
        selftest()
        return
    root = args.work_dir.resolve()
    orig = root / 'main_pool.sqlite'
    require(digest(orig.read_bytes()) == POOL_SHA, 'original pool hash mismatch')
    rows, stats = collect(root)
    dest = args.output.resolve() if args.output else root / 'main_pool-candidate.sqlite'
    stats.update(merge(orig, dest, rows, 114575))
    require(digest(orig.read_bytes()) == POOL_SHA, 'original pool changed')
    print(json.dumps(stats, ensure_ascii=False))


if __name__ == '__main__':
    main()
