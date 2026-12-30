"""Existing archive-only mapper and exact source/copy safety regression."""
import copy, hashlib, json, os, pathlib, tempfile, unittest
from technical_hint_rows import load_rows
from pool_candidate_contract import TECH_ORIGIN,TECH_RATE3_ORIGIN,validate_row
from import_technical_telephony import BASE_SHA,RECEIPT_SHA256,EXPECTED_ROWS,run
P=pathlib.Path(__file__).resolve().parent
RECEIPT=pathlib.Path(os.environ.get('WK_TELEPHONY_RECEIPT',P/'tech-new-telephony/candidates.json'))
BASE_ENV=os.environ.get('WK_TELEPHONY_EXACT_BASE')
H=lambda b:hashlib.sha256(b).hexdigest()
COPY_SHA='4b0494bc5a70c0bf27c81897fda794ab96977d56af5beec58b6cebc2935029e0'

class TestTelephony(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.receipt=json.loads(RECEIPT.read_text());cls.rows=list(load_rows(RECEIPT,RECEIPT_SHA256,four_rate=True))
    def reject(self,mutation):
        j=copy.deepcopy(self.receipt);mutation(j)
        with tempfile.TemporaryDirectory() as td:
            p=pathlib.Path(td)/'bad.json';b=json.dumps(j).encode();p.write_bytes(b)
            with self.assertRaises((ValueError,KeyError,TypeError)):
                list(load_rows(p,H(b),four_rate=True))
    def test_exact(self):
        self.assertEqual(len(self.rows),EXPECTED_ROWS)
        parents={r['sha256']:r for r in self.rows if r['origin']==TECH_ORIGIN and r['rate_requested']==1}
        variants=[r for r in self.rows if r['origin']==TECH_RATE3_ORIGIN]
        self.assertEqual(len(parents),36);self.assertEqual(len(variants),36)
        for r in self.rows:
            validate_row(r);e=json.loads(r['extra'])
            self.assertEqual(r['codepoint'],None);self.assertEqual(r['canonical_id'],None)
            for flag in ('confirmed','auto_accept','lexical_join_eligible','training_eligible','standard'):self.assertFalse(e[flag])
            self.assertEqual(e['verified_hit_increment'],0)
        for r in variants:
            e=json.loads(r['extra']);a=parents[e['parent_row_sha256']];self.assertEqual(a['pcm_sha256'],e['parent_pcm_sha256']);self.assertEqual(a['frames_sha256'],e['parent_rank_sha256'])
    def test_wrong_author(self):self.reject(lambda j:j['sources'][0].update(author='other'))
    def test_wrong_license(self):self.reject(lambda j:j['sources'][0].update(license='CC BY-NC 4.0'))
    def test_wrong_hash(self):self.reject(lambda j:j['sources'][0].update(audio_sha='f'*64))
    def test_wrong_caption(self):self.reject(lambda j:j['sources'][0].update(caption_sha='f'*64))
    def test_wrong_role(self):self.reject(lambda j:j['sources'][0].update(previous_split='TEST'))
    def test_missing_chunk(self):self.reject(lambda j:j['sources'].pop())
    def test_wrong_rate(self):self.reject(lambda j:j['hints'][0]['observations'][3].update(recipe='atempo=3'))
    def test_unsafe_hit(self):self.reject(lambda j:j['hints'][0]['observations'][3].update(confirmed_hits=1))
    def test_duplicate_pcm(self):self.reject(lambda j:j['hints'][0]['observations'][3].update(pcm_sha=j['hints'][0]['observations'][0]['pcm_sha']))
    def test_duplicate_rank(self):self.reject(lambda j:j['hints'][0]['observations'][3].update(rank_sha=j['hints'][0]['observations'][0]['rank_sha'],codes=j['hints'][0]['observations'][0]['codes']))
    def test_default_rejects(self):
        with self.assertRaises(ValueError):list(load_rows(RECEIPT,RECEIPT_SHA256))
    @unittest.skipUnless(BASE_ENV,'explicit exact-base optional copy proof')
    def test_full(self):
        base=pathlib.Path(BASE_ENV);self.assertEqual(H(base.read_bytes()),BASE_SHA)
        with tempfile.TemporaryDirectory() as td:
            out=pathlib.Path(td)/'pool.sqlite';got=run(base,out,BASE_SHA,RECEIPT)
            self.assertEqual(got['inserted'],144);self.assertEqual(got['final_rows'],118522);self.assertEqual(got['repeat_inserted'],0);self.assertEqual(got['copy_sha256'],COPY_SHA)
            self.assertEqual(H(base.read_bytes()),BASE_SHA)
if __name__=='__main__':unittest.main(verbosity=2)
