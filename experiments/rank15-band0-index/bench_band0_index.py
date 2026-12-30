#!/usr/bin/env python3
"""Host measurement for the Rank15 Band-0 derived index (B2_drop7_rank).

Explicit arguments only (never automatic):

    python bench_band0_index.py --pool main_pool.sqlite --out bench_results.json

What it measures on a disposable temp copy of main_pool.sqlite (the source is
opened read-only via the SQLite backup API; no binary DB is written to the repo):

  1. storage cost of `frames_no_band0` + ko/whisper partial index (VACUUM bytes)
  2. build timing (column fill, index create) and quick_check / sha verification
  3. p50/p95 lookup latency of the derived partial index vs a frames_blob scan
  4. opt-in B2_drop7_rank vs original 8-band search on a deterministic query
     sample (whisper->voiced cross, voiced->voiced gen2) with tie/collision stats

No arguments: prints usage and exits 0 (CI Script Self-Test safe).
Standard library only (no numpy).
"""
from __future__ import annotations

import argparse
import json
import os
import platform
import sqlite3
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import band0_index as b0  # noqa: E402

USAGE = """usage: bench_band0_index.py --pool <main_pool.sqlite> --out <bench_results.json>
                                [--queries 300] [--recall-queries 300] [--skip-recall]
                                [--tmp-dir <scratch dir>]

  --pool            main_pool.sqlite (opened read-only, copied to a temp dir)
  --out             output JSON path (e.g. bench_results_host_20261230.json)
  --queries         lookup latency query count (default 300)
  --recall-queries  deterministic query sample for recall (default 300; 0 = all)
  --skip-recall     skip the search recall section
  --tmp-dir         scratch directory for the disposable pool copy (default: system temp)
"""


def _pct(values, pct):
    if not values:
        return 0.0
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return ordered[k]


def _stats(times_ms):
    return {
        "n": len(times_ms),
        "p50_ms": round(_pct(times_ms, 50), 4),
        "p95_ms": round(_pct(times_ms, 95), 4),
        "max_ms": round(max(times_ms), 4) if times_ms else 0.0,
    }


def _copy_ro_backup(src_path: str, dst_path: str) -> None:
    uri = "file:%s?mode=ro" % src_path.replace("?", "%3f").replace("#", "%23")
    src = sqlite3.connect(uri, uri=True, timeout=15)
    try:
        dst = sqlite3.connect(dst_path)
        try:
            src.backup(dst)
            dst.commit()
        finally:
            dst.close()
    finally:
        src.close()


def _db_bytes(path: str) -> int:
    total = os.path.getsize(path)
    for suffix in ("-wal", "-shm"):
        if os.path.exists(path + suffix):
            total += os.path.getsize(path + suffix)
    return total


def _load_tokens(conn, where_sql: str) -> dict[str, list[int]]:
    out: dict[str, list[int]] = {}
    for label, blob in conn.execute(
            "SELECT label, frames_blob FROM tokens WHERE " + where_sql + " ORDER BY label, id"):
        if label not in out:
            out[label] = b0.unpack_codes(blob)
    return out


