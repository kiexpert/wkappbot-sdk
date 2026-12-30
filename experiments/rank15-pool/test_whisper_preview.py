import json,os,pathlib,sqlite3,unittest
from contextlib import closing
from import_whisper_preview import rows,H
from pool_candidate_contract import validate_row
D=pathlib.Path(__file__).resolve().parent
class TestReceipt(unittest.TestCase):
    def test_exact_rows(self):
        rec=list(rows(D/'whisper-preview-sector'/'candidates.json'))
        self.assertEqual(len(rec),8)
        for r in rec:validate_row(r)
    def test_mutated_fields(self):
        for r in rows(D/'whisper-preview-sector'/'candidates.json'):
            for k,v in [('codepoint',97),('canonical_id',3),('frames_blob',None),('rate_observed',1.234),('source','fake'),('speed','4')]:
                p=dict(r);p[k]=v
                with self.assertRaises(ValueError):validate_row(p)
            for k,v in [('source_preview_url','https://example.com/a.mp3'),('source_sha256','0'*64),('source_revision','0'*64),('license','CC0'),('label_hint_word','listen'),('verified_hit_increment',1),('auto_accept',True),('training_eligible',True)]:
                p=dict(r);e=json.loads(p['extra']);e[k]=v;p['extra']=json.dumps(e)
                with self.assertRaises(ValueError):validate_row(p)
    @unittest.skipUnless(os.getenv('WHISPER_PREVIEW_FULL'),'full isolated copy optional')
    def test_full(self):
        with closing(sqlite3.connect(pathlib.Path(os.environ['WHISPER_PREVIEW_FULL']).resolve().as_uri()+'?mode=ro',uri=True)) as c:
            c.row_factory=sqlite3.Row
            seen=0
            for r in c.execute("select * from tokens where noise='unknown'"):
                validate_row(dict(r));seen+=1
            self.assertGreater(seen,3500)
            self.assertEqual(c.execute('pragma integrity_check').fetchone()[0],'ok')
            self.assertEqual(c.execute('pragma foreign_key_check').fetchall(),[])
if __name__=='__main__':unittest.main()
