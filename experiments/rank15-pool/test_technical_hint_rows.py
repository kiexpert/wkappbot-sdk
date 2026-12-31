import copy
import hashlib
import json
import os
import pathlib
import sqlite3
import struct
import tempfile
import unittest

import pool_ingest as p
from technical_hint_rows import load_rows

H=lambda b:hashlib.sha256(b).hexdigest()
BASE=os.environ.get('RANK15_TEST_KOREAN_COPY')
FULL=os.environ.get('RANK15_TEST_TECH_COPY')

def read(path):
    return sqlite3.connect(pathlib.Path(path).resolve().as_uri()+'?mode=ro&immutable=1',uri=True)

class TestTechnical(unittest.TestCase):
    def fixture(self):
        # Structural toy values only; no generated pronunciation or reference data.
        s=dict(source='test',split='TEST',author='Fixture',source_url='https://media.ccc.de/v/example',
               license='CC BY 4.0',audio_sha='a'*64,caption_sha='b'*64,excerpt_pcm_sha='c'*64,
               excerpt_samples=1920000,segment_offset=180,hint_count=1)
        codes=[787,794];rank=H(struct.pack('<HH',*codes))
        q=[dict(rate=r,samples=n,pcm_sha=H(str(r).encode()),rank_sha=rank,codes=codes,valid=True)
           for r,n in [(1,3520),(1.5,2400),(2,1800)]]
        h=dict(source='test',split='TEST',source_sha='a'*64,term='computer',start_ms=181000.,
               end_ms=181220.,asr_start_ms=181010.,asr_end_ms=181210.,confidence=.9,
               caption_start_ms=180900.,caption_end_ms=181300.,
               label_role='INTERPRETER_AND_CAPTION_AGREEMENT_HINT',confirmed_hits=0,autoaccept=False,
               observations=q)
        return dict(model_sha='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498',
                    design_sha='d'*64,sources=[s],hints=[h])

    def materialize(self, fixture):
        with tempfile.TemporaryDirectory() as d:
            path=pathlib.Path(d)/'receipt.json';raw=json.dumps(fixture).encode();path.write_bytes(raw)
            return list(load_rows(path,H(raw)))

    def test_held_archive_and_replay(self):
        rows=self.materialize(self.fixture())
        self.assertEqual(len(rows),3)
        for r in rows:
            e=json.loads(r['extra'])
            self.assertTrue(e['source_held'])
            self.assertFalse(e['training_eligible'])
            self.assertFalse(e['lexical_join_eligible'])
            self.assertEqual(e['role'],'HISTORICAL_HELD_TECH_HINT')
            self.assertIsNone(r['codepoint']);self.assertIsNone(r['canonical_id'])
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            self.assertEqual(p.insert_rows(c,rows),(3,0))
            self.assertEqual(p.insert_rows(c,rows),(0,3))

    def test_tampered_receipt(self):
        for key,val in [('confirmed_hits',1),('autoaccept',True),('confidence',.5),
                        ('source_sha','f'*64),('caption_end_ms',180900.),('term','A!')]:
            fixture=self.fixture();fixture['hints'][0][key]=val
            with self.assertRaises(ValueError): self.materialize(fixture)
        fixture=self.fixture();fixture['hints'][0]['observations'][0]['rank_sha']='0'*64
        with self.assertRaises(ValueError): self.materialize(fixture)

    def test_mutations_no_partial_insert(self):
        rows=self.materialize(self.fixture())
        row=rows[0]
        changes=[dict(lang='ko'),dict(noise='clean'),dict(codepoint=44032),dict(canonical_id=1),
                 dict(label='computer'),dict(origin='HUMAN_PUBLIC_CANDIDATE_V1')]
        for k,v in [('training_eligible',True),('source_held',False),('source_split','TRAIN'),
                    ('previous_source_split','TEST'),('confirmed',True),('auto_accept',True),
                    ('lexical_join_eligible',True),('verified_hit_increment',1),('label_hint_word','x'),
                    ('start_ms',0),('caption_sha256','oops'),('source_url','https://user:pass@example.org'),
                    ('sample_count',999),('attribution','/tmp/private')]:
            e=json.loads(row['extra']);e[k]=v;changes.append(dict(extra=json.dumps(e)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            for change in changes:
                with self.assertRaises(ValueError):
                    p.insert_rows(c,[rows[1],dict(row,**change)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)

    @unittest.skipUnless(BASE and FULL,'explicit prior Korean and final tech copies required')
    def test_full_exact_preservation(self):
        with read(BASE) as s,read(FULL) as c:
            self.assertTrue(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
                c.execute("select * from tokens where origin!='HUMAN_PUBLIC_TECH_HINT_V1' order by id"),strict=True)))
            self.assertEqual(c.execute("select count(*) from tokens where origin='HUMAN_PUBLIC_TECH_HINT_V1'").fetchone()[0],621)
            self.assertEqual(c.execute("select count(*) from tokens where origin='HUMAN_PUBLIC_TECH_HINT_V1' and json_extract(extra,'$.source_held')=1").fetchone()[0],75)
            self.assertEqual(c.execute("select count(*) from tokens where origin='HUMAN_PUBLIC_TECH_HINT_V1' and json_extract(extra,'$.training_eligible')!=0").fetchone()[0],0)

if __name__=='__main__':unittest.main(verbosity=2)
