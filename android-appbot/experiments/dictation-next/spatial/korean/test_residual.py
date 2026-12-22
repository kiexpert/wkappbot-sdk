import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('-h','--help') else 2)
    del sys.argv[1]
import unittest
from residual_peak import *
class ResidualTests(unittest.TestCase):
 def test_clean_direction_negative(self):
  z=sources[30].astype(float);x=np.array([z,delay(z,-3)])
  baseline,_=blind_lags(x);self.assertEqual(baseline,[-3]);new,diag=extend(x,baseline);self.assertEqual(new,baseline);self.assertEqual(diag,[])
 def test_silence(self):
  x=np.zeros((2,32000));self.assertEqual(extend(x,[]),([],[]))
 def test_do_not_mutate_original(self):
  x,_=fixture([30,300],[.35,.9],[0,-9],[-3,5],True);base,_=blind_lags(x);before=x.copy();extend(x,base);np.testing.assert_array_equal(x,before)
 def test_guard_and_exact_direction_counts(self):
  cases=json.loads(pathlib.Path('residual_results.json').read_text());self.assertEqual(len(cases),7)
  self.assertEqual(sum(len(c['add']) for c in cases),3)
  for c in cases:
   self.assertEqual(c['direction']['candidate']['false'],0)
   self.assertEqual(c['candidate'][:len(c['baseline'])],c['baseline'])
   if c['name'].startswith(('two','one')):self.assertEqual(c['baseline'],c['candidate'])
   for r in c['rows']:
    if not c['add']:self.assertEqual(r['baseline'],r['candidate'])
 def test_asr_evidence_scope(self):
  d=json.loads(pathlib.Path("residual_asr_results.json").read_text());self.assertEqual(d["model_sha256"],MODEL_SHA)
  cases=json.loads(pathlib.Path("residual_results.json").read_text());self.assertEqual([c["name"] for c in d["cases"]],[c["name"] for c in cases if c["add"]])
  self.assertEqual(len(d["cases"]),3)
  weak=[r for c in d["cases"] for r in c["rows"] if r["gain_db"]==-12];self.assertEqual(sum(r["baseline"]["mer_errors"] for r in weak),142);self.assertEqual(sum(r["candidate"]["mer_errors"] for r in weak),141)
 def test_cap(self):
  x=np.zeros((2,32000));base=[-5,-2,2,5];self.assertEqual(extend(x,base),(base,[]))
if __name__=='__main__':unittest.main()
