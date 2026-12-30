import json
import pathlib
import sqlite3
import struct
import hashlib
import os
import unittest
import pool_ingest as p

BASE = os.environ.get('RANK15_TEST_BASE')
COPY = os.environ.get('RANK15_TEST_CANDIDATE_COPY')

def read(path):
    c = sqlite3.connect(pathlib.Path(path).resolve().as_uri() + '?mode=ro&immutable=1', uri=True)
    c.row_factory = sqlite3.Row
    return c

class Test(unittest.TestCase):
    @staticmethod
    def example(n=0, noise='unknown'):
        # Synthetic bytes are a structural test fixture only, never training data.
        h = lambda b: hashlib.sha256(b).hexdigest()
        digest = h(str(n).encode())
        blob = struct.pack('<HH', 787, 794) if noise == 'unknown' else b'\x9e\x02\x76\x02'
        label = 'human:' + digest if noise == 'unknown' else '가'
        origin = 'HUMAN_PUBLIC_CANDIDATE_V1' if noise == 'unknown' else 'WK15OBS2'
        extra = dict(candidate_sha256=digest, confirmed=False, auto_accept=False,
                     lexical_join_eligible=False, verified_hit_increment=0,
                     noise_condition='UNMEASURED', source_ref='a'*24,
                     source_provenance_manifest_sha256='b'*64, source_sha256='c'*64,
                     source_url='https://example.org/test', attribution='Test only',
                     modification='Test only', role='fixture',
                     label_hint_provenance='fixture only', license='CC0-1.0',
                     license_url='https://creativecommons.org/publicdomain/zero/1.0/')
        tags = p.tags_for(noise, ['human','candidate-only','no-lexical-join',
                         'no-auto-accept','license:CC0-1.0'] if noise=='unknown' else [])
        return dict(sha256=p.sha_key('ko',label,'normal',noise,'1','none',h(blob),origin,n),
                    lang='ko', label=label, mode='normal', noise=noise, speed='1',
                    stretch_kind='none', source='human-public' if noise=='unknown' else 'synthetic',
                    codepoint=None if noise=='unknown' else 44032,
                    canonical_id=None, origin=origin, origin_row=n, frames_blob=blob,
                    frames_sha256=h(blob), pcm_sha256=digest, code_count=2,
                    tags=json.dumps(tags), extra=json.dumps(extra), created_at='2026-12-30T00:00:00Z')

    def setUp(self):
        self.rows = [self.example(n) for n in range(2)]

    def test_legacy_tags(self):
        self.assertEqual(p.tags_for('clean'), ['무노이즈'])
        self.assertEqual(p.tags_for('noisy', noise_kind='tap'), ['잡음포함', 'noise:tap'])
        self.assertEqual(p.tags_for('unknown'), ['noise:unmeasured'])
        for args in [('typo',), ('unknown', (), 'tap')]:
            with self.assertRaises(ValueError): p.tags_for(*args)

    @unittest.skipUnless(BASE and COPY, "explicit RANK15_TEST_BASE and RANK15_TEST_CANDIDATE_COPY required")
    def test_full_pool_append(self):
        with read(COPY) as source:
            self.rows = [dict(x) for x in source.execute("select * from tokens where origin='HUMAN_PUBLIC_CANDIDATE_V1'")]
        self.assertEqual(len(self.rows),2328)
        with read(BASE) as s, sqlite3.connect(':memory:') as c:
            s.backup(c)
            old = c.execute("select id from tokens order by id").fetchall()
            self.assertEqual(p.insert_rows(c,self.rows), (2328,0))
            self.assertEqual(p.insert_rows(c,self.rows), (0,2328))
            self.assertEqual(c.execute("select count(*) from tokens").fetchone()[0],116903)
            self.assertEqual(c.execute("select id from tokens where noise in ('clean','noisy') order by id").fetchall(),old)
            self.assertEqual(c.execute("select count(*) from tokens where noise='unknown'").fetchone()[0],2328)
            self.assertTrue(all(tuple(a)==b for a,b in zip(s.execute("select * from tokens order by id"),c.execute("select * from tokens where noise in ('clean','noisy') order by id"),strict=True)))
            self.assertEqual(c.execute('pragma integrity_check').fetchone()[0],'ok')

    def test_invalid_mutations_atomic(self):
        ref=self.rows[0]
        cases=[dict(noise='clean'),dict(noise='noisy'),dict(codepoint=44032),
               dict(canonical_id=1),dict(label='가'),dict(origin='OTHER'),
               dict(mode='whisper'),dict(source='synthetic'),dict(frames_blob=b'xx'),
               dict(pcm_sha256=''),dict(sha256='0'*64),dict(tags='["잡음포함"]'),
               dict(tags=json.dumps(json.loads(ref['tags'])+['noise:tap'])),
               dict(tags=json.dumps(json.loads(ref['tags'])+['confirmed']))]
        for key,value in [('confirmed',True),('auto_accept',True),
                          ('lexical_join_eligible',True),('verified_hit_increment',1),
                          ('noise_condition','CLEAN'),('license','unknown'),('license_url','https://example.org'),
                          ('source_sha256',''),('source_url','https://user:secret@example.org/'),
                          ('source_ref',''),('attribution',''),('modification',''),('role','')]:
            extra=json.loads(ref['extra']);extra[key]=value
            cases.append(dict(extra=json.dumps(extra)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            for changes in cases:
                bad=dict(ref,**changes)
                with self.assertRaises(ValueError): p.insert_rows(c,[self.rows[1],bad])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)

    def test_rehashed_duplicate_band_codes_are_rejected_atomically(self):
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            def rehashed(values):
                row = dict(self.rows[0], frames_blob=struct.pack('<HH', *values))
                row['frames_sha256'] = hashlib.sha256(row['frames_blob']).hexdigest()
                row['sha256'] = p.sha_key(row['lang'], row['label'], row['mode'],
                    row['noise'], row['speed'], row['stretch_kind'],
                    row['frames_sha256'], row['origin'], row['origin_row'])
                return row
            for values in ((630, 794), (787, 630), (0, 794), (787 | 32768, 794)):
                with self.assertRaises(ValueError):
                    p.insert_rows(c, [self.rows[1], rehashed(values)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0], 0)
            positive = rehashed((794, 787))
            self.assertEqual(p.insert_rows(c, [positive]), (1, 0))
            self.assertEqual(p.insert_rows(c, [positive]), (0, 1))
            self.assertEqual(p.insert_rows(c, self.rows), (2, 0))

    def test_small_candidate_append(self):
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            self.assertEqual(p.insert_rows(c,self.rows),(2,0))
            self.assertEqual(p.insert_rows(c,self.rows),(0,2))
            self.assertEqual(c.execute("select count(*) from tokens where noise='unknown'").fetchone()[0],2)

    def test_legacy_unchanged_guard(self):
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            r=[self.example(i,n) for i,n in enumerate(('clean','noisy'))]
            self.assertEqual(p.insert_rows(c,r),(2,0))
            self.assertEqual(p.insert_rows(c,r),(0,2))

if __name__=='__main__': unittest.main(verbosity=2)
