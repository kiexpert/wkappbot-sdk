import hashlib,json,unittest
from pathlib import Path
class Test(unittest.TestCase):
 def test_actual_aggregate(self):
  p=Path(__file__).with_name('report.json')
  self.assertEqual(hashlib.sha256(p.read_bytes()).hexdigest(),'6f19065fe85b333a1754df973d70feda2ecca6eb14552e385f939e264b9d9cc8')
  x=json.loads(p.read_text())['conditions']
  for mode,values in {'baseline': [(4,6,11,3),(5,7,11,0),(1,7,11,0),(1,3,11,0)],'partial': [(3,8,11,0),(2,8,11,0),(0,6,11,0),(2,6,11,0)],'shortlist': [(3,8,9,0),(1,5,7,0),(0,7,9,0),(1,4,6,0)]}.items():
   self.assertEqual(x[mode]['dev_gate']['correct_top1_dev'],2)
   for k,expected in zip(('clean','10','0','-5'), values):
    v=x[mode]['holdout'][k];self.assertEqual(v['n'],11);self.assertEqual(tuple(v[f] for f in ('top1_guaranteed','top5_guaranteed','covered','review_gate_passed')),expected)
    self.assertLessEqual(v['top1_guaranteed'],v['top5_guaranteed']);self.assertLessEqual(v['top5_guaranteed'],v['covered'])
   n=x[mode]['holdout']['noise_only'];self.assertEqual(n['n'],11);self.assertEqual(n['review_gate_passed'],0);self.assertIsNone(n['top1_guaranteed']);self.assertIsNone(n['top5_guaranteed'])
if __name__=='__main__':unittest.main()
