"""Read-only partial-rank drop-Band0 projection audit; not an acoustic classifier.

Run: python3 audit.py --run /path/to/official/main_pool.sqlite
No arguments prints help. No DB writes or external dependencies.
"""
import argparse
import collections
from contextlib import closing
import hashlib
import itertools
from pathlib import Path
import sqlite3
import struct

EXPECTED = "f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc"

def sha_file(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1 << 20):
            h.update(chunk)
    return h.hexdigest()

def projection_lut():
    # Five strongest-to-weakest distinct 3-bit IDs, original values 0..7.
    # After dropping 0 retain original ordering. Four surviving IDs are
    # left-padded by zero (reserved here); fifth missing rank stays unknown.
    result = {}
    for ranks in itertools.permutations(range(8), 5):
        original = projected = 0
        for band in ranks:
            original = (original << 3) | band
            if band:
                projected = (projected << 3) | band
        result[original] = projected
    return result

def audit(path):
    before = sha_file(path)
    if before != EXPECTED:
        raise ValueError("Not the exact pinned official v1 pool")
    lut = projection_lut()
    multiplicities = collections.Counter(lut.values())
    print("alphabet", len(lut), len(multiplicities),
          "preimage_histogram", sorted(collections.Counter(multiplicities.values()).items()))
    groups = {}
    groups_lm = {}
    oldlabels = {}
    counts = collections.Counter()
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        for lang, mode, label, raw, digest in db.execute(
            "SELECT lang,mode,label,frames_blob,frames_sha256 FROM tokens"
        ):
            if hashlib.sha256(raw).hexdigest() != digest:
                raise ValueError("Raw digest mismatch")
            words = [x[0] for x in struct.iter_unpack("<H", raw)]
            counts["rows"] += 1
            counts["frames"] += len(words)
            projected = [lut[x] for x in words]
            counts["four_known"] += sum(x < 4096 for x in projected)
            counts["rows_with_four_known"] += any(x < 4096 for x in projected)
            key = struct.pack("<" + "H" * len(words), *projected)
            groups.setdefault(key, set()).add(raw)
            groups_lm.setdefault((lang, mode, key), set()).add(raw)
            oldlabels.setdefault((lang, mode, raw), set()).add(label)
        integrity = db.execute("PRAGMA integrity_check").fetchone()
    print("observations", dict(counts))
    print("raw_unique", len(set().union(*groups.values())),
          "projected_unique", len(groups),
          "merger_groups", sum(len(v) > 1 for v in groups.values()),
          "max_raw_per_projection", max(map(len, groups.values())))
    print("lang_mode_raw_groups", len(oldlabels),
          "lang_mode_projected_groups", len(groups_lm),
          "lang_mode_merger_groups", sum(len(v) > 1 for v in groups_lm.values()))
    new_groups = new_pairs = old_competitors = new_competitors = maxlabels = 0
    for (lang, mode, _), raws in groups_lm.items():
        labelsets = [oldlabels[(lang, mode, raw)] for raw in raws]
        labels = set().union(*labelsets)
        new_competitors += len(labels) > 1
        old_competitors += sum(len(s) > 1 for s in labelsets)
        maxlabels = max(maxlabels, len(labels))
        if len(raws) > 1:
            oldpairs = set().union(*[set(itertools.combinations(sorted(s), 2)) for s in labelsets])
            pairs = set(itertools.combinations(sorted(labels), 2)) - oldpairs
            new_groups += bool(pairs)
            new_pairs += len(pairs)
    print("competing_groups_old_new", old_competitors, new_competitors,
          "new_cross_raw_label_pair_groups", new_groups,
          "new_label_pair_incidences", new_pairs,
          "max_labels_old_new", max(map(len, oldlabels.values())), maxlabels)
    after = sha_file(path)
    if before != after or integrity != ("ok",):
        raise ValueError("Official pool changed or failed integrity check")
    print("immutable_source", after, "integrity", integrity[0])
    print("No classification or recognition-rate measurement; production_qualified=False")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path)
    args = parser.parse_args()
    if args.run is None:
        parser.print_help()
    else:
        audit(args.run.resolve(strict=True))
