import copy
import json
import os
import pathlib
import sqlite3
import tempfile
import unittest
from import_whisper_candidates import H,J,load_rows,run
import pool_ingest as pool

HERE=pathlib.Path(__file__).resolve().parent
PACK=pathlib.Path(os.environ.get('WHISPER_RECEIPT_DIR',HERE/'whisper-commons-v1-20261230'))
RECEIPT='47c0b79ada7dbca875d89ddafc430391c958c3dfb2439e5ba165e1dd9bfe2a95'
SOURCE='61d1e7a38df6f969a1d4244bf013b8afd6200321ed99dfa909900dc687282644'

@unittest.skipUnless((PACK/'candidates.json').exists() and (PACK/'source.json').exists(),'exact public receipt needed')
class TestWhisper(unittest.TestCase):
    def args(self):return (PACK/'candidates.json',RECEIPT,PACK/'source.json',SOURCE)
    def rows(self):return list(load_rows(*self.args()))
    def test_actual_receipt(self):
        rows=self.rows();self.assertEqual([r['code_count'] for r in rows],[26,18,27,20])
        self.assertEqual([r['rate_requested'] for r in rows],[1.,1.5,2.,3.])
        self.assertEqual(len({r['pcm_sha256'] for r in rows}),4)
        self.assertTrue(all(r['mode']=='whisper' and r['noise']=='unknown' for r in rows))
    def test_mutations(self):
        rows=self.rows();r=rows[0];bad=[dict(mode='normal'),dict(noise='clean'),dict(codepoint=1),
                  dict(canonical_id=1),dict(label='whispering'),dict(rate_observed=2.),dict(speed='3')]
        for k,v in [('training_eligible',True),('confirmed',True),('auto_accept',True),
                  ('lexical_join_eligible',True),('verified_hit_increment',1),('standard',True),
                  ('dependent_variant',True),('independent_new_speaker',True),
                  ('mode_hint','HUMAN_NORMAL_ISOLATED'),('mode_evidence','classifier'),
                  ('label_hint_provenance','VERIFIED'),('source_revision',0),('recipe','atempo=3'),
                  ('license','CC-BY-4.0'),('source_pcm_sha256','a'*64)]:
            e=json.loads(r['extra']);e[k]=v;bad.append(dict(extra=J(e)))
        with sqlite3.connect(':memory:') as c:
            c.executescript(pool.SCHEMA_SQL)
            for v in bad:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**v)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)
    def test_isolated_copy_and_alias(self):
        with tempfile.TemporaryDirectory() as t:
            t=pathlib.Path(t);base=t/'base.sqlite';out=t/'out.sqlite'
            with sqlite3.connect(base) as c:
                c.executescript(pool.SCHEMA_SQL);c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
                c.execute("insert into pool_meta values('sentinel','unchanged')")
                c.execute("insert into tokens(sha256,lang,label,mode,noise,frames_blob,created_at) values('legacy','ko','test','normal','clean',x'0000','fixture')")
            sha=H(base.read_bytes());res=run(base,sha,out,*self.args())
            self.assertEqual((res['base_rows'],res['inserted'],res['repeat_inserted'],res['final_rows']),(1,4,0,5))
            self.assertEqual(H(base.read_bytes()),sha)
            with self.assertRaises(ValueError):run(out,H(out.read_bytes()),t/'duplicate.sqlite',*self.args())
            self.assertFalse((t/'duplicate.sqlite').exists())
    @unittest.skipUnless(os.getenv('WHISPER_FULL_BASE'),'exact 118006 review base unavailable')
    def test_full_exact_copy(self):
        with tempfile.TemporaryDirectory() as t:
            r=run(pathlib.Path(os.environ['WHISPER_FULL_BASE']),
                '0cee253bb8cbe713be53fd98b05e5584e6351335ce4f3e6b3c95207033216056',
                pathlib.Path(t)/'copy.sqlite',*self.args())
            self.assertEqual((r['base_rows'],r['inserted'],r['final_rows']),(118006,4,118010))
if __name__=='__main__':unittest.main(verbosity=2)
