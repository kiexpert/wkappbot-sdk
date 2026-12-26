import os,tempfile,unittest
from pathlib import Path
import benchmark as b
class PublicFixtureProof(unittest.TestCase):
 def test_actual_public_source(self):
  p=Path(os.environ['PUBLIC_TREND_MD']);labels=b.public_labels(p);self.assertEqual(len(labels),16);self.assertEqual(len({i for i,*_ in labels}),16)
  with tempfile.TemporaryDirectory() as d:
   bad=Path(d)/'wrong.md';bad.write_bytes(p.read_bytes()[:-1]);self.assertRaises(AssertionError,b.public_labels,bad)
 def test_scoring(self):
  self.assertEqual(b.norm(' GIT-Lab! '),'git lab');self.assertEqual(b.ed('abc','ac'),1);self.assertEqual(b.ed([],['a','b']),2)
  r={'text':'서버','mode':'normal','rate':'1','language':'ko'};x=b.summary([(r,'',0),(r,'서버',0)])['all'];self.assertEqual((x['n'],x['abstain'],x['exact'],x['CER']), (2,1,1,.5))
if __name__=='__main__':unittest.main()
