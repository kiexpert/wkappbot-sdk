"""Default: bundled exact receipts and isolated temp SQLite. Optional: exact full historical copies."""
from pathlib import Path
import json,sqlite3,copy,hashlib,unittest,os,tempfile
from unittest.mock import patch
import import_ko_isolated_metadata_v2 as importer
from import_ko_isolated_metadata_v2 import load_rows,run,BASE_SHA
from pool_candidate_contract import validate_row
import pool_ingest as pool
D=Path(__file__).resolve().parent
RECEIPTS=D/'korean-lingua-coda-v2'
FINAL_SHA='6e68f734fe7e4843011d1af14873f9727d8353352a0c5a8d7ca9b4117ae3ddd6'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def read_db(p):
    c=sqlite3.connect(p.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);c.row_factory=sqlite3.Row;return c
class Test(unittest.TestCase):
 def setUp(self):self.rows=load_rows(RECEIPTS)
 def test_actual_receipts(self):
  self.assertEqual(len(self.rows),44)
  for r in self.rows:validate_row(r)
 def test_malformed(self):
  muts=[('standard',True),('training_eligible',True),('confirmed',True),('auto_accept',True),('lexical_join_eligible',True),('verified_hit_increment',1),('interpreter_status','DONE'),('model_sha256','a'*64),('interpreter_exact_label_match',False),('source_group','Q1358146'),('source_record_id','invalid'),('source_record_id','Q1357738'),('source_manifest_sha256','wrong'),('record_proof_sha256','wrong'),('speaker_proof_sha256','wrong'),('source_metadata_version','unknown'),('sample_count',0),('independent_new_speaker',True),('source_held',True),('license','CC BY 4.0')]
  r0=self.rows[0]
  for k,v in muts:
   with self.subTest(k=k,v=v):
    r=copy.deepcopy(r0);e=json.loads(r['extra']);e[k]=v;r['extra']=json.dumps(e,ensure_ascii=False)
    self.assertRaises(ValueError,validate_row,r)
  for k,v in [('rate_observed',1.1),('canonical_id','bad'),('codepoint',123),('mode','whisper'),('frames_sha256','a'*64)]:
   with self.subTest(k=k,v=v):
    r=copy.deepcopy(r0);r[k]=v;self.assertRaises(ValueError,validate_row,r)
 def test_temp_fixture_insert_repeat_preserves_prior(self):
  with tempfile.TemporaryDirectory() as tmp:
   base=Path(tmp)/'fixture.sqlite';out=Path(tmp)/'must-not-create.sqlite'
   c=sqlite3.connect(base)
   try:
    c.executescript(pool.SCHEMA_SQL);c.execute('insert into pool_meta values (?,?)',('schema_version','rank15-pool-v1'));c.commit()
    # Test-only clean historical sentinel using an existing feature blob; never production data.
    prior=copy.deepcopy(self.rows[0]);prior.update(label='기',mode='normal',noise='clean',origin='TEST_FIXTURE',origin_row=1,codepoint=ord('기'),tags='["무노이즈"]',extra='{}')
    prior['sha256']=pool.sha_key(prior['lang'],prior['label'],prior['mode'],prior['noise'],prior['speed'],prior['stretch_kind'],prior['frames_sha256'],prior['origin'],prior['origin_row'])
    self.assertEqual(pool.insert_rows(c,[prior]),(1,0));before=c.execute('select * from tokens').fetchone();meta=c.execute('select * from pool_meta').fetchall()
    self.assertEqual(pool.insert_rows(c,self.rows),(44,0));self.assertEqual(pool.insert_rows(c,self.rows),(0,44))
    self.assertEqual(c.execute('select count(*) from tokens').fetchone(),(45,));self.assertEqual(c.execute('select * from tokens where id=1').fetchone(),before);self.assertEqual(c.execute('select * from pool_meta').fetchall(),meta)
    self.assertEqual(c.execute('pragma integrity_check').fetchone(),('ok',));self.assertEqual(c.execute('pragma foreign_key_check').fetchall(),[])
    c.row_factory=sqlite3.Row
    for row in c.execute("select * from tokens where noise='unknown'"):validate_row(dict(row))
   finally:c.close()
   # The production research importer must not accept an arbitrary fixture as its pinned base.
   self.assertRaises(ValueError,run,base,out,RECEIPTS);self.assertFalse(out.exists())
 def test_preflight_failure_closes_readonly_handle(self):
  with tempfile.TemporaryDirectory() as tmp:
   base=Path(tmp)/'fixture.sqlite';out=Path(tmp)/'out.sqlite'
   with sqlite3.connect(base) as c:
    c.executescript(pool.SCHEMA_SQL);c.execute('insert into pool_meta values (?,?)',('schema_version','rank15-pool-v1'))
   c.close() # sqlite context commits, not closes; explicit for Windows
   opened=[];original=importer.read_db
   def track(p):
    db=original(p);opened.append(db);return db
   with patch.object(importer,'BASE_SHA',sha(base)),patch.object(importer,'read_db',side_effect=track):
    with self.assertRaisesRegex(ValueError,'base count'):run(base,out,RECEIPTS)
   self.assertEqual(len(opened),1);self.assertFalse(out.exists())
   with self.assertRaises(sqlite3.ProgrammingError):opened[0].execute('select 1')
   base.unlink() # Windows must allow deletion after preflight failure.
 def test_optional_full_exact_copy(self):
  bp=os.environ.get('KO_META_V2_BASE');fp=os.environ.get('KO_META_V2_FINAL')
  if bp is None and fp is None:self.skipTest('exact full DB copies not bundled; set both KO_META_V2_BASE and KO_META_V2_FINAL')
  self.assertTrue(bp and fp,'set both KO_META_V2_BASE and KO_META_V2_FINAL')
  base=Path(bp);final=Path(fp);self.assertEqual(sha(base),BASE_SHA);self.assertEqual(sha(final),FINAL_SHA)
  a=read_db(base);b=read_db(final)
  try:
   self.assertEqual(a.execute('select count(*) from tokens').fetchone()[0],118098)
   self.assertEqual(b.execute('select count(*) from tokens').fetchone()[0],118142)
   mx=a.execute('select max(id) from tokens').fetchone()[0]
   prior=0
   for x,y in zip(a.execute('select * from tokens order by id'),b.execute('select * from tokens where id<=? order by id',(mx,)),strict=True):
    self.assertEqual(tuple(x),tuple(y));prior+=1
   self.assertEqual(prior,118098)
   self.assertEqual([tuple(x)for x in a.execute('select * from pool_meta order by key')],[tuple(x)for x in b.execute('select * from pool_meta order by key')])
   n=0
   for r in a.execute("select * from tokens where noise='unknown'"):validate_row(dict(r));n+=1
   self.assertEqual(n,3523)
   new=0
   for r in b.execute("select * from tokens where json_extract(extra,'$.source_metadata_version')='commons-metadata-only-v2'"):
    validate_row(dict(r));self.assertGreater(r['id'],mx);new+=1
   self.assertEqual(new,44)
   self.assertEqual(b.execute('pragma integrity_check').fetchone()[0],'ok');self.assertEqual(b.execute('pragma foreign_key_check').fetchall(),[])
  finally:a.close();b.close()
  self.assertRaises(ValueError,run,base,final,RECEIPTS)
  self.assertEqual(sha(base),BASE_SHA);self.assertEqual(sha(final),FINAL_SHA)
if __name__=='__main__':unittest.main()
