import sys
if __name__ == '__main__' and not (sys.argv[1:]==['--run']):
    print('Usage: python test_results.py --run')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
import unittest
from benchmark import *
class Test(unittest.TestCase):
 def test_fixture(self):
  a=[np.sin(np.arange(5*FS)*.03).astype('float32')*.4 for i in range(3)]
  for n in ('sequential','overlap','silence'):
   x,r=fixture(a,n);np.testing.assert_allclose(x,r.sum(0));self.assertLessEqual(np.max(abs(x)),.800001)
 def test_permutation(self):
  r=np.zeros((3,FS),np.float32);r[0,:8000]=.5;r[1,8000:]=.5;h=np.zeros((100,8));h[:50,5]=.9;h[50:,7]=.9
  v=eval_probs(h,r,.01);self.assertGreater(v['precision'],.96);self.assertGreater(v['recall'],.94)
 def test_measured(self):
  for p in ['benchmark_results.json','benchmark_mid.json','benchmark_ultra.json']:
   x=json.loads((Path(__file__).parent/p).read_text());self.assertEqual(x['model_sha'],SHA);self.assertEqual(x['model_size'],107012128)
   for a in x['cases']:
    self.assertLess(abs(a['frame_seconds']-.01),1e-7);self.assertEqual(a['frames'],int(a['seconds']*100)+1)
    if a['case']=='silence':self.assertEqual(a['labels']['pred_active_slot_frames'],0)
 def test_rtf(self):
  a=json.loads((Path(__file__).parent/'benchmark_results.json').read_text())['cases'];b=json.loads((Path(__file__).parent/'benchmark_ultra.json').read_text())['cases'];self.assertTrue(all(r['RTF']<1 for r in a[:2]));self.assertTrue(all(r['RTF']>1 for r in b[:2]))
if __name__=='__main__':unittest.main(argv=[sys.argv[0]])
