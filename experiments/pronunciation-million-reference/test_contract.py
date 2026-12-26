import hashlib,json,sqlite3,tempfile,unittest
from pathlib import Path
from runner import SCHEMA,ids,source_id,VERSION,RANK_SHA,ONSET_SHA,EXTRACT_SHA,ESPEAK_SHA
from catalog import aggregate,verify_previous
class Contract(unittest.TestCase):
 def fixture(self,root,kind='valid'):
  p=root/'x.sqlite';d=sqlite3.connect(p);d.executescript(SCHEMA)
  m={'schema':VERSION,'source_id':source_id(),'stage':'smoke','shard':'0','rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'engine_sha':ESPEAK_SHA,'extract_binary_sha':'a'*64,'review_only':'true','raw_output':'0','promotion':'0','total_wall_s':'1.6'}
  if kind=='source':m['source_id']='bad'
  d.executemany('INSERT INTO metadata VALUES (?,?)',m.items())
  slots=ids('smoke',0)
  if kind=='missing':slots=slots[:-1]
  for o,i in enumerate(slots):
   value=bytes([0 if kind in ('duplicate','ambiguous') and o<2 else o])*192
   h=hashlib.sha256(value).hexdigest();pcm=hashlib.sha256(bytes([0 if kind in ('duplicate','conflict') and o<2 else o])).hexdigest()
   d.execute('INSERT OR IGNORE INTO feature VALUES (?,?)',(h,value))
   if kind=='corrupt' and o==0:d.execute('UPDATE feature SET data=? WHERE hash=?',(bytes([255])*192,h))
   d.execute('INSERT INTO attempt VALUES (?,?,?,?,?,?,?,?)',(i,0xac00+i//100,i%100,'ok',pcm,h,12000,22050))
  d.commit();d.close();return p
 def test_plan_coverage(self):
  a=[ids('full',i) for i in range(256)]
  self.assertEqual(sum(map(len,a)),1117200);self.assertEqual(a[0][0],0);self.assertEqual(a[-1][-1],1117199)
  self.assertTrue(all(x[-1]+1==y[0] for x,y in zip(a,a[1:])))
  p=[z for j in range(4) for z in ids('pilot',j)];self.assertEqual(set(x%100 for x in p),set(range(100)));self.assertEqual(len(set(x//100 for x in p)),1)
  self.assertFalse(set(p)&set(ids('smoke',0)))
 def test_valid_stage_and_previous(self):
  with tempfile.TemporaryDirectory() as t:
   r=Path(t);self.fixture(r);z=aggregate('smoke',r,r/'done');self.assertTrue(z['quality_gate']);self.assertEqual(z['unique_successful_pcm'],8);verify_previous('pilot',r/'done/manifest.json')
 def test_duplicate_and_cross_label(self):
  with tempfile.TemporaryDirectory() as t:
   r=Path(t);self.fixture(r,'duplicate');z=aggregate('smoke',r,r/'done');self.assertEqual(z['unique_successful_pcm'],7);self.assertEqual(z['unique_features'],7);self.assertEqual(z['ambiguous_cross_label_pcm'],1);self.assertEqual(z['ambiguous_cross_label_features'],1)
 def test_invalid(self):
  for k in ['source','missing','corrupt','conflict']:
   with self.subTest(k=k),tempfile.TemporaryDirectory() as t:
    r=Path(t);self.fixture(r,k)
    with self.assertRaises(ValueError):aggregate('smoke',r,r/'done')
 def test_false_predecessor(self):
  with tempfile.TemporaryDirectory() as t:
   r=Path(t);self.fixture(r);z=aggregate('smoke',r,r/'done')
   z['quality_gate']=False;p=r/'fake.json';p.write_text(json.dumps(z))
   with self.assertRaises(ValueError):verify_previous('pilot',p)
   z['quality_gate']=True;z['unique_features']=0;p.write_text(json.dumps(z))
   with self.assertRaises(ValueError):verify_previous('pilot',p)
if __name__=='__main__':unittest.main()