def _sample(items, want: int):
    ordered = sorted(items)
    if want <= 0 or want >= len(ordered):
        return ordered
    step = max(1, len(ordered) // want)
    return ordered[::step][:want]


def _eval_queries(search, query_map, labels, drop_band0: bool) -> dict:
    n = len(labels)
    overflow = 0
    top1 = top5 = tied_correct = top_tied = min_zero = 0
    ok = 0
    for label in labels:
        res = search.query(query_map[label], drop_band0=drop_band0)
        if res["status"] == "SHORTLIST_OVERFLOW":
            overflow += 1
            continue
        if res["status"] != "CANDIDATE_ONLY":
            continue
        ok += 1
        cands = res["candidates"]
        if cands[0]["label"] == label:
            top1 += 1
        if label in res["top1_labels"]:
            tied_correct += 1
        if any(c["label"] == label for c in cands):
            top5 += 1
        if res["top_tied"]:
            top_tied += 1
        if cands[0]["distance"] == 0:
            min_zero += 1
    denom = ok if ok else 1
    return {
        "n": n,
        "overflow": overflow,
        "overflow_rate": round(overflow / n, 4) if n else 0.0,
        "top1_recall": round(top1 / denom, 4),
        "top1_tied_correct": round(tied_correct / denom, 4),
        "top5_recall": round(top5 / denom, 4),
        "top1_tie_rate": round(top_tied / denom, 4),
        "min_distance_zero_rate": round(min_zero / denom, 4),
    }


def run_benchmark(pool: str, queries: int = 300, recall_queries: int = 300,
                  skip_recall: bool = False, tmp_dir: str | None = None) -> dict:
    report: dict = {
        "pool": os.path.basename(pool),
        "host": {
            "platform": platform.platform(),
            "python": platform.python_version(),
            "sqlite": sqlite3.sqlite_version,
            "scope": "host Linux workstation, warm cache - not a phone measurement",
            "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        },
    }
    with tempfile.TemporaryDirectory(prefix="band0-bench-", dir=tmp_dir) as tmp:
        tmp_db = os.path.join(tmp, "pool_copy.sqlite")
        t0 = time.perf_counter()
        _copy_ro_backup(pool, tmp_db)
        report["copy_s"] = round(time.perf_counter() - t0, 3)

        conn = sqlite3.connect(tmp_db, timeout=30)
        conn.execute("PRAGMA busy_timeout=30000")
        try:
            conn.execute("PRAGMA journal_mode=DELETE")
            conn.execute("VACUUM")
            report["baseline_bytes"] = _db_bytes(tmp_db)
            report["page_size"] = conn.execute("PRAGMA page_size").fetchone()[0]
            report["rows_total"] = conn.execute("SELECT count(*) FROM tokens").fetchone()[0]
            report["rows_ko_whisper"] = conn.execute(
                "SELECT count(*) FROM tokens WHERE lang='ko' AND mode='whisper'").fetchone()[0]
            report["frames_total"] = conn.execute(
                "SELECT sum(length(frames_blob)/2) FROM tokens").fetchone()[0]
            report["frames_ko_whisper"] = conn.execute(
                "SELECT sum(length(frames_blob)/2) FROM tokens WHERE lang='ko' AND mode='whisper'"
            ).fetchone()[0]
            report["frames_blob_payload_bytes"] = conn.execute(
                "SELECT sum(length(frames_blob)) FROM tokens").fetchone()[0]
            report["baseline_quick_check"] = [r[0] for r in conn.execute("PRAGMA quick_check")]
            digest_before = b0.frames_blob_digest(conn)

            # 1) derived column + fill
            add_info = b0.add_derived_column(conn)
            conn.execute("VACUUM")
            size_after_col = _db_bytes(tmp_db)
            report["column_fill"] = add_info
            report["size_after_column_bytes"] = size_after_col
            report["column_delta_bytes"] = size_after_col - report["baseline_bytes"]
            report["column_delta_mib"] = round(report["column_delta_bytes"] / (1024 * 1024), 3)

            # 2) ko/whisper partial index
            t0 = time.perf_counter()
            index_name = b0.create_partial_index(conn, "whisper")
            index_create_s = time.perf_counter() - t0
            conn.execute("VACUUM")
            size_after_idx = _db_bytes(tmp_db)
            report["partial_index"] = {
                "name": index_name,
                "create_s": round(index_create_s, 3),
                "size_after_index_bytes": size_after_idx,
                "index_delta_bytes": size_after_idx - size_after_col,
                "index_delta_mib": round((size_after_idx - size_after_col) / (1024 * 1024), 3),
                "total_delta_bytes": size_after_idx - report["baseline_bytes"],
                "total_delta_mib": round((size_after_idx - report["baseline_bytes"]) / (1024 * 1024), 3),
                "size_after_index_mb": round(size_after_idx / 1e6, 2),
            }

            # 3) verification (full row recompute)
            t0 = time.perf_counter()
            ver = b0.verify_derived(conn, full_recompute=True)
            ver["verify_s"] = round(time.perf_counter() - t0, 3)
            digest_after = b0.frames_blob_digest(conn)
            ver["frames_blob_digest_before"] = digest_before
            ver["frames_blob_digest_after"] = digest_after
            ver["frames_blob_unchanged"] = digest_before == digest_after
            report["verification"] = ver
            report["explain_gate"] = b0.explain_gate(conn)

            # 4) lookup latency: derived partial index vs frames_blob full scan
            frames = [r[0] for r in conn.execute(
                "SELECT frames_no_band0 FROM tokens WHERE lang='ko' AND mode='whisper' "
                "AND frames_no_band0 IS NOT NULL ORDER BY id")]
            blobs = [r[0] for r in conn.execute(
                "SELECT frames_blob FROM tokens WHERE lang='ko' AND mode='whisper' "
                "AND frames_blob IS NOT NULL ORDER BY id")]
            pick = _sample(list(range(len(frames))), min(queries, len(frames)))
            # each query class is timed in its own loop (no cross-eviction)
            idx_times = []
            hits = 0
            for i in pick:
                value = frames[i]
                t0 = time.perf_counter()
                row = conn.execute(
                    "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                    "AND frames_no_band0 = ?", (value,)).fetchmany(1)
                idx_times.append((time.perf_counter() - t0) * 1000.0)
                if row:
                    hits += 1
            range_times = []
            for i in pick:
                value = frames[i]
                t0 = time.perf_counter()
                conn.execute(
                    "SELECT id, frames_no_band0 FROM tokens "
                    "INDEXED BY idx_tokens_no_band0_ko_whisper "
                    "WHERE lang='ko' AND mode='whisper' AND frames_no_band0 >= ? "
                    "ORDER BY frames_no_band0 LIMIT 64", (value,)).fetchall()
                range_times.append((time.perf_counter() - t0) * 1000.0)
            scan_times = []
            for i in pick:
                blob = blobs[i]
                t0 = time.perf_counter()
                conn.execute(
                    "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                    "AND frames_blob = ?", (blob,)).fetchmany(1)
                scan_times.append((time.perf_counter() - t0) * 1000.0)
            report["lookup"] = {
                "exact_no_band0_indexed": _stats(idx_times),
                "range_no_band0_covering_prefix": _stats(range_times),
                "exact_frames_blob_unindexed_scan": _stats(scan_times),
                "exact_hits": hits,
            }
            # Same exact lookup with a 64 MiB SQLite page cache (default is 2 MiB).
            default_cache = conn.execute("PRAGMA cache_size").fetchone()[0]
            conn.execute("PRAGMA cache_size=-65536")
            for i in pick:  # warm pass: fill the 64 MiB page cache
                conn.execute(
                    "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                    "AND frames_no_band0 = ?", (frames[i],)).fetchmany(1)
            warm_times = []
            for i in pick:
                value = frames[i]
                t0 = time.perf_counter()
                conn.execute(
                    "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                    "AND frames_no_band0 = ?", (value,)).fetchmany(1)
                warm_times.append((time.perf_counter() - t0) * 1000.0)
            report["lookup"]["exact_no_band0_indexed_cache_64mib"] = _stats(warm_times)
            conn.execute("PRAGMA cache_size=%d" % default_cache)
            report["lookup_plans"] = {
                "exact_derived_natural": b0.explain_query_plan(
                    conn, "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                          "AND frames_no_band0 = ?", (frames[pick[0]],)),
                "range_derived_with_hint": b0.explain_query_plan(
                    conn, "SELECT id, frames_no_band0 FROM tokens "
                          "INDEXED BY idx_tokens_no_band0_ko_whisper "
                          "WHERE lang='ko' AND mode='whisper' AND frames_no_band0 >= ? "
                          "ORDER BY frames_no_band0 LIMIT 64", (frames[pick[0]],)),
                "frames_blob_scan": b0.explain_query_plan(
                    conn, "SELECT id, label FROM tokens WHERE lang='ko' AND mode='whisper' "
                          "AND frames_blob = ?", (blobs[pick[0]],)),
            }

            # 5) opt-in search recall on a deterministic query sample
            if not skip_recall:
                single = ("lang='ko' AND noise='clean' AND length(label)=1 AND "
                          "unicode(label) BETWEEN 44032 AND 55223")
                voiced = _load_tokens(
                    conn, single + " AND mode='normal' AND speed='1' AND "
                    "origin IN ('WK15CAN2','WK15OBS2')")
                whisper = _load_tokens(
                    conn, single + " AND mode='whisper' AND speed='1' AND "
                    "origin IN ('WK15CAN2','WK15OBS2')")
                gen2_voiced = _load_tokens(
                    conn, single + " AND mode='normal' AND speed='wpm200' "
                    "AND origin='R8_F3SCALE'")
                report["gallery_labels_voiced"] = len(voiced)
                # token-level derived signature: distinct count must not shrink
                sig_a = {tuple(codes) for codes in voiced.values()}
                sig_b2 = {tuple(b0.drop_band0(w) for w in codes) for codes in voiced.values()}
                source_by_b2 = {}
                for label, codes in voiced.items():
                    key = tuple(b0.drop_band0(w) for w in codes)
                    source_by_b2.setdefault(key, set()).add(tuple(codes))
                collapsed = sum(1 for s in source_by_b2.values() if len(s) > 1)
                report["token_signatures"] = {
                    "unique_A": len(sig_a),
                    "unique_B2_drop7": len(sig_b2),
                    "collapsed_distinct_A_tokens": collapsed,
                }
                t0 = time.perf_counter()
                search = b0.Rank15Band0Search(voiced.items())
                report["search_build_s"] = round(time.perf_counter() - t0, 3)

                recall = {}
                samples = {
                    "whisper_to_voiced_s1": (
                        whisper, _sample([l for l in whisper if l in voiced], recall_queries)),
                    "voiced_to_voiced_gen2_wpm200": (
                        gen2_voiced,
                        _sample([l for l in gen2_voiced if l in voiced], recall_queries)),
                }
                for cond_name, (query_map, labels) in samples.items():
                    cond = {"n_queries": len(labels)}
                    t0 = time.perf_counter()
                    cond["full8"] = _eval_queries(search, query_map, labels, drop_band0=False)
                    cond["B2_drop7_rank"] = _eval_queries(search, query_map, labels, drop_band0=True)
                    cond["elapsed_s"] = round(time.perf_counter() - t0, 2)
                    a = cond["full8"]
                    v = cond["B2_drop7_rank"]
                    cond["top1_ratio"] = (round(v["top1_recall"] / a["top1_recall"], 2)
                                          if a["top1_recall"] else None)
                    recall[cond_name] = cond
                report["recall_sample"] = recall
            report["ok"] = (
                report["verification"]["quick_check"] == ["ok"]
                and report["verification"]["rows_derived_null"] == 0
                and report["verification"]["length_mismatch"] == 0
                and report["verification"]["derived_recompute_mismatch"] == 0
                and report["verification"]["frames_sha256_mismatch"] == 0
                and report["verification"]["frames_blob_unchanged"]
                and report["explain_gate"]["ok"]
            )
        finally:
            conn.close()
    return report


def main(argv=None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv:
        print(USAGE.rstrip())
        return 0
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--pool")
    parser.add_argument("--out")
    parser.add_argument("--queries", type=int, default=300)
    parser.add_argument("--recall-queries", type=int, default=300)
    parser.add_argument("--skip-recall", action="store_true")
    parser.add_argument("--tmp-dir")
    parser.add_argument("--help", action="store_true")
    try:
        args = parser.parse_args(argv)
    except SystemExit:
        print(USAGE.rstrip())
        return 0
    if args.help or not args.pool or not args.out:
        print(USAGE.rstrip())
        return 0
    rep = run_benchmark(args.pool, queries=args.queries, recall_queries=args.recall_queries,
                        skip_recall=args.skip_recall, tmp_dir=args.tmp_dir)
    with open(args.out, "w", encoding="utf-8") as fh:
        json.dump(rep, fh, ensure_ascii=False, indent=2)
        fh.write("\n")
    print(json.dumps({k: rep[k] for k in (
        "baseline_bytes", "column_delta_mib", "partial_index", "lookup", "ok") if k in rep},
        ensure_ascii=False, indent=2))
    return 0 if rep.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
