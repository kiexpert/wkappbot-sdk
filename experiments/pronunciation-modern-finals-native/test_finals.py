import finals as f,unittest,tempfile,json
from types import SimpleNamespace
from pathlib import Path
class Tests(unittest.TestCase):
 def test_partition(self):
  seen=set()
  for batch in ('1-9','10-18','19-27'):
   for unit in f.units(batch):
    for mode in f.b.MODES:
     k=f.expected(batch,unit,mode);self.assertFalse(seen&k);seen|=k
  self.assertEqual(sum(x[3]=='REFERENCE' for x in seen),64638);self.assertEqual(sum(x[3]=='HOLDOUT' for x in seen),756);self.assertEqual(len({x[0] for x in seen}),10773)
  self.assertTrue(all((x[0]-0xac00)%28 for x in seen));self.assertEqual(len({x[0] for x in seen}|{ord(x) for x in f.b.CV}),11172)
 def test_smoke(self):
  k=f.expected('smoke',0,'normal');self.assertEqual(len(k),108);self.assertEqual(len({(x[0]-0xac00)%28 for x in k}),27)
 def test_atomic_validated_resume_and_corruption(self):
  k={(0xac01,'normal','1','REFERENCE')};rb=b'\x01\x00';on=bytes(96);r=(0xac01,'normal','1','REFERENCE','0'*64,'1'*64,512,rb,f.b.sha(rb),on,f.b.sha(on),0)
  with tempfile.TemporaryDirectory() as t:
   p=Path(t)/'test.sqlite';f.write(p,[r],'test',k);self.assertEqual(f.read(p,'test',k),[r]);self.assertRaises(AssertionError,f.write,p,[r],'test',k);self.assertRaises(AssertionError,f.read,p,'wrong',k);self.assertRaises(AssertionError,f.read,p,'test',set());self.assertRaises(AssertionError,f.validate_rows,[r[:-1]+(1,)],k)
 def test_smoke_aggregate_and_missing_shard(self):
  with tempfile.TemporaryDirectory() as t:
   d=Path(t);rb=b'\x01\x00';on=bytes(96)
   for m in f.b.MODES:
    k=f.expected('smoke',0,m);rows=[(*x,'0'*64,f.b.sha(str(x).encode()),512,rb,f.b.sha(rb),on,f.b.sha(on),0) for x in k];f.write(d/f'final-0-{m}.sqlite',rows,f.scope('smoke',0,m),k)
   q=SimpleNamespace(batch='smoke',input=d,output=d/'output.sqlite',report=d/'report.json');f.aggregate(q);r=json.loads(q.report.read_text());self.assertEqual((r['references'],r['holdout'],r['covered_labels']),(162,54,27));self.assertFalse(r['complete_modern_Hangul']);(d/'final-0-normal.sqlite').unlink();self.assertRaises(AssertionError,f.aggregate,q)
if __name__=='__main__':unittest.main()
