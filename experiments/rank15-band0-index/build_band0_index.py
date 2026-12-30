#!/usr/bin/env python3
"""Add / verify the derived Rank15 `frames_no_band0` (B2_drop7_rank) index.

Operates on a WRITABLE COPY of `main_pool.sqlite` (never the release original):

  frames_blob / frames_sha256   untouched (digest checked before and after)
  frames_no_band0 BLOB          u16le, same length; Band 0 slots dropped and the
                                remaining bands 1..7 left-packed (0 padded)
  partial indexes               idx_tokens_no_band0_ko_whisper
                                  ON tokens(frames_no_band0)
                                  WHERE lang='ko' AND mode='whisper'
                                idx_tokens_no_band0_ko_normal  (opt-in)
                                  ON tokens(frames_no_band0)
                                  WHERE lang='ko' AND mode='normal'

No arguments: prints usage and exits 0 (CI Script Self-Test safe).
"""
from __future__ import annotations

import argparse
import json
import os
import sqlite3
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

import band0_index as b0  # noqa: E402

USAGE = """usage: build_band0_index.py --db <writable main_pool copy> [options]

  --indexes whisper|normal|both|none   partial derived index(es) to create
                                       (default: whisper; measured +14.49 MiB config)
  --analyze                            run ANALYZE after creating indexes
  --verify-only                        read-only verification, no writes
  --json-out <path>                    write the report JSON
  --help                               show this message
"""


def open_db(path: str, readonly: bool = False) -> sqlite3.Connection:
    if readonly:
        uri = "file:%s?mode=ro" % path.replace("?", "%3f").replace("#", "%23")
        return sqlite3.connect(uri, uri=True, timeout=15)
    conn = sqlite3.connect(path, timeout=15)
    conn.execute("PRAGMA busy_timeout=15000")
    return conn


def index_choices(value: str) -> list[str]:
    if value == "none":
        return []
    if value == "both":
        return ["whisper", "normal"]
    if value in b0.PARTIAL_INDEXES:
        return [value]
    raise SystemExit("unknown --indexes value: %r" % value)


def run(db_path: str, indexes: str = "whisper", analyze: bool = False,
        verify_only: bool = False) -> dict:
    if not os.path.isfile(db_path):
        raise SystemExit("database not found: %s" % db_path)
    report: dict = {"db": os.path.basename(db_path), "verify_only": verify_only,
                    "indexes_requested": index_choices(indexes)}
    conn = open_db(db_path, readonly=verify_only)
    try:
        cols = b0.table_columns(conn)
        if "tokens" not in [r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")]:
            raise SystemExit("no tokens table in %s" % db_path)
        if "frames_blob" not in cols or "frames_sha256" not in cols:
            raise SystemExit("tokens table lacks frames_blob/frames_sha256")
        if verify_only:
            report["verification"] = b0.verify_derived(conn, full_recompute=True)
            return report

        before_digest = b0.frames_blob_digest(conn)
        report["frames_blob_digest_before"] = before_digest
        report["add"] = b0.add_derived_column(conn)
        report["indexes"] = []
        for which in index_choices(indexes):
            import time
            t0 = time.perf_counter()
            name = b0.create_partial_index(conn, which)
            report["indexes"].append({"name": name, "elapsed_s": round(time.perf_counter() - t0, 4)})
        if analyze:
            import time
            t0 = time.perf_counter()
            conn.execute("ANALYZE")
            conn.commit()
            report["analyze_s"] = round(time.perf_counter() - t0, 4)
        after_digest = b0.frames_blob_digest(conn)
        report["frames_blob_digest_after"] = after_digest
        report["frames_blob_unchanged"] = before_digest == after_digest
        report["verification"] = b0.verify_derived(conn, full_recompute=True)
        try:
            report["explain_gate"] = b0.explain_gate(conn)
        except ValueError as exc:  # no ko whisper rows -> cannot run the gate
            report["explain_gate"] = {"ok": False, "violations": [str(exc)]}
        bad = []
        v = report["verification"]
        if v.get("quick_check") != ["ok"]:
            bad.append("quick_check")
        if v.get("rows_derived_null", 0) != 0 or v.get("length_mismatch", 0) != 0:
            bad.append("derived_rows")
        if v.get("derived_recompute_mismatch", 0) != 0:
            bad.append("derived_recompute")
        if v.get("frames_sha256_mismatch", 0) != 0:
            bad.append("frames_sha256")
        if not report.get("frames_blob_unchanged"):
            bad.append("frames_blob_digest")
        if not report.get("explain_gate", {}).get("ok"):
            bad.append("explain_gate")
        report["ok"] = not bad
        report["failed_checks"] = bad
        return report
    finally:
        conn.close()


def main(argv=None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if not argv:
        print(USAGE.rstrip())
        return 0
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--db")
    parser.add_argument("--indexes", default="whisper")
    parser.add_argument("--analyze", action="store_true")
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--json-out")
    parser.add_argument("--help", action="store_true")
    try:
        args = parser.parse_args(argv)
    except SystemExit:
        print(USAGE.rstrip())
        return 0
    if args.help or not args.db:
        print(USAGE.rstrip())
        return 0
    report = run(args.db, indexes=args.indexes, analyze=args.analyze,
                 verify_only=args.verify_only)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")
    print(text)
    return 0 if report.get("ok", True) else 1


if __name__ == "__main__":
    raise SystemExit(main())
