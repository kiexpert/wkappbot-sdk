"""Exact public receipt tests; full review copy optional and never overwritten."""
import hashlib,json,os,pathlib,sqlite3,tempfile,unittest,subprocess,sys
from contextlib import closing
import pool_ingest as pool
from import_ko_isolated_metadata_v3_delta import load_rows,run,H
HERE=pathlib.Path(__file__).resolve().parent
PACK=pathlib.Path(os.environ.get('KO_META_V3_DELTA_RECEIPT',HERE/'korean-lingua-coda-v3-delta'))
BASE='a1e2ca7ee4671cf46e93042c6112b947f71dee124cd2ee0c2367753afe3a2f73'

@unittest.skipUnless((PACK/'candidates.json').exists(),'exact public receipts required')
class TestKoreanMetadata(unittest.TestCase):
    def rows(self):return load_rows(PACK)
    def test_actual_receipt(self):
        rows=self.rows();r=json.loads((PACK/'candidates.json').read_text())
        self.assertEqual(len(rows),r['eligible'])
        self.assertTrue(all(q['mode']=='normal' and q['noise']=='unknown' and q['codepoint'] is None and q['canonical_id'] is None for q in rows))
        self.assertTrue(all(json.loads(q['extra'])['verified_hit_increment']==0 and json.loads(q['extra'])['interpreter_status']=='NOT_RUN' for q in rows))
        self.assertEqual(len({q['pcm_sha256'] for q in rows}),len(rows))
        self.assertEqual(len({q['frames_sha256'] for q in rows}),len(rows))
    def test_append_replay_fixture(self):
        rows=self.rows()
        with closing(sqlite3.connect(':memory:')) as c:
            c.executescript(pool.SCHEMA_SQL)
            c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
            c.execute("insert into tokens(sha256,lang,label,mode,noise,frames_blob,created_at) values('legacy','ko','가','normal','clean',x'0000','fixture')")
            c.commit();before=c.execute("select * from tokens where sha256='legacy'").fetchone()
            self.assertEqual(pool.insert_rows(c,rows),(len(rows),0))
            self.assertEqual(pool.insert_rows(c,rows),(0,len(rows)))
            self.assertEqual(c.execute("select * from tokens where sha256='legacy'").fetchone(),before)
            self.assertEqual(c.execute("select * from pool_meta").fetchall(),[('schema_version','rank15-pool-v1')])
    def test_reject_promotions(self):
        rows=self.rows();r=rows[0]
        bad=[dict(noise='clean'),dict(label='가'),dict(codepoint=44032),dict(canonical_id=1),dict(mode='whisper')]
        for k,v in [('confirmed',True),('auto_accept',True),('lexical_join_eligible',True),('training_eligible',True),
                    ('standard',True),('verified_hit_increment',1),('source_record_id','Q1357738'),
                    ('interpreter_status','VERIFIED'),('label_hint_word','변경'),('source_revision',0),
                    ('independent_new_speaker',True),('dependent_variant',True),('historical_source_overlap',True)]:
            e=json.loads(r['extra']);e[k]=v;bad.append(dict(extra=json.dumps(e)))
        # Source-group value alone is structurally valid but source receipt pins enforce exact group;
        # validate_row deliberately checks namespace, not external authority.
        with closing(sqlite3.connect(':memory:')) as c:
            c.executescript(pool.SCHEMA_SQL)
            for v in bad:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**v)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)
    def test_exact_receipt_hash_mismatch(self):
        with tempfile.TemporaryDirectory() as t:
            t=pathlib.Path(t)
            for name in ('candidates.json','source-manifest.json','record-id-proof.json','speaker-group-proof.json'):
                (t/name).write_bytes((PACK/name).read_bytes())
            (t/'candidates.json').write_bytes((t/'candidates.json').read_bytes()+b' ')
            with self.assertRaises(ValueError):load_rows(t)
    @unittest.skipUnless(os.getenv('KO_META_V3_DELTA_BASE'),'exact review base optional')
    def test_full_copy(self):
        base=pathlib.Path(os.environ['KO_META_V3_DELTA_BASE'])
        with tempfile.TemporaryDirectory() as t:
            p=pathlib.Path(t)/'copy.sqlite';r=run(base,p,PACK,BASE)
            self.assertEqual((r['base_rows'],r['inserted'],r['repeat_inserted'],r['final_rows']),(118570,len(self.rows()),0,118570+len(self.rows())))
            self.assertEqual(H(base.read_bytes()),BASE)
if __name__=='__main__':unittest.main(verbosity=2)
