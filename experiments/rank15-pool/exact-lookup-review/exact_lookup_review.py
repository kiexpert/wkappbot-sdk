"""Read-only official index audit and isolated in-memory lookup benchmark. No release or write."""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
from statistics import median
import tempfile
import time

EXPECTED_SHA = 'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
EXPECTED_ROWS = 114575
INDEX_SQL = 'CREATE INDEX review_exact_lookup ON tokens(frames_sha256,lang,mode,label,id)'
QUERY = ('select id,label from tokens where frames_sha256=? and lang=? and mode=? '
         'and frames_blob=? order by label,id')


def check(condition, message):
    if not condition:
        raise ValueError(message)


def file_hash(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def plan(c, q, p):
    return [r[3] for r in c.execute('EXPLAIN QUERY PLAN ' + q, p)]


def run(c, q, params, rounds=3):
    check(bool(params) and rounds > 0, 'no lookup queries')
    out, ms = [], []
    for _ in range(rounds):
        for p in params:
            start = time.perf_counter_ns()
            out.append(c.execute(q, p).fetchall())
            ms.append((time.perf_counter_ns() - start) / 1e6)
    return out, {'n': len(ms), 'median_ms': median(ms),
                 'p95_ms': sorted(ms)[int(.95 * (len(ms) - 1))]}


def wrong_bytes_rejected(c, q, param):
    rank, lang, mode, blob = param
    rejected = not c.execute(q, (rank, lang, mode, blob + b'\x00\x00')).fetchall()
    check(rejected, 'lookup accepted different actual token bytes')
    return rejected


def schema(c, ns):
    # ns is a fixed alias chosen by this script.
    return c.execute(f'SELECT type,name,tbl_name,sql FROM {ns}.sqlite_master ORDER BY type,name').fetchall()


def disk_review(src, source_sha, q, params, expected):
    # Clone official V1 only to an isolated temporary file. Never write the release.
    check(file_hash(src) == source_sha, 'source changed before disk review')
    with tempfile.TemporaryDirectory(prefix='rank15-index-review-') as td:
        path = Path(td) / 'review.sqlite'
        shutil.copyfile(src, path)
        check(file_hash(path) == source_sha, 'disposable copy differs from source')
        with closing(sqlite3.connect(path.as_uri(), uri=True)) as d:
            before_plan = plan(d, q, params[0])
            before, ta = run(d, q, params)
            source_query_parity = before == expected
            check(source_query_parity, 'disk baseline query differs from source result')
            d.execute(INDEX_SQL)
            d.commit()
            after_plan = plan(d, q, params[0])
            after, tb = run(d, q, params)
            query_parity = before == after
            check(query_parity, 'disk indexed lookup changed ordered results')
            disk_wrong_bytes = wrong_bytes_rejected(d, q, params[0])

            # Exact rows, metadata and table/schema definitions, both directions.
            d.execute('ATTACH DATABASE ? AS orig', (src.as_uri() + '?mode=ro&immutable=1',))
            differences, counts = {}, {}
            for table in ('tokens', 'pool_meta', 'sqlite_sequence'):
                differences[table] = [d.execute(
                    f'SELECT count(*) FROM (SELECT * FROM {a}.{table} EXCEPT SELECT * FROM {b}.{table})'
                ).fetchone()[0] for a, b in (('main', 'orig'), ('orig', 'main'))]
                counts[table] = [d.execute(f'SELECT count(*) FROM {ns}.{table}').fetchone()[0]
                                 for ns in ('main', 'orig')]
            rows_identical = all(x == [0, 0] for x in differences.values()) and all(
                x[0] == x[1] for x in counts.values())
            check(rows_identical, 'original rows, metadata or sequence changed in disposable copy')
            original_schema = schema(d, 'orig')
            copy_schema = schema(d, 'main')
            expected_index = ('index', 'review_exact_lookup', 'tokens', INDEX_SQL)
            index_only = (expected_index in copy_schema and
                          [x for x in copy_schema if x != expected_index] == original_schema)
            check(index_only, 'disposable schema differs by more than proposed index')
            integrity = d.execute('PRAGMA integrity_check').fetchall()
            fk_errors = len(d.execute('PRAGMA foreign_key_check').fetchall())
            check(integrity == [('ok',)], 'disposable integrity check failed')
            check(fk_errors == 0, 'disposable foreign key check failed')
        no_original_mutation = file_hash(src) == source_sha
        check(no_original_mutation, 'source changed during disk review')
        return dict(index_sql=INDEX_SQL, before_plan=before_plan, after_plan=after_plan,
                    before_timing=ta, after_timing=tb,
                    timing_scope='same disk-backed SQLite connection; OS cache not flushed; no cold-cache claim',
                    rows_identical=rows_identical, query_parity=query_parity,
                    source_query_parity=source_query_parity, wrong_bytes_rejected=disk_wrong_bytes,
                    differences=differences, counts=counts,
                    tables=[name for kind, name, _, _ in original_schema if kind == 'table'],
                    integrity=integrity[0][0], fk_errors=fk_errors,
                    no_original_mutation=no_original_mutation, disposable_index_only=index_only)


def review(src):
    sha = file_hash(src)
    check(sha == EXPECTED_SHA, 'source SHA-256 does not match official release')
    with closing(sqlite3.connect(src.as_uri() + '?mode=ro&immutable=1', uri=True)) as c:
        count = c.execute('select count(*) from tokens').fetchone()[0]
        check(count == EXPECTED_ROWS, 'unexpected official row count')
        check(c.execute('PRAGMA integrity_check').fetchall() == [('ok',)],
              'official source integrity check failed')
        indices = c.execute("select name,sql from sqlite_master where type='index' and tbl_name='tokens'").fetchall()
        groups = c.execute("""select frames_sha256,lang,mode,frames_blob,count(*) n,count(distinct label) k
          from tokens where frames_sha256 is not null group by frames_sha256,lang,mode,frames_blob
          order by k desc,n desc,frames_sha256 limit 24""").fetchall()
        check(len(groups) == 24, 'expected 24 lookup groups')
        params = [r[:4] for r in groups]
        source_plan = plan(c, QUERY, params[0])
        source_results, _ = run(c, QUERY, params)
        with closing(sqlite3.connect(':memory:')) as m:
            m.execute('create table tokens (id integer primary key,frames_sha256 text,lang text,'
                      'mode text,frames_blob blob,label text,noise text)')
            m.executemany('insert into tokens values (?,?,?,?,?,?,?)', c.execute(
                'select id,frames_sha256,lang,mode,frames_blob,label,noise from tokens'))
            source_rows = m.execute('select count(*) from tokens').fetchone()[0]
            check(source_rows == count, 'RAM projection row count changed')
            m.execute('create index idx_tokens_label_mode on tokens(lang,label,mode)')
            m.execute('create index idx_tokens_mode on tokens(lang,mode,noise)')
            m.execute('analyze')
            before_plan = plan(m, QUERY, params[0])
            a, ta = run(m, QUERY, params)
            source_query_parity = a == source_results
            check(source_query_parity, 'RAM baseline lookup differs from source result')
            m.execute('create index fixture_exact_lookup on tokens(frames_sha256,lang,mode,label,id)')
            m.execute('analyze')
            after_plan = plan(m, QUERY, params[0])
            b, tb = run(m, QUERY, params)
            all_results_identical = a == b
            check(all_results_identical, 'RAM indexed lookup changed ordered results')
            wrong_bytes = wrong_bytes_rejected(m, QUERY, params[0])
            check(all(len(x) > 0 for x in b), 'expected exact lookup results missing')
        disk = disk_review(src, sha, QUERY, params, source_results)
    source_untouched = file_hash(src) == sha
    check(source_untouched, 'source changed during review')
    return dict(source_sha=sha, sqlite=sqlite3.sqlite_version, source_rows=source_rows,
                source_exact_plan=source_plan, source_indices=indices, source_query=QUERY,
                replay_groups=len(params),
                selected_group_rule='24 highest distinct answer counts then row counts then SHA',
                timing_scope='actual rows projected into same RAM table for both arms; no verified counts or ranking change',
                baseline_plan=before_plan, baseline_timing=ta, index_plan=after_plan, index_timing=tb,
                all_results_identical=all_results_identical, source_query_parity=source_query_parity,
                wrong_bytes_rejected=wrong_bytes, unique_answers_max=max(r[5] for r in groups),
                disk_review=disk, source_untouched=source_untouched)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run', type=Path)
    a = p.parse_args()
    if a.run is None:
        p.print_help()
        return 0
    print(json.dumps(review(a.run.resolve()), indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
