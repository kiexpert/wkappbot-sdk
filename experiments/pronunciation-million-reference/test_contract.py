import hashlib,json,sqlite3,tempfile,unittest
from pathlib import Path
from runner import SCHEMA,ids,source_id,VERSION,RANK_SHA,ONSET_SHA,EXTRACT_SHA,ESPEAK_SHA
from catalog import aggregate,verify_previous,verify_feature_core
from recipe_plan import N,QUALIFICATION_RESIDUES,qualification_slots
class Contract(unittest.TestCase):
 def fixture(self,root,kind='valid'):
  p=root/'x.sqlite';d=sqlite3.connect(p);d.executescript(SCHEMA)
  m={'partition':'residue-v2','planned_full_shard':'not_applicable','schema':VERSION,'source_id':source_id(),'stage':'smoke','shard':'0','rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'engine_sha':ESPEAK_SHA,'extract_binary_sha':'a'*64,'review_only':'true','raw_output':'0','promotion':'0','total_wall_s':'1.6'}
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
  self.assertEqual(sum(map(len,a)),N);self.assertEqual(min(map(min,a)),0);self.assertEqual(max(map(max,a)),N-1)
  self.assertTrue(all(all(x%256==j for x in v) for j,v in enumerate(a)))
  q=[x for j in range(4) for x in ids('qualification',j)]
  self.assertEqual([len(ids('qualification',j)) for j in range(4)],[4365,4364,4364,4364])
  self.assertEqual(len(q),len(set(q)));self.assertEqual(len(q),17457)
  self.assertEqual({x//100 for x in q},set(range(11172)));self.assertEqual({x%100 for x in q},set(range(100)))
  self.assertEqual([ids('qualification',j) for j in range(4)],[ids('full',j) for j in QUALIFICATION_RESIDUES])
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
 def test_frozen_core_and_predecessor(self):
  root=Path(__file__).resolve().parent
  verify_feature_core(root)
  verify_previous('qualification',root/'qualification-pilot-manifest.json')
  with tempfile.TemporaryDirectory() as t:
   p=Path(t)/'fake.json';p.write_bytes((root/'qualification-pilot-manifest.json').read_bytes()+b' ')
   with self.assertRaises(ValueError):verify_previous('qualification',p)
   fake=Path(t)/'source';fake.mkdir()
   for n in ('runner.py','synth.mjs','Extract.kt','Rank15BandOnset.kt'): (fake/n).write_bytes((root/n).read_bytes())
   (fake/'runner.py').write_text((fake/'runner.py').read_text().replace('return rank+packed.tobytes()','return rank+b"bad"'))
   with self.assertRaises(ValueError):verify_feature_core(fake)
 def test_qualification_low_yield_retained(self):
  with tempfile.TemporaryDirectory() as t:
   root=Path(t);src=root/'in';src.mkdir()
   for j in range(4):
    d=sqlite3.connect(src/f'q-{j}.sqlite');d.executescript(SCHEMA)
    m={'partition':'residue-v2','planned_full_shard':str(QUALIFICATION_RESIDUES[j]),'schema':VERSION,'source_id':source_id(),'stage':'qualification','shard':str(j),'rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'engine_sha':ESPEAK_SHA,'extract_binary_sha':'a'*64,'review_only':'true','raw_output':'0','promotion':'0','total_wall_s':'100'}
    d.executemany('INSERT INTO metadata VALUES (?,?)',m.items())
    for slot in ids('qualification',j):
     if slot%3==0:
      d.execute('INSERT INTO attempt VALUES (?,?,?,?,?,?,?,?)',(slot,0xac00+slot//100,slot%100,'no_rank',None,None,None,None));continue
     h=hashlib.sha256(str(slot).encode()).hexdigest();data=bytes.fromhex(h)*6;f=hashlib.sha256(data).hexdigest()
     d.execute('INSERT INTO feature VALUES (?,?)',(f,data));d.execute('INSERT INTO attempt VALUES (?,?,?,?,?,?,?,?)',(slot,0xac00+slot//100,slot%100,'ok',h,f,12000,22050))
    d.commit();d.close()
   z=aggregate('qualification',src,root/'done')
   self.assertEqual(z['attempted'],17457);self.assertEqual(z['labels_attempted'],11172);self.assertEqual(z['recipes_attempted'],100)
   self.assertEqual([len(z['dimensions'][k]) for k in ('initial','vowel','final','voice','speed','pitch')],[19,21,28,4,5,5])
   self.assertFalse(z['quality_gate']);self.assertTrue((root/'done/catalog.sqlite').exists());self.assertGreater(z['status_counts']['no_rank'],0)
   self.assertEqual(z['promotion'],0);self.assertFalse(z['million_unique_observations_achieved'])
if __name__=='__main__':unittest.main()
