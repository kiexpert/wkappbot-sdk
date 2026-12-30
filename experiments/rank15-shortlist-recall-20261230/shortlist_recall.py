#!/usr/bin/env python3
"""Research-only Rank15 2x stored-rate coarse shortlist benchmark."""
import argparse
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
import time

SEED = 20261230
QUERIES = 300
EXPECTED_SHA = "f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc"
ARMS = ((8, 24, 40), (8, 48, 96), (32, 24, 40), (32, 48, 96),
        (32, 96, 192), (32, 192, 384))
SOURCE = "a117ac7bb711774c9029f46337c991a802cace3e"


def file_hash(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        while block := f.read(1 << 20):
            h.update(block)
    return h.hexdigest()


def run(pool):
    import numpy as np

    sha = file_hash(pool)
    if sha != EXPECTED_SHA:
        raise ValueError("pool does not match the pinned 114575-row source")
    table = np.array([i.bit_count() for i in range(32768)], dtype=np.uint8)
    valid = np.array([len(set((i >> j) & 7 for j in range(0, 13, 3))) == 5
                      for i in range(32768)])

    def arr(raw):
        if len(raw) % 2:
            return None
        x = np.frombuffer(raw, dtype="<u2")
        return x if 1 <= len(x) <= 128 and (x < 32768).all() and valid[x].all() else None

    def sample(a, k):
        # Rounded equally spaced sample indices; NumPy rint uses ties-to-even.
        return a[np.rint(np.linspace(0, len(a) - 1, k)).astype(int)]

    result = {
        "schema": "rank15-rate2-shortlist-review-v1",
        "source_commit": SOURCE,
        "pool_sha256": sha,
        "seed_per_mode": SEED,
        "queries_per_mode": QUERIES,
        "namespace": "ko,clean,mode-separated,stored-rate-1-reference/stored-rate-2-query",
        "metric": "known-label inclusion among coarse candidates, overflow counted as miss",
        "provenance": "existing tagged pool; no human-accuracy or independent source-family claim",
        "numpy_version": np.__version__,
        "modes": {},
    }
    from contextlib import closing
    with closing(sqlite3.connect(pool.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as c:
        c.execute("PRAGMA temp_store=MEMORY")
        result["pool_rows"] = c.execute("SELECT count(*) FROM tokens").fetchone()[0]
        if result["pool_rows"] != 114575 or c.execute("PRAGMA integrity_check").fetchone() != ("ok",):
            raise ValueError("pool row count or integrity differs from pinned source")
        for mode in ("normal", "whisper"):
            data, query = {}, []
            rows = c.execute(
                "SELECT label,speed,frames_blob,frames_sha256 FROM tokens "
                "WHERE lang='ko' AND mode=? AND noise='clean' "
                "AND speed IN ('1','2') ORDER BY sha256", (mode,))
            for label, speed, raw, frames_hash in rows:
                a = arr(raw)
                if a is None:
                    continue
                if speed == "1":
                    data.setdefault(label, []).append((a, frames_hash))
                else:
                    query.append((label, a, frames_hash))
            labels = sorted(data)
            index = {label: i for i, label in enumerate(labels)}
            used = {sha for label in labels for _, sha in data[label]}
            query = [item for item in query if item[0] in index and item[2] not in used]
            if len(query) < QUERIES:
                raise ValueError("fewer than 300 eligible queries")
            rng = np.random.default_rng(SEED)
            queries = [query[i] for i in rng.choice(len(query), size=QUERIES, replace=False)]
            ids = np.array([index[label] for label in labels for _ in data[label]])
            metrics = {
                "labels": len(labels), "references": len(ids),
                "queries": len(queries), "eligible_queries": len(query), "arms": [],
            }
            for bits, k, cap in ARMS:
                gallery = np.stack([sample(a, bits) for label in labels for a, _ in data[label]])
                hits, overflow, nselected = 0, 0, []
                t = time.monotonic()
                for label, a, _ in queries:
                    scores = np.full(len(labels), 99999, dtype=np.int32)
                    # Sum per-position 15-bit XOR population count, min across same-label refs.
                    distances = table[np.bitwise_xor(gallery, sample(a, bits))].sum(axis=1)
                    np.minimum.at(scores, ids, distances.astype(np.int32))
                    cutoff = np.partition(scores, k - 1)[k - 1]
                    selected = scores <= cutoff  # retain all kth score ties
                    n = int(selected.sum())
                    nselected.append(n)
                    if n > cap:
                        overflow += 1
                    elif selected[index[label]]:
                        hits += 1
                metrics["arms"].append({
                    "bits": bits, "k": k, "cap": cap, "hits": hits,
                    "overflow": overflow, "recall": hits / len(queries),
                    "mean_selected_including_overflow": round(float(np.mean(nselected)), 2),
                    "host_coarse_elapsed_seconds": round(time.monotonic() - t, 3),
                })
            result["modes"][mode] = metrics
    if file_hash(pool) != sha:
        raise ValueError("pool changed during the read-only experiment")
    result["combined"] = []
    for n, (bits, k, cap) in enumerate(ARMS):
        hits = sum(result["modes"][m]["arms"][n]["hits"] for m in ("normal", "whisper"))
        overflow = sum(result["modes"][m]["arms"][n]["overflow"] for m in ("normal", "whisper"))
        result["combined"].append({"bits": bits, "k": k, "cap": cap, "hits": hits,
                                   "queries": 2 * QUERIES, "recall": hits / (2 * QUERIES),
                                   "overflow": overflow})
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--pool", type=Path, help="existing pinned public Rank15 SQLite pool (read-only)")
    if len(sys.argv) == 1:
        p.print_help()
        print("Help only; no experiment ran.")
        return 0
    args = p.parse_args()
    if args.pool is None:
        p.error("--pool is required for a real run")
    try:
        result = run(args.pool)
    except (OSError, ValueError, sqlite3.Error, ImportError) as e:
        print(f"Experiment did not complete: {e}", file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
