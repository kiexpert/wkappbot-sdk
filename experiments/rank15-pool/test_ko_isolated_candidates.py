import hashlib
import json
import os
import pathlib
import sqlite3
import struct
import tempfile
import unittest

import pool_ingest as pool
from import_ko_isolated_candidates import load_rows,run,read_db
from pool_candidate_contract import KO_ISOLATED_ORIGIN

H=lambda b:hashlib.sha256(b).hexdigest()

class TestIsolated(unittest.TestCase):
    def fixture(self):
        d=dict(license_allowed=['CC0-1.0'],rate=[1,1.5,2,3],
               sources=[dict(title='File:Test.wav',label='잎')])
        original=dict(title='File:Test.wav',label='잎',source_group='Q1',source_record_id='Q2',
                      source_revision=1,source_media_id='M1',source_sha1='a'*40,
                      source_url='https://commons.wikimedia.org/wiki/File:Test.wav',
                      license='CC0-1.0',attribution='Fixture only',label_role='SOURCE_STRUCTURED_TRANSCRIPTION_HINT',
                      confirmed_hits=0,autoaccept=False)
        m=dict(eligible=1,sources=[original])
        z=dict(corrections=[dict(source_media_id='M1',speaker_group='Q1',record_id='Q2',
                                corrected_checkpoint_sha='b'*64)])
        codes=[787,794];rank=H(struct.pack('<HH',*codes))
        src=dict(original,source_sha='c'*64,pcm_sha=H(b'1'),samples=4800,mode='HUMAN_NORMAL_ISOLATED',
                 noise='UNMEASURED',checkpoint_sha='b'*64,historical_source_overlap=False)
        obs=[dict(rate=r,samples=n,pcm_sha=H(str(r).encode()),rank_sha=rank,codes=codes,
                  valid=True,candidate_eligible=True,duplicate_pcm=False,confirmed_hits=0,autoaccept=False)
             for r,n in [(1,4800),(1.5,3200),(2,2400),(3,1600)]]
        block=dict(model_sha='eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989',
                   source=src,interpreter=dict(exact_label_match=False,confidence=None,asr_word_count=1),
                   observations=obs)
        r=dict(sources=[block],summary=dict(actual_source_recordings=1,source_groups=1,
                   eligible=4,actual_rate_observations=4,audio_only_exact_label_matches=0,confirmed_hits=0))
        return r,m,z,d

    def write(self,tmp,r,m,z,d):
        def save(name,obj):
            p=tmp/name;p.write_text(json.dumps(obj));return p,H(p.read_bytes())
        dp,dh=save('design.json',d);m['design_sha']=r['design_sha']=r['sources'][0]['design_sha']=dh
        mp,mh=save('manifest.json',m);z['corrected_manifest_sha']=mh
        zp,zh=save('correction.json',z);rp,rh=save('receipt.json',r)
        return rp,rh,mp,mh,zp,zh,dp,dh

    def test_copy_entrypoint(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp=pathlib.Path(tmp);base=tmp/'base.sqlite';out=tmp/'new.sqlite'
            with sqlite3.connect(base) as c:
                c.executescript(pool.SCHEMA_SQL);c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
            sha=H(base.read_bytes());r=run(base,sha,out,*self.write(tmp,*self.fixture()))
            self.assertEqual((r['inserted'],r['repeat_inserted'],r['final_rows']),(4,0,4))
            self.assertEqual(H(base.read_bytes()),sha)

    def test_metadata_mismatch(self):
        for k,v in [('source_group','Q2'),('source_record_id','Q1'),('license','CC-BY-4.0'),
                    ('confirmed_hits',1),('historical_source_overlap',True),('source_revision',0)]:
            with tempfile.TemporaryDirectory() as tmp:
                r,m,z,d=self.fixture();r['sources'][0]['source'][k]=v
                with self.assertRaises(ValueError):list(load_rows(*self.write(pathlib.Path(tmp),r,m,z,d)))

    def test_mutations_atomic(self):
        with tempfile.TemporaryDirectory() as tmp:
            rows=list(load_rows(*self.write(pathlib.Path(tmp),*self.fixture())))
        r=rows[0];bad=[dict(noise='clean'),dict(label='잎'),dict(codepoint=44032),dict(canonical_id=1)]
        for k,v in [('source_group','Q2'),('source_record_id','Q1'),('source_media_id','M2'),
                    ('label_hint_word','꽃'),('source_revision',0),('training_eligible',True),
                    ('lexical_join_eligible',True),('confirmed',True),('auto_accept',True),
                    ('verified_hit_increment',1),('independent_new_speaker',True),
                    ('dependent_variant',True),('interpreter_exact_label_match',True),
                    ('interpreter_confidence',.8),('historical_source_overlap',True)]:
            e=json.loads(r['extra']);e[k]=v;bad.append(dict(extra=json.dumps(e)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(pool.SCHEMA_SQL)
            for v in bad:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**v)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)

    @unittest.skipUnless(all(os.getenv('ISO_'+k) for k in ('BASE','FINAL','RECEIPT','MANIFEST','CORRECTION','DESIGN')),'explicit exact copy paths required')
    def test_full_actual(self):
        def path(k):return pathlib.Path(os.environ['ISO_'+k])
        rows=list(load_rows(path('RECEIPT'),'e933f3bd37b32f3eeed0f1e4abe51363be9e9919ba1451d93e674c927b1e26e8',
             path('MANIFEST'),'b6b0197876d3014bfc062e90b1d6d7ebea81eb8bb12034c1fd6e8694d6d79843',
             path('CORRECTION'),'a68d2d83d07690c5687fd65f1294ad01ac9971c493956b9c6db982eb49d1607d',
             path('DESIGN'),'0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c'))
        with read_db(path('BASE')) as s,read_db(path('FINAL')) as c:
            self.assertEqual(len(rows),44)
            self.assertTrue(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),c.execute("select * from tokens where origin!=? order by id",(KO_ISOLATED_ORIGIN,)),strict=True)))
            cols=[x[1] for x in c.execute('pragma table_info(tokens)') if x[1]!='id']
            actual={r[0]:r for r in c.execute('select '+','.join(cols)+' from tokens where origin=?',(KO_ISOLATED_ORIGIN,))}
            self.assertTrue(all(actual[r['sha256']]==tuple(r.get(k) for k in cols) for r in rows))

if __name__=='__main__':unittest.main(verbosity=2)
