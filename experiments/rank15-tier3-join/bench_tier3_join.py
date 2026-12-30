#!/usr/bin/env python3
"""Host p95 benchmark for the Rank15 three-tier join (read-only pool copy).

Usage (explicit, never automatic):
    python bench_tier3_join.py --pool /path/to/main_pool.sqlite --out result.json

It builds a disposable official.sqlite (v2) from a read-only copy of
main_pool.sqlite via tier3_join.build_official_from_pool, synthesizes a
local_owner.sqlite + exp_<agent>.sqlite in a temp dir, then measures exact
3-tier join queries (p50/p95 ms), label top-20, error aggregate and cold
open/ATTACH.  No DB binary or raw audio is written into the repository.

No arguments: prints usage and exits 0 (CI Script Self-Test safe).
The read-only ATTACH uses uri=True on the join connection (Windows and Linux).
"""
from __future__ import annotations

import argparse
import itertools
import json
import pathlib
import random
import sqlite3
import sys
import tempfile
import time

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import tier3_join as t3  # noqa: E402
import error_notebook as enb  # noqa: E402

VALID_CODES = [
    (a << 12) | (b << 9) | (c << 6) | (d << 3) | e
    for a, b, c, d, e in itertools.permutations(range(8), 5)
]


def _percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return ordered[k]


def _stats(times_ms: list[float]) -> dict[str, float]:
    return {
        "n": len(times_ms),
        "p50_ms": round(_percentile(times_ms, 50), 4),
        "p95_ms": round(_percentile(times_ms, 95), 4),
        "max_ms": round(max(times_ms), 4) if times_ms else 0.0,
    }


