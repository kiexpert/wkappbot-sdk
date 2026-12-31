"""Regression tests using exact public receipt, no private fixtures."""
from contextlib import closing
import json,os,pathlib,sqlite3,tempfile,unittest
from unittest import mock
import pool_ingest as pool
import import_whisper_utterances as importer
from import_whisper_utterances import H,J,load_rows,run

HERE=pathlib.Path(__file__).resolve().parent
PACK=pathlib.Path(os.environ.get('LEMON_RECEIPT_DIR',HERE/'lemon-whisper-v1-20261230'))
RECEIPT='d445637fb60c2916f7788823db787d59533ae68ad5d86dc8e1127e8689916b31'
SOURCE='94a7e7128236faedf4d575b97ac621e725d2c46f1f950bacac7ce1e6155edcbc'

@unittest.skipUnless((PACK/'actual-receipt.json').exists() and (PACK/'design.json').exists(),'exact public receipt required')
class TestLemon(unittest.TestCase):
    def args(self):return (PACK/'actual-receipt.json',RECEIPT,PACK/'design.json',SOURCE)
    def rows(self):return list(load_rows(*self.args()))
    def test_actual_receipt(self):
        rows=self.rows();self.assertEqual(len(rows),16);self.assertEqual(sum(r['code_count'] for r in rows),1878)
        extras=[json.loads(r['extra']) for r in rows]
        self.assertEqual(len({x['source_sha256'] for x in extras}),4)
        self.assertEqual(sum(x['dependent_variant'] for x in extras),12)
        self.assertTrue(all(x['prior_source_population'] and not x['prior_original_exact_pin'] and x['source_held']
                        and x['label_hint_word'] is None and not x['independent_new_speaker'] for x in extras))
    def test_mutations(self):
        rows=self.rows();r=rows[0];bad=[dict(mode='normal'),dict(noise='clean'),dict(codepoint=1),
                   dict(canonical_id=1),dict(label='hello'),dict(rate_observed=2.),dict(speed='3')]
        for k,v in [('training_eligible',True),('confirmed',True),('auto_accept',True),
                  ('lexical_join_eligible',True),('verified_hit_increment',1),('standard',True),
                  ('dependent_variant',True),('independent_new_speaker',True),('source_held',False),
                  ('prior_source_population',False),('prior_original_exact_pin',True),
                  ('mode_hint','HUMAN_NORMAL_ISOLATED'),('mode_evidence','classifier'),
                  ('label_hint_provenance','VERIFIED'),('source_revision','x'),('recipe','atempo=3'),
                  ('label_hint_word','hello'),('source_scope','ALIGNED'),('source_row',-1),
                  ('license','CC0-1.0'),('source_pcm_sha256','a'*64),('parent_rank_sha256','a'*64),
                  ('source_file','en-dictation-whisper/041-slack-whisper.wav'),('source_group','other'),
                  ('source_metadata_sha256','bad'),('role','TRAIN'),('source_url','https://example.com')]:
            e=json.loads(r['extra']);e[k]=v;bad.append(dict(extra=J(e)))
        with closing(sqlite3.connect(':memory:')) as c, c:
            c.executescript(pool.SCHEMA_SQL)
            for v in bad:
                with self.assertRaises(ValueError):pool.insert_rows(c,[rows[1],dict(r,**v)])
                self.assertEqual(c.execute('select count(*) from tokens').fetchone()[0],0)
    def test_malformed_receipt(self):
        for key,v in [('role','TRAIN'),('label','hello'),('dependent_variant',True),('recipe','atempo=3'),
                       ('valid',False),('pcm_sha','bad'),('rank_sha','bad'),('actual_rate',2.0)]:
            with tempfile.TemporaryDirectory() as t:
                r=json.loads((PACK/'actual-receipt.json').read_text());r['candidates'][0][key]=v
                p=pathlib.Path(t)/'bad.json';p.write_text(J(r))
                with self.assertRaises(ValueError):list(load_rows(p,H(p.read_bytes()),PACK/'design.json',SOURCE))
    def test_copy_and_alias(self):
        with tempfile.TemporaryDirectory() as t:
            t=pathlib.Path(t);base=t/'base.sqlite';out=t/'out.sqlite'
            with closing(sqlite3.connect(base)) as c, c:
                c.executescript(pool.SCHEMA_SQL);c.execute("insert into pool_meta values('schema_version','rank15-pool-v1')")
                c.execute("insert into pool_meta values('sentinel','unchanged')")
                c.execute("insert into tokens(sha256,lang,label,mode,noise,frames_blob,created_at) values('legacy','ko','test','normal','clean',x'0000','fixture')")
            sha=H(base.read_bytes());res=run(base,sha,out,*self.args())
            self.assertEqual((res['base_rows'],res['inserted'],res['repeat_inserted'],res['final_rows']),(1,16,0,17))
            self.assertEqual(H(base.read_bytes()),sha)
            with closing(importer.read_db(out)) as probe:
                with mock.patch.object(importer,'read_db',return_value=probe):
                    with self.assertRaises(ValueError):run(out,H(out.read_bytes()),t/'duplicate.sqlite',*self.args())
                with self.assertRaises(sqlite3.ProgrammingError):probe.execute('select 1')
            self.assertFalse((t/'duplicate.sqlite').exists())
            # A content-identical rank in a legacy row blocks new source append, even if PCM/key differs.
            with closing(sqlite3.connect(base)) as c, c:
                c.execute('update tokens set frames_sha256=?',(self.rows()[0]['frames_sha256'],))
            with self.assertRaises(ValueError):run(base,H(base.read_bytes()),t/'alias.sqlite',*self.args())
            self.assertFalse((t/'alias.sqlite').exists())
    @unittest.skipUnless(os.getenv('LEMON_FULL_BASE'),'exact review base unavailable')
    def test_full_exact_copy(self):
        with tempfile.TemporaryDirectory() as t:
            r=run(pathlib.Path(os.environ['LEMON_FULL_BASE']),
                '22b2f439e891cf7dfb9499051d3804777a01692a7dba6a92bce42f4416c17cb4',
                pathlib.Path(t)/'copy.sqlite',*self.args())
            self.assertEqual((r['base_rows'],r['inserted'],r['final_rows']),(118082,16,118098))
if __name__=='__main__':unittest.main(verbosity=2)
