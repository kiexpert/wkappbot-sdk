import hashlib
import json
import os
import pathlib
import sqlite3
import struct
import tempfile
import unittest

import pool_ingest as pool
from import_korean_word_candidates import load_rows, read_db, run

H=lambda b:hashlib.sha256(b).hexdigest()

class TestKoreanWord(unittest.TestCase):
    def fixture(self):
        # Structural test only; not a pronunciation sample or training row.
        d=dict(dataset='kresnik/zeroth_korean',split='train',license='CC BY 4.0',
               mirror='https://huggingface.co/datasets/kresnik/zeroth_korean',
               authors='Zeroth Project; Lucas Jo and Wonkyum Lee',revision='a'*40,terms=['컴퓨터'])
        s=dict(row_idx=1,source_sha='a'*64,source_id_sha='b'*64,source_group_sha='c'*64,
               transcript_sha='d'*64,pcm_sha='e'*64,samples=16000,sample_rate=16000,
               role='TRAIN_HINT',historical_source_overlap=False,license=d['license'],
               source_revision=d['revision'],mode='HUMAN_NORMAL_READ',noise='UNMEASURED',
               eligible_terms=d['terms'],checkpoint_sha='f'*64)
        codes=[787,794];rank=H(struct.pack('<HH',*codes))
        obs=[dict(rate=r,samples=n,pcm_sha=H(str(r).encode()),rank_sha=rank,codes=codes,
                  valid=True,candidate_eligible=True,duplicate_pcm=False,confirmed_hits=0,autoaccept=False)
             for r,n in [(1,3520),(1.5,2400),(2,1800)]]
        h=dict(source_row=1,source_sha=s['source_sha'],source_id_sha=s['source_id_sha'],
               source_group_sha=s['source_group_sha'],term='컴퓨터',start_sample=1440,end_sample=4960,
               asr_start=.1,asr_end=.3,confidence=.9,
               label_role='CORPUS_TRANSCRIPT_AND_UNCONDITIONED_INTERPRETER_AGREEMENT_HINT',
               confirmed_hits=0,autoaccept=False,observations=obs)
        p=dict(model_sha='eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989',
               sources=[s],hints=[h],summary=dict(actual_word_hints=1,eligible=3,
                 actual_rate_observations=3,confirmed_hits=0,actual_source_clips=1))
        return d,p

    def write(self,root,d,p):
        design=root/'design.json';design.write_text(json.dumps(d))
        p['design_sha']=H(design.read_bytes());receipt=root/'receipt.json'
        receipt.write_text(json.dumps(p))
        return receipt,H(receipt.read_bytes()),design

    def rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            return list(load_rows(*self.write(pathlib.Path(tmp),*self.fixture())))

    def test_copy_entry_point(self):
        with tempfile.TemporaryDirectory() as tmp:
            q=pathlib.Path(tmp);base=q/'base.sqlite';output=q/'copy.sqlite'
            with sqlite3.connect(base) as c:
                c.executescript(pool.SCHEMA_SQL);c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
            sha=H(base.read_bytes());r=run(base,sha,output,*self.write(q,*self.fixture()))
            self.assertEqual((r['inserted'],r['repeat_inserted'],r['final_rows']),(3,0,3))
            self.assertEqual(H(base.read_bytes()),sha)
            with self.assertRaises(ValueError):run(base,sha,output,*self.write(q,*self.fixture()))

    def test_tampered_receipts(self):
        changes=[('confirmed_hits',1),('autoaccept',True),('confidence',.1),
                 ('start_sample',0),('source_sha','0'*64),('term','컴퓨터X')]
        for k,v in changes:
            with tempfile.TemporaryDirectory() as tmp:
                d,p=self.fixture();p['hints'][0][k]=v
                with self.assertRaises(ValueError):list(load_rows(*self.write(pathlib.Path(tmp),d,p)))
        for k,v in [('historical_source_overlap',True),('role','TEST'),('license','unknown')]:
            with tempfile.TemporaryDirectory() as tmp:
                d,p=self.fixture();p['sources'][0][k]=v
                with self.assertRaises(ValueError):list(load_rows(*self.write(pathlib.Path(tmp),d,p)))

    def test_mutations_atomic(self):
        rows=self.rows();r=rows[0]
        changes=[dict(noise='clean'),dict(lang='en-us'),dict(codepoint=44032),
                 dict(canonical_id=1),dict(label='컴퓨터')]
        for k,v in [('training_eligible',True),('source_held',True),('source_split','TEST'),
                    ('confirmed',True),('auto_accept',True),('lexical_join_eligible',True),
                    ('verified_hit_increment',1),('label_hint_word','네트워크'),
                    ('source_revision','invalid'),('transcript_sha256','bad'),
                    ('source_row',-1),('source_checkpoint_sha256','bad'),
                    ('historical_source_overlap',True),('start_sample',0)]:
            e=json.loads(r['extra']);e[k]=v;changes.append(dict(extra=json.dumps(e)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(pool.SCHEMA_SQL)
            for ch in changes:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**ch)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)

    @unittest.skipUnless(os.getenv('RANK15_TEST_PRIOR_COPY') and os.getenv('RANK15_TEST_KO_WORD_COPY'),'explicit exact copies required')
    def test_actual_old_and_new(self):
        with read_db(pathlib.Path(os.environ['RANK15_TEST_PRIOR_COPY'])) as s,read_db(pathlib.Path(os.environ['RANK15_TEST_KO_WORD_COPY'])) as c:
            self.assertEqual(s.execute('select count(*) from tokens').fetchone()[0],117524)
            self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],117578)
            self.assertTrue(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute("select * from tokens where origin!='HUMAN_PUBLIC_KO_WORD_HINT_V1' order by id"),strict=True)))
            self.assertEqual(c.execute("select count(*) from tokens where origin='HUMAN_PUBLIC_KO_WORD_HINT_V1' and (json_extract(extra,'$.training_eligible')!=0 or json_extract(extra,'$.lexical_join_eligible')!=0 or codepoint is not null or canonical_id is not null)").fetchone()[0],0)

if __name__=='__main__':unittest.main(verbosity=2)
