#!/usr/bin/env python3
"""Read-only audit of the existing pool; no network, writes or dependencies."""
import argparse
from contextlib import closing
import hashlib
import pathlib
import sqlite3
import struct

def sha(blob):
    return hashlib.sha256(blob).hexdigest()

def mask(blob):
    if len(blob) % 2:
        raise ValueError("odd u16le bytes")
    return bytes(v & (127 if i % 2 else 255) for i, v in enumerate(blob))

EXPECTED='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'

def file_sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()

def run(pool):
    if file_sha(pool)!=EXPECTED:
        raise ValueError('exact official v1 pool required')
    counts = dict(rows=0, raw_sha_matches=0, masked_sha_matches=0,
                  words=0, high_bit_words=0, odd_blob_rows=0)
    sample = None
    with closing(sqlite3.connect(pool.resolve().as_uri() + '?mode=ro&immutable=1', uri=True)) as db:
        if db.execute('pragma integrity_check').fetchone()!=('ok',):
            raise ValueError('pool integrity')
        for blob, digest in db.execute("SELECT frames_blob,frames_sha256 FROM tokens"):
            counts["rows"] += 1
            counts["raw_sha_matches"] += sha(blob) == digest
            if len(blob) % 2:
                counts["odd_blob_rows"] += 1
                continue
            counts["words"] += len(blob)//2
            counts["high_bit_words"] += sum(bool(b & 128) for b in blob[1::2])
            counts["masked_sha_matches"] += sha(mask(blob)) == digest
            if len(blob)>2 and sample is None:
                sample=(blob,digest)
    print(counts)
    if counts != dict(rows=114575, raw_sha_matches=114575, masked_sha_matches=114575,
                      words=4584789, high_bit_words=0, odd_blob_rows=0):
        raise RuntimeError("not the expected legacy pool")
    if sample is None:
        raise RuntimeError("no multi-frame fixture")
    raw,digest=sample
    mixed = bytes(v | (128 if i%4==3 else 0) for i,v in enumerate(raw))
    if sha(mixed)==digest or sha(mask(mixed))!=digest or mask(mixed)!=raw:
        raise RuntimeError("raw/canonical hash contract failed")
    words=struct.unpack("<"+"H"*(len(mixed)//2),mixed)
    def legacy_valid(v):
        return 0<=v<=32767 and len({(v>>s)&7 for s in range(0,15,3)})==5
    if not all(legacy_valid(v&32767) for v in words):
        raise RuntimeError("unexpected code fixture")
    if all(legacy_valid(v) for v in words):
        raise RuntimeError("legacy gate unexpectedly accepts flags")
    complement=bytes(v ^ (128 if i%2 else 0) for i,v in enumerate(mixed))
    if len({sha(raw),sha(mixed),sha(complement)})!=3 or mask(complement)!=raw:
        raise RuntimeError('distinct raw observations must share canonical signature')
    # This is a synthetic versioned flag fixture, never a classifier output.
    # Legacy bit clear has no class. Versioned measured flags may distinguish
    # hypothetical t0/non-t0; stable ordering cannot discard an observation.
    classified=[('legacy-unknown',raw),('synthetic-mixed',mixed),('synthetic-complement',complement)]
    score=lambda entry: (0, -sum((b&128)==0 for b in entry[1][1::2]) if entry[0]!='legacy-unknown' else 0, entry[0])
    if len(sorted(classified,key=score))!=3 or any(mask(b)!=raw for _,b in classified):
        raise RuntimeError('candidate preservation')
    if file_sha(pool)!=EXPECTED:
        raise RuntimeError('original pool changed')
    print("PASS mixed raw SHA differs / masked SHA matches / legacy code gate rejects flagged words; 3 raw observations retained, original SHA unchanged")

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pool", type=pathlib.Path,
                        help="existing original 114575-row pool, opened immutable read-only")
    args=parser.parse_args()
    if args.pool is None: parser.print_help()
    else: run(args.pool)
