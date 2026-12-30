"""Synthetic mutation/rejection tests; never modify the official pool."""
import ast
from contextlib import closing
import hashlib
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import exact_lookup_review as review


class TestLookupProof(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.src = Path(self.temp.name) / 'fixture.sqlite'
        self.blob = b'\x34\x12'
        self.rank = hashlib.sha256(self.blob).hexdigest()
        with closing(sqlite3.connect(self.src)) as c:
            c.executescript("""
                CREATE TABLE tokens(id INTEGER PRIMARY KEY AUTOINCREMENT,
                    frames_sha256 TEXT,lang TEXT,mode TEXT,frames_blob BLOB,label TEXT);
                CREATE TABLE pool_meta(key TEXT PRIMARY KEY,value TEXT);
                CREATE INDEX idx_tokens_label_mode ON tokens(lang,label,mode);
            """)
            c.executemany('INSERT INTO tokens(frames_sha256,lang,mode,frames_blob,label) VALUES(?,?,?,?,?)',
                          [(self.rank, 'ko', 'normal', self.blob, label) for label in ('가', '나')])
            c.execute("INSERT INTO pool_meta VALUES('schema','fixture')")
            c.commit()
            self.params = [(self.rank, 'ko', 'normal', self.blob)]
            self.expected, _ = review.run(c, review.QUERY, self.params)
        self.sha = review.file_hash(self.src)

    def disk(self, q=review.QUERY, expected=None):
        return review.disk_review(self.src, self.sha, q, self.params,
                                  self.expected if expected is None else expected)

    def test_positive_actual_fixture(self):
        result = self.disk()
        for flag in ('rows_identical', 'query_parity', 'source_query_parity',
                     'wrong_bytes_rejected', 'no_original_mutation', 'disposable_index_only'):
            self.assertIs(result[flag], True)
        self.assertEqual(result['differences'], {
            'tokens': [0, 0], 'pool_meta': [0, 0], 'sqlite_sequence': [0, 0]})
        self.assertEqual(result['counts']['tokens'], [2, 2])
        self.assertEqual(result['integrity'], 'ok')
        self.assertEqual(result['fk_errors'], 0)
        self.assertEqual(review.file_hash(self.src), self.sha)

    def test_cli_review_rejects_genuine_nonofficial_database(self):
        with self.assertRaisesRegex(ValueError, 'source SHA-256'):
            review.review(self.src)

    def test_reject_source_changed_before_copy(self):
        with self.src.open('ab') as f:
            f.write(b'changed')
        with self.assertRaisesRegex(ValueError, 'source changed before'):
            self.disk()

    def test_reject_copy_tampered_during_copy(self):
        real_copy = review.shutil.copyfile

        def change(src, dst):
            real_copy(src, dst)
            with Path(dst).open('ab') as f:
                f.write(b'tampered')
            return dst

        with patch.object(review.shutil, 'copyfile', change):
            with self.assertRaisesRegex(ValueError, 'copy differs'):
                self.disk()

    def test_reject_different_source_results(self):
        with self.assertRaisesRegex(ValueError, 'baseline query differs'):
            self.disk(expected=[])

    def mutate_after_index(self, mutation):
        real_run = review.run
        calls = 0

        def change(c, q, params, *args, **kwargs):
            nonlocal calls
            result = real_run(c, q, params, *args, **kwargs)
            calls += 1
            if calls == 2:
                mutation(c)
            return result

        return patch.object(review, 'run', change)

    def test_reject_mutated_disposable_metadata(self):
        def mutation(c):
            c.execute("UPDATE pool_meta SET value='tampered'")
            c.commit()

        with self.mutate_after_index(mutation):
            with self.assertRaisesRegex(ValueError, 'original rows, metadata or sequence changed'):
                self.disk()
        self.assertEqual(review.file_hash(self.src), self.sha)

    def test_reject_extra_disposable_index(self):
        def mutation(c):
            c.execute('CREATE INDEX unexpected ON tokens(label)')
            c.commit()

        with self.mutate_after_index(mutation):
            with self.assertRaisesRegex(ValueError, 'schema differs'):
                self.disk()
        self.assertEqual(review.file_hash(self.src), self.sha)

    def test_reject_source_changed_after_index(self):
        def mutation(_c):
            with self.src.open('ab') as f:
                f.write(b'changed')

        with self.mutate_after_index(mutation):
            with self.assertRaisesRegex(ValueError, 'source changed during'):
                self.disk()

    def test_reject_index_query_parity_failure(self):
        real_run = review.run
        calls = 0

        def changed(c, q, params, *args, **kwargs):
            nonlocal calls
            rows, timing = real_run(c, q, params, *args, **kwargs)
            calls += 1
            if calls == 2:
                rows = [list(reversed(result)) for result in rows]
            return rows, timing

        with patch.object(review, 'run', changed):
            with self.assertRaisesRegex(ValueError, 'indexed lookup changed'):
                self.disk()

    def test_wrong_bytes_rejection_is_not_literal(self):
        # Deliberately remove actual bytes check from a fixture query. Still consumes 4 params.
        unsafe = review.QUERY.replace('frames_blob=?', '? IS NOT NULL')
        with self.assertRaisesRegex(ValueError, 'different actual token bytes'):
            self.disk(q=unsafe)

    def test_no_optimizable_asserts_in_proof_code(self):
        tree = ast.parse(Path(review.__file__).read_text())
        self.assertFalse(any(isinstance(node, ast.Assert) for node in ast.walk(tree)))


if __name__ == '__main__':
    unittest.main(verbosity=2)
