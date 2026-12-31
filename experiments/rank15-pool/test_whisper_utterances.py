from contextlib import closing
import json
import os
import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import pool_ingest as pool
import import_whisper_utterances as importer
from import_whisper_utterances import H,J,load_rows,run

HERE=pathlib.Path(__file__).resolve().parent
PACK=pathlib.Path(os.environ.get('UTTERANCE_RECEIPT_DIR',HERE/'whisper-rate-source-20261230'))
RECEIPT='95eb736ce5c568d39cadbddeaee4b1ded6b146d401ca3451f8d6f4101aa3456a'
SOURCE='e47ce9b4d583bfdfd225cef5ec7b2004f83d09ae8ff9cd9985469a13fef4aa4f'

@unittest.skipUnless((PACK/'actual-receipt.json').exists() and (PACK/'source-pins.json').exists(),'exact public receipt needed')
class TestWhisperUtterance(unittest.TestCase):
    def args(self):return (PACK/'actual-receipt.json',RECEIPT,PACK/'source-pins.json',SOURCE)
    def rows(self):return list(load_rows(*self.args()))
    def test_actual_receipt(self):
        rows=self.rows();self.assertEqual(len(rows),72);self.assertEqual(sum(r['code_count'] for r in rows),7540)
        extras=[json.loads(r['extra']) for r in rows]
        self.assertEqual(len({x['source_sha256'] for x in extras}),18)
        self.assertEqual(sum(x['dependent_variant'] for x in extras),54)
        self.assertEqual(sum(x['prior_original_exact_pin'] and not x['dependent_variant'] for x in extras),12)
        self.assertTrue(all(x['label_hint_word'] is None and x['source_held'] for x in extras))
    def test_mutations(self):
        rows=self.rows();r=rows[0];bad=[dict(mode='normal'),dict(noise='clean'),dict(codepoint=1),
                  dict(canonical_id=1),dict(label='hello'),dict(rate_observed=2.),dict(speed='3')]
        for k,v in [('training_eligible',True),('confirmed',True),('auto_accept',True),
                  ('lexical_join_eligible',True),('verified_hit_increment',1),('standard',True),
                  ('dependent_variant',True),('independent_new_speaker',True),('source_held',False),
                  ('mode_hint','HUMAN_NORMAL_ISOLATED'),('mode_evidence','classifier'),
                  ('label_hint_provenance','VERIFIED'),('source_revision','x'),('recipe','atempo=3'),
                  ('label_hint_word','hello'),('source_scope','ALIGNED'),('source_row',-1),
                  ('license','CC0-1.0'),('source_pcm_sha256','a'*64),('parent_rank_sha256','a'*64)]:
            e=json.loads(r['extra']);e[k]=v;bad.append(dict(extra=J(e)))
        with closing(sqlite3.connect(':memory:')) as c, c:
            c.executescript(pool.SCHEMA_SQL)
            for v in bad:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**v)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)
    def test_isolated_copy_and_alias(self):
        with tempfile.TemporaryDirectory() as t:
            t=pathlib.Path(t);base=t/'base.sqlite';out=t/'out.sqlite'
            with closing(sqlite3.connect(base)) as c, c:
                c.executescript(pool.SCHEMA_SQL);c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
                c.execute("insert into pool_meta values('sentinel','unchanged')")
                c.execute("insert into tokens(sha256,lang,label,mode,noise,frames_blob,created_at) values('legacy','ko','test','normal','clean',x'0000','fixture')")
            sha=H(base.read_bytes());res=run(base,sha,out,*self.args())
            self.assertEqual((res['base_rows'],res['inserted'],res['repeat_inserted'],res['final_rows']),(1,72,0,73))
            self.assertEqual(H(base.read_bytes()),sha)
            with closing(importer.read_db(out)) as probe:
                with mock.patch.object(importer,'read_db',return_value=probe):
                    with self.assertRaises(ValueError):run(out,H(out.read_bytes()),t/'duplicate.sqlite',*self.args())
                with self.assertRaises(sqlite3.ProgrammingError):probe.execute('select 1')
            self.assertFalse((t/'duplicate.sqlite').exists())
    @unittest.skipUnless(os.getenv('UTTERANCE_FULL_BASE'),'exact review base unavailable')
    def test_full_exact_copy(self):
        with tempfile.TemporaryDirectory() as t:
            r=run(pathlib.Path(os.environ['UTTERANCE_FULL_BASE']),
                '0e216cb764f67a348fb1fb519578704e448e47fd8f36ff0c55adf6da20b19703',
                pathlib.Path(t)/'copy.sqlite',*self.args())
            self.assertEqual((r['base_rows'],r['inserted'],r['final_rows']),(118010,72,118082))
            self.assertEqual(r['copy_sha256'],'22b2f439e891cf7dfb9499051d3804777a01692a7dba6a92bce42f4416c17cb4')
class TestWhisperCli(unittest.TestCase):
    def test_selftest_cli(self):
        cmd=[sys.executable,str(HERE/'import_whisper_utterances.py')]
        r=subprocess.run(cmd,capture_output=True,text=True)
        self.assertEqual(r.returncode,0)
        self.assertIn('usage:',r.stdout)
        invalid=subprocess.run(cmd+['--base','missing.sqlite'],capture_output=True,text=True)
        self.assertEqual(invalid.returncode,2)
        self.assertIn('required',invalid.stderr)

if __name__=='__main__':unittest.main(verbosity=2)
