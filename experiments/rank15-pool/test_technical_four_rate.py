import unittest, pathlib, json, hashlib, copy, tempfile, importlib.util, importlib.machinery, os
from technical_hint_rows import load_rows
from pool_candidate_contract import validate_row,TECH_ORIGIN,TECH_RATE3_ORIGIN
from import_technical_four_rate import PINS,BASE_SHA,run
P=pathlib.Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
PAGER=P/'tech-new-pager/candidates.json';PRINT=P/'tech-new-printing/candidates.json'
BASE_ENV=os.environ.get('WK_TECH_FOUR_RATE_BASE')
BASE=pathlib.Path(BASE_ENV) if BASE_ENV else P/'unavailable-optional-base.sqlite'
EXPECTED_COPY_SHA='2651a98d2afa8a995bcfe683a29a6af3915d928f647cb625d22eb419119fb4ad'
BEFORE=P/'fixtures/technical_hint_rows_v1.py.txt'
BEFORE_SHA='811e0e0b15044e210cf884fd25763c708615a2129b0c6d88b595f5b670a211fb'

class TestFour(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.receipt=json.loads(PAGER.read_text());cls.rows=list(load_rows(PAGER,PINS[0],four_rate=True));cls.allrows=cls.rows+list(load_rows(PRINT,PINS[1],four_rate=True))
    def modified(self,fn):
        v=copy.deepcopy(self.receipt);fn(v)
        with tempfile.TemporaryDirectory(dir=P)as td:
            f=pathlib.Path(td)/'bad.json';raw=json.dumps(v).encode();f.write_bytes(raw)
            with self.assertRaises((ValueError,KeyError,TypeError)):
                list(load_rows(f,H(raw),four_rate=True))
    def test_parity_old(self):
        self.assertEqual(H(BEFORE.read_bytes()),BEFORE_SHA)
        spec=importlib.util.spec_from_loader('old_mapper',importlib.machinery.SourceFileLoader('old_mapper',str(BEFORE)));old=importlib.util.module_from_spec(spec);spec.loader.exec_module(old)
        files=(('human-tech-diverse-v2-20261230/aligned-hints.json','544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7'),('human-tech-vocab-growth-20261230/candidates.json','bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1'))
        rows=0
        for f,sha in files:
            p=P/f;a=list(old.load_rows(p,sha));b=list(load_rows(p,sha));self.assertEqual(a,b);rows+=len(a)
            with self.assertRaises(ValueError):list(load_rows(p,sha,four_rate=True))
        self.assertEqual(rows,621)
    def test_default_rejects_four(self):
        with self.assertRaises(ValueError):list(load_rows(PAGER,PINS[0]))
    def test_count_and_rate3_parents(self):
        self.assertEqual(len(self.allrows),236);p={r['sha256']:r for r in self.allrows if r['origin']==TECH_ORIGIN and r['rate_requested']==1.};v=[r for r in self.allrows if r['origin']==TECH_RATE3_ORIGIN];self.assertEqual(len(p),len(v));self.assertEqual(len(v),59)
        for r in v:
            e=json.loads(r['extra']);a=p[e['parent_row_sha256']];self.assertEqual(a['pcm_sha256'], e['parent_pcm_sha256']);self.assertEqual(a['frames_sha256'],e['parent_rank_sha256']);self.assertAlmostEqual(r['rate_observed'],json.loads(a['extra'])['sample_count']/e['sample_count']);validate_row(r)
    def test_wrong_rate_recipe(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(recipe='atempo=3'))
    def test_wrong_ratio(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(actual_duration_ratio=3.0))
    def test_wrong_samples(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(samples=0))
    def test_unsafe_standard(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(standard=True))
    def test_unsafe_auto(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(autoaccept=True))
    def test_unsafe_hit(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(confirmed_hits=1))
    def test_invalid_rank(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(codes=[32768]))
    def test_wrong_source(self):self.modified(lambda x:x['sources'][0].update(audio_sha='f'*64))
    def test_wrong_author(self):self.modified(lambda x:x['sources'][0].update(author='other'))
    def test_wrong_license(self):self.modified(lambda x:x['sources'][0].update(license='CC BY-NC 4.0'))
    def test_held_source(self):self.modified(lambda x:x['sources'][0].update(previous_split='TEST'))
    def test_source_exclusion(self):self.modified(lambda x:x['sources'].pop())
    def test_label_role_mutation(self):self.modified(lambda x:x['hints'][0].update(label_role='VERIFIED'))
    def test_missing_rate(self):self.modified(lambda x:x['hints'][0]['observations'].pop())
    def test_pcm_duplicate(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(pcm_sha=x['hints'][0]['observations'][0]['pcm_sha']))
    def test_rank_duplicate(self):self.modified(lambda x:x['hints'][0]['observations'][3].update(rank_sha=x['hints'][0]['observations'][0]['rank_sha'],codes=x['hints'][0]['observations'][0]['codes']))
    def test_row_contract_rejects_promote(self):
        r=next(r for r in self.rows if r['origin']==TECH_RATE3_ORIGIN)
        for key,value in [('confirmed',True),('training_eligible',True),('lexical_join_eligible',True),('standard',True),('parent_pcm_sha256','0'*64),('parent_row_sha256','0'*64)]:
            z=dict(r);e=json.loads(z['extra']);e[key]=value;z['extra']=json.dumps(e)
            with self.assertRaises(ValueError):validate_row(z)
    def test_refuses_base_overwrite(self):
        with self.assertRaises(ValueError):run(BASE,BASE,BASE_SHA,PAGER,PRINT)
    def test_refuses_bad_base_sha(self):
        with tempfile.TemporaryDirectory(dir=P)as td:
            q=pathlib.Path(td)/'bad.sqlite'
            with self.assertRaises(ValueError):run(BASE,q,'0'*64,PAGER,PRINT)
            self.assertFalse(q.exists())
    @unittest.skipUnless(BASE_ENV,'set WK_TECH_FOUR_RATE_BASE to the exact immutable 118142-row copy for full append proof')
    def test_full_exact_base(self):
        self.assertEqual(H(BASE.read_bytes()),BASE_SHA)
        with tempfile.TemporaryDirectory()as td:
            out=pathlib.Path(td)/'new.sqlite';result=run(BASE,out,BASE_SHA,PAGER,PRINT)
            self.assertEqual(result['base_rows'],118142);self.assertEqual(result['inserted'],236);self.assertEqual(result['repeat_inserted'],0);self.assertEqual(result['final_rows'],118378)
            self.assertEqual(result['copy_sha256'],EXPECTED_COPY_SHA);self.assertEqual(H(out.read_bytes()),EXPECTED_COPY_SHA)
            for flag in ('all_prior_rows_equal','prior_meta_equal','prior_ddl_equal'):self.assertTrue(result[flag])
            for count in ('source_overlap','url_overlap','pcm_overlap','rank_overlap','key_overlap','foreign_key_violations','verified_lexical','verified_hits','training_eligible','auto_accept','standard'):self.assertEqual(result[count],0)
            self.assertEqual(H(BASE.read_bytes()),BASE_SHA)
if __name__=='__main__':unittest.main(verbosity=2)
