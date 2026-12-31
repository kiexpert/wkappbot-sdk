import hashlib
import json
import os
import pathlib
import sqlite3
import struct
import unittest

import pool_ingest as p
from pool_candidate_contract import TECH_RATE3_ORIGIN
import test_technical_hint_rows as fixtures
from import_technical_rate3 import read_db,load_rows

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))

class TestRate3(unittest.TestCase):
    def fixture(self):
        case=fixtures.TestTechnical();d=case.fixture()
        for r in d['sources']+d['hints']:r.update(split='TRAIN',previous_split='TEST')
        parent=case.materialize(d)[0];e=json.loads(parent['extra'])
        blob=struct.pack('<HH',794,787);rank=H(blob);pcm='e'*64
        receipt='d'*64;recipe='atempo=1.5,atempo=2'
        ident=dict(parent_row_sha=parent['sha256'],rate=3.,receipt_sha=receipt,pcm_sha=pcm,rank_sha=rank,recipe=recipe)
        cid=H(J(ident).encode());ordinal=int(cid[:15],16);label='human:'+cid
        ratio=e['sample_count']/1200
        e.update(parent_candidate_sha256=e['candidate_sha256'],parent_receipt_sha256=e['source_provenance_manifest_sha256'],
                 parent_sample_count=e['sample_count'],parent_role=e['role'],parent_row_sha256=parent['sha256'],
                 parent_pcm_sha256=parent['pcm_sha256'],parent_rank_sha256=parent['frames_sha256'],candidate_sha256=cid,
                 source_provenance_manifest_sha256=receipt,sample_count=1200,rate_variant_role='TRAIN_HINT_DEPENDENT_RATE_VARIANT',
                 source_mode='HUMAN_NORMAL_TECHNICAL_TALK',recipe=recipe,actual_duration_ratio=ratio,
                 dependent_variant=True,independent_new_speaker=False,standard=False,role='HISTORICAL_HELD_TECH_RATE_VARIANT')
        row=dict(parent,sha256=p.sha_key('en-us',label,'normal','unknown','3','atempo:1.5+2',rank,TECH_RATE3_ORIGIN,ordinal),
                 label=label,speed='3',stretch_kind='atempo:1.5+2',origin=TECH_RATE3_ORIGIN,origin_row=ordinal,
                 frames_blob=blob,frames_sha256=rank,pcm_sha256=pcm,rate_requested=3.,rate_observed=ratio,extra=J(e))
        return parent,row

    def test_dependent_and_replay(self):
        parent,row=self.fixture()
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            self.assertEqual(p.insert_rows(c,[parent,row]),(2,0))
            self.assertEqual(p.insert_rows(c,[row]),(0,1))
            self.assertEqual(c.execute("select count(*) from tokens where rate_requested=3").fetchone()[0],1)
            self.assertEqual(c.execute("select count(*) from tokens where origin=? and json_extract(extra,'$.source_held')=1",(TECH_RATE3_ORIGIN,)).fetchone()[0],1)

    def test_mutations_atomic(self):
        parent,row=self.fixture()
        bad=[dict(noise='clean'),dict(lang='ko'),dict(rate_requested=2.),dict(rate_observed=3.),
             dict(label='computer'),dict(codepoint=44032),dict(canonical_id=1),dict(stretch_kind='atempo')]
        for k,v in [('source_held',False),('source_split','TEST'),('previous_source_split','TRAIN'),
                    ('training_eligible',True),('lexical_join_eligible',True),('auto_accept',True),
                    ('confirmed',True),('standard',True),('independent_new_speaker',True),
                    ('dependent_variant',False),('parent_row_sha256','0'*64),
                    ('parent_pcm_sha256','0'*64),('parent_sample_count',100),
                    ('recipe','atempo=3'),('sample_count',999),('verified_hit_increment',1),
                    ('role','TECH_REFERENCE_HINT_ONLY')]:
            e=json.loads(row['extra']);e[k]=v;bad.append(dict(extra=J(e)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(p.SCHEMA_SQL)
            for changes in bad:
                with self.assertRaises(ValueError):p.insert_rows(c,[parent,dict(row,**changes)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)

    @unittest.skipUnless(all(os.getenv('RATE3_'+k) for k in ('BASE','FINAL','RECEIPT','ATTR','PRIOR','GROWTH')),'explicit actual paths required')
    def test_full_exact(self):
        def path(k):return pathlib.Path(os.environ['RATE3_'+k])
        with read_db(path('BASE')) as s,read_db(path('FINAL')) as c:
            rows=list(load_rows(s,path('RECEIPT'),'7ba83528529a1705551709817c9bbc731e0c106abb2b789e03da8dc42c891d3e',
                path('ATTR'),'6d46bf53dafa1146a320c2b2e3e9a81d091ad779a0078fcb1314909a1877017e',
                path('PRIOR'),path('GROWTH')))
            s.row_factory=None
            self.assertEqual(len(rows),201)
            self.assertTrue(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute("select * from tokens where origin!=? order by id",(TECH_RATE3_ORIGIN,)),strict=True)))
            cols=[x[1] for x in c.execute('pragma table_info(tokens)') if x[1]!='id']
            d={r[0]:r for r in c.execute('select '+','.join(cols)+' from tokens where origin=?',(TECH_RATE3_ORIGIN,))}
            self.assertTrue(all(d[r['sha256']]==tuple(r.get(k) for k in cols) for r in rows))
            self.assertEqual(c.execute("select count(*) from tokens where origin=? and json_extract(extra,'$.source_held')=1",(TECH_RATE3_ORIGIN,)).fetchone()[0],19)

if __name__=='__main__':unittest.main(verbosity=2)
