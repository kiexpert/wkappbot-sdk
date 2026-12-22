import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('-h','--help') else 2)
    del sys.argv[1]
import unittest
from score import *
class Test(unittest.TestCase):
 def test_bounds_and_hash(self):
  d=json.loads(Path("inputs.json").read_text());self.assertEqual(len(d["entries"]),12)
  self.assertEqual(sum(e["bytes"] for e in d["entries"]),10752000)
  for e in d["entries"]:
   p=ROOT/f"span{e['span']}-ch{e['ch']}.pcm";self.assertEqual(sha(p.read_bytes()),e["sha256"])
  for a,b in d["calibration"]:
   for c,f in d["test"]:self.assertTrue(b<=c or a>=f)
 def test_proxy_misses(self):
  y=np.zeros((6,4),bool);y[1:4,0]=True;h=np.zeros_like(y)
  r=score(y,h);self.assertEqual(r["missed_onsets"],1);self.assertIsNone(r["conditional_median_delay_s"])
  h[2,0]=True;r=score(y,h);self.assertEqual(r["conditional_median_delay_s"],.4)
 def test_collision_and_real_results(self):
  d=json.loads(Path("results.json").read_text());self.assertEqual(d["distinct"],[False,True,False,False])
  self.assertEqual([c["reference_overlap_frames"] for c in d["cases"]],[37,22])
  self.assertEqual(d["cases"][1]["candidate"]["missed_onsets"],16)
if __name__=="__main__":unittest.main()