def run_benchmark(pool: pathlib.Path, *, queries: int, local_rows: int, exp_rows: int,
                  seed: int) -> dict:
    rng = random.Random(seed)
    with tempfile.TemporaryDirectory() as tmp:
        d = pathlib.Path(tmp)
        official = d / "official.sqlite"
        t0 = time.perf_counter()
        migrate = t3.build_official_from_pool(pool, official)
        migrate_ms = (time.perf_counter() - t0) * 1000.0

        # ---- pick real tokens from the pool for queries ------------------ #
        src = sqlite3.connect(t3._ro_uri(pool), uri=True)
        src.row_factory = sqlite3.Row
        multi_groups = src.execute(
            "SELECT lang, mode, frames_sha256, COUNT(DISTINCT label) AS answers, MIN(frames_blob) AS frames_blob "
            "FROM tokens GROUP BY lang, mode, frames_sha256 HAVING answers >= 2 ORDER BY answers DESC, frames_sha256"
        ).fetchall()
        distinct_rows = src.execute(
            "SELECT lang, mode, frames_blob, frames_sha256, label FROM tokens "
            "GROUP BY lang, mode, frames_sha256 ORDER BY frames_sha256"
        ).fetchall()
        src.close()
        query_set = []
        for g in multi_groups[: max(24, min(200, len(multi_groups)))]:
            query_set.append((g["lang"], g["mode"], bytes(g["frames_blob"]), g["frames_sha256"]))
        if len(distinct_rows) > 200:
            for r in rng.sample(distinct_rows, 120):
                query_set.append((r["lang"], r["mode"], bytes(r["frames_blob"]), r["frames_sha256"]))

        # ---- synthesize local_owner (WAL) and exp sandbox -------------- #
        local = d / "local_owner.sqlite"
        t3.create_local_owner(local)
        loc = t3.open_local_writer(local)
        sample_tokens = distinct_rows[: min(len(distinct_rows), max(64, local_rows // 4))]
        now = int(time.time())
        for i in range(local_rows):
            tok = sample_tokens[i % len(sample_tokens)]
            blob = bytes(tok["frames_blob"])
            fsha = tok["frames_sha256"]
            if i % 3 == 0:
                enb.append_local_observation(
                    loc, evidence_key=f"bench-obs-{i}", lang=tok["lang"], mode=tok["mode"],
                    frames_blob=blob, source="on_device_asr", asr_answer=tok["label"] + "·",
                    created_at=now - (i % 86400),
                )
            else:
                enb.append_error(
                    loc, evidence_key=f"bench-nb-{i}", predicted_label=tok["label"] + "·",
                    corrected_label=tok["label"], frames_blob=blob, mode=tok["mode"],
                    lang=tok["lang"], predicted_source="on_device_asr",
                    created_at=now - (i % 86400),
                )
                if i % 9 == 0:
                    enb.record_local_hit(loc, evidence_key=f"bench-hit-{i}", lang=tok["lang"],
                                         mode=tok["mode"], frames_sha256=fsha, answer=tok["label"],
                                         evidence_kind="owner_correction", created_at=now)
        # legacy labeled rows for the label top-20 query
        label_rows = []
        for i in range(max(2000, local_rows // 4)):
            cp = 44032 + (i % 500)
            codes = t3.pack_codes([VALID_CODES[(i * 17 + k) % len(VALID_CODES)] for k in range(6)])
            label_rows.append((cp, i % 2, str((1, 1.5, 2, 3, 4)[i % 5]), bytes([i % 251]) * 32, codes,
                               "local", 0.5 + (i % 50) / 100.0, 1 + (i % 10), 1, now, now + i,
                               "LEGACY_LABELED", "UNMEASURED"))
        loc.executemany(
            "INSERT INTO local_rank15_observation (label_cp,mode,rate_bucket,codes_hash,codes,source,"
            "confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition) "
            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            label_rows,
        )
        t3.maintenance_local(loc, now=now)
        loc.close()

        exp_path = d / "exp_harvest_bench.sqlite"
        t3.create_exp(exp_path, "harvest_bench")
        exp = sqlite3.connect(str(exp_path), isolation_level=None)
        for i in range(min(exp_rows, len(distinct_rows))):
            tok = distinct_rows[i]
            t3.append_exp_token(exp, lang=tok["lang"], mode=tok["mode"],
                                answer=tok["label"] + "?", frames_blob=bytes(tok["frames_blob"]),
                                origin="bench")
        t3.maintenance_exp(exp)
        exp.close()

        # ---- measure ---------------------------------------------------- #
        t0 = time.perf_counter()
        reader = t3.Tier3Reader(official, local, [exp_path], exp_root=d)
        cold_open_ms = (time.perf_counter() - t0) * 1000.0

        plans = reader.explain_gate()

        exact_times: list[float] = []
        row_counts: list[int] = []
        for i in range(queries):
            lang, mode, blob, _ = query_set[i % len(query_set)]
            t0 = time.perf_counter()
            res = reader.search_exact(lang, mode, blob)
            exact_times.append((time.perf_counter() - t0) * 1000.0)
            row_counts.append(len(res.rows))

        label_times: list[float] = []
        label_sql = next(q["sql"] for q in reader.hot_queries() if q["name"] == "local_label_top20")
        for i in range(queries):
            t0 = time.perf_counter()
            reader.conn.execute(label_sql, (i % 2, 44032 + (i % 500), str((1, 1.5, 2, 3, 4)[i % 5]))).fetchall()
            label_times.append((time.perf_counter() - t0) * 1000.0)

        error_times: list[float] = []
        for _ in range(max(20, queries // 4)):
            t0 = time.perf_counter()
            enb.error_pattern_stats(reader.conn)
            error_times.append((time.perf_counter() - t0) * 1000.0)

        hits_times: list[float] = []
        for i in range(max(20, queries // 2)):
            tok = query_set[i % len(query_set)]
            t0 = time.perf_counter()
            reader._local_hits_rows(tok[0], tok[1], tok[3])
            hits_times.append((time.perf_counter() - t0) * 1000.0)

        official_rows = reader.conn.execute("SELECT COUNT(*) FROM official.tokens").fetchone()[0]
        local_obs = reader.conn.execute("SELECT COUNT(*) FROM local_owner.local_observations").fetchone()[0]
        local_nb = reader.conn.execute("SELECT COUNT(*) FROM local_owner.error_notebook").fetchone()[0]
        local_label = reader.conn.execute("SELECT COUNT(*) FROM local_owner.local_rank15_observation").fetchone()[0]
        exp_count = reader.conn.execute("SELECT COUNT(*) FROM exp_harvest_bench.tokens").fetchone()[0]
        reader.close()

        return {
            "pool": pool.name,
            "migration": migrate,
            "migration_ms": round(migrate_ms, 1),
            "official_rows": official_rows,
            "local_observations": local_obs,
            "error_notebook_rows": local_nb,
            "local_label_rows": local_label,
            "exp_rows": exp_count,
            "query_set_size": len(query_set),
            "multi_answer_groups": len(multi_groups),
            "cold_open_attach_ms": round(cold_open_ms, 3),
            "exact_3tier_join": _stats(exact_times),
            "exact_rows_mean": round(sum(row_counts) / max(1, len(row_counts)), 2),
            "label_top20": _stats(label_times),
            "error_pattern_stats": _stats(error_times),
            "local_hits_agg": _stats(hits_times),
            "explain_gate_queries": len(plans),
            "explain_temp_btree": sum("USE TEMP B-TREE" in " | ".join(p).upper() for p in plans.values()),
        }


def _main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Rank15 three-tier join host benchmark")
    parser.add_argument("--pool", help="path to a main_pool.sqlite (read-only copy)")
    parser.add_argument("--out", help="write JSON result here")
    parser.add_argument("--queries", type=int, default=200)
    parser.add_argument("--local-rows", type=int, default=20000)
    parser.add_argument("--exp-rows", type=int, default=5000)
    parser.add_argument("--seed", type=int, default=20261230)
    args = parser.parse_args(argv)
    if not args.pool:
        parser.print_usage(sys.stderr)
        return 0
    result = run_benchmark(pathlib.Path(args.pool), queries=args.queries, local_rows=args.local_rows,
                           exp_rows=args.exp_rows, seed=args.seed)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.out:
        pathlib.Path(args.out).write_text(text + "\n", encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(_main())
