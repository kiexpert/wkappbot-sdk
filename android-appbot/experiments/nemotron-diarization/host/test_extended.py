import sys
if __name__ == '__main__' and not (sys.argv[1:]==['--run']):
    print('Usage: python test_extended.py --run')
    raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1:] in (['--help'],['-h']) else 2)
import unittest
from extended import *
class ExtendedTest(unittest.TestCase):
 def test_generated_music_only(self):
  x,r=fixture([],0,True);self.assertEqual(r.shape[0],0);self.assertGreater(np.max(abs(x)),.79)
 def test_fixture_silence(self):
  x,r=fixture([],0,False);self.assertTrue(np.all(x==0))
 def test_8_slot_assignment(self):
  r=np.zeros((8,FS),np.float32)
  for i in range(8):r[i,i*2000:(i+1)*2000]=.3
  h=np.zeros((100,8))
  for j in range(100):h[j,7-min(int((j+.5)*160//2000),7)]=.9
  v=eval_extended(h,r,.01);self.assertGreater(v['precision'],.95);self.assertGreater(v['recall'],.84)
 def test_report(self):
  j=json.loads((Path(__file__).parent/'extended_results.json').read_text());self.assertEqual(j['model_sha'],SHA);self.assertEqual(len(j['clips']),8);self.assertEqual(len(j['cases']),6)
  for a in j['cases']:
   self.assertIsNotNone(a['rtf']);self.assertLess(a['rtf'],1)
   if not a['recordings']:self.assertEqual(a['labels']['pred_active_slot_frames'],0)
   self.assertLessEqual(a['labels']['used_slots'],8)
if __name__=='__main__':unittest.main(argv=[sys.argv[0]])
