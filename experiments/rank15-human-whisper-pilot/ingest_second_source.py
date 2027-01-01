"""Second consented human whisper source, separate held-out speech."""
import argparse
import collections
import json
import math
from pathlib import Path
import sqlite3
import struct
import tempfile
from contextlib import closing

from ingest_candidate import (
    core, digest, encode, merge, require, read_pcm, RATES, CONFIGS, SCHEMA_SQL,
    sha_key, tags_for, POOL_SHA,
)

HERE = Path(__file__).resolve().parent
SOURCE = 'https://huggingface.co/datasets/danielrosehill/ASR-Eval-Bench'
REVISION = '3f37d946a6240b948c1861fc8766282bd2e98802'
ORIGIN = 'HUMAN_WHISPER_ASR_EVAL_3f37d946'
STAMP = '2026-12-31T18:45:00Z'


def candidate(meta, rate, pcm, start, end, configs):
    require(meta['split'] == 'train', 'held-out row cannot become a training candidate')
    i = meta['row']
    require(isinstance(i, int) and 0 <= i < 499 and rate in RATES and
            0 <= start < 10**9, 'invalid source row/rate/onset')
    lo = max(0, start - 320)
    if end - lo < 512:
        return None
    chunk = pcm[lo*2:end*2]
    codes = encode(chunk)
    if not core.valid_sequence(codes):
        return None
    blob = core.pack_codes(codes)
    h = digest(blob)
    stretch = 'none' if rate == '1' else 'atempo'
    origin_row = (i * 10 + RATES.index(rate)) * 10**9 + start
    tags = tags_for('unmeasured', [
        'human', 'source-described-whisper', 'unverified', 'candidate-only',
        'no-lexical-label', 'CC-BY-4.0', 'source-split:train', 'onset-window'])
    extra = dict(dataset=SOURCE, revision=REVISION, source_row=i,
                 source_clip=meta['id'], source_split='train', rate=rate,
                 onset_sample=start, window_start=lo, window_end=end,
                 configs=sorted(configs), label_status='unknown',
                 license='CC BY 4.0', attribution='Daniel Rosehill / ASR-Eval-Bench',
                 source_snr_db=meta.get('source_snr'),
                 noise_status='no augmentation; source SNR metadata not independently measured',
                 exact_syllable_alignment=False, hits=0)
    return dict(sha256=sha_key('en-us', 'unknown', 'whisper', 'unmeasured',
                               rate, stretch, h, ORIGIN, origin_row),
                lang='en-us', label='unknown', codepoint=None, mode='whisper',
                noise='unmeasured', speed=rate, stretch_kind=stretch,
                source='asr-eval-bench-human', synth_ver='none',
                round='human-whisper-second-source',
                tags=json.dumps(tags, ensure_ascii=False),
                frames_blob=blob, created_at=STAMP, origin=ORIGIN,
                origin_row=origin_row, code_count=len(codes), frames_sha256=h,
                pcm_sha256=digest(chunk), rate_requested=float(rate),
                rate_observed=None, canonical_id=None, extra=json.dumps(extra))


def collect(root, manifest):
    rows = []
    stats = collections.Counter()
    for meta in manifest:
        src = root/'audio'/meta['wav']
        require(digest(src.read_bytes()) == meta['sha256'], 'source WAV hash mismatch')
        norm = root/'normalized'/meta['wav']
        require(digest(norm.read_bytes()) == meta['normalized_sha256'],
                'normalized WAV hash mismatch')
        if meta['split'] == 'test':
            stats['reserved_test_clips'] += 1
            continue
        require(meta['split'] == 'train', 'unexpected source split')
        for rate in RATES:
            stem = Path(meta['wav']).stem + f'-{rate}x'
            wav = norm if rate == '1' else root/'runs'/f'{stem}.wav'
            pcm = read_pcm(wav)
            positions = collections.defaultdict(set)
            for cfg in CONFIGS:
                with (root/'runs'/f'{stem}-{cfg}.ndjson').open() as f:
                    for line in f:
                        r = json.loads(line)
                        if r['kind'] != 'syllable' or r['status'] != 'active':
                            continue
                        v = r['t0_ms']
                        if isinstance(v, (int,float)) and math.isfinite(v):
                            start = round(v*16)
                            if 0 <= start < len(pcm)//2:
                                positions[start].add(cfg)
            starts = sorted(positions)
            for i,start in enumerate(starts):
                end = min(start+6400, starts[i+1] if i+1<len(starts)
                          else len(pcm)//2, len(pcm)//2)
                row = candidate(meta, rate, pcm, start, end, positions[start])
                if row is not None:
                    rows.append(row);stats[rate]+=1
    require(len({r['sha256'] for r in rows}) == len(rows)>0, 'candidate keys invalid')
    return rows,stats


def selftest():
    pcm=struct.pack('<'+'h'*6400,*(int(12000*math.sin(i*.17)) for i in range(6400)))
    meta=dict(row=93,id='synthetic-selftest-only',split='train')
    a=candidate(meta,'1',pcm,320,4800,CONFIGS)
    b=candidate(meta,'1',pcm,2200,6000,CONFIGS)
    require(a is not None and b is not None and a['origin_row']!=b['origin_row'],
            'synthetic candidate identity')
    try:
        candidate(dict(meta,split='test'),'1',pcm,320,4800,CONFIGS)
    except ValueError:
        pass
    else:
        raise ValueError('held-out not excluded')
    with tempfile.TemporaryDirectory() as d:
        orig=Path(d)/'original.sqlite';dest=Path(d)/'candidate.sqlite'
        with closing(sqlite3.connect(orig)) as conn,conn:
            conn.executescript(SCHEMA_SQL)
        require(merge(orig,dest,[a,b],0)['new_rows']==2,'ingest count')
        require(merge(orig,dest,[b],0)['added_this_run']==0,'stable key')
    print('PASS: real Rank15 encoding, stable identity, duplicate protection, held-out exclusion')


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--ingest',action='store_true')
    p.add_argument('--self-test',action='store_true')
    p.add_argument('--work-dir',type=Path,default=Path('.'))
    p.add_argument('--base-pool',type=Path)
    p.add_argument('--output',type=Path)
    p.add_argument('--base-sha256')
    args=p.parse_args()
    if not args.ingest:
        selftest();return
    root=args.work_dir.resolve()
    orig=args.base_pool.resolve() if args.base_pool else root/'main_pool.sqlite'
    dest=args.output.resolve() if args.output else root/'main_pool-second-candidate.sqlite'
    wanted=args.base_sha256 or POOL_SHA
    require(digest(orig.read_bytes())==wanted,'base pool hash mismatch')
    manifest=json.loads((HERE/'second-source-manifest.json').read_text())
    require(len(manifest)==25 and sum(x['split']=='test' for x in manifest)==1,
            'pinned manifest mismatch')
    rows,stats=collect(root,manifest)
    with closing(sqlite3.connect(orig.resolve().as_uri()+'?mode=ro',uri=True)) as conn:
        count=conn.execute('SELECT count(*) FROM tokens').fetchone()[0]
    stats.update(merge(orig,dest,rows,count))
    require(digest(orig.read_bytes())==wanted,'base pool changed')
    print(json.dumps(stats,ensure_ascii=False))


if __name__=='__main__':
    main()
