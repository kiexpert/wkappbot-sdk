import copy,os,tempfile,unittest
from pathlib import Path
import sidecar as s
import original_artifact as a
class SafeProof(unittest.TestCase):
 def test_pool_small(self):self.assertEqual(s.pool_pack([0x76543210]),bytes([0x10,0x32,0x54,0x76])+bytes(92))
 def test_pool_groups(self):self.assertEqual(s.pool_pack([0x11111111,0x22222222,0x33333333]+[0]*22)[:8],bytes([0x22]*4+[0x33]*4))
 def test_empty(self):
  with self.assertRaises(ValueError):s.pool_pack([])
 def test_actual_original_and_mismatch(self):
  path=Path(os.environ['ORIGINAL_SYNTHETIC_DB']);d=s.load_original(path);self.assertEqual(len(d),2640)
  with tempfile.TemporaryDirectory() as tmp:
   wrong=Path(tmp)/'bad.sqlite';wrong.write_bytes(path.read_bytes()[:-1]+b'X');self.assertRaises(ValueError,s.load_original,wrong)
 def test_artifact_provenance(self):
  m={'id':a.ARTIFACT,'name':a.NAME,'expired':False,'size_in_bytes':358664,'digest':'sha256:'+s.ARCHIVE,'workflow_run':{'id':a.RUN,'repository_id':a.REPO,'head_repository_id':a.REPO,'head_sha':a.HEAD}}
  a.verify_metadata(m)
  for field,bad in [('expired',True),('id',0),('digest','bad'),('size_in_bytes',1)]:
   x=copy.deepcopy(m);x[field]=bad;self.assertRaises(ValueError,a.verify_metadata,x)
  for field,bad in [('id',0),('head_sha','bad'),('repository_id',0),('head_repository_id',0)]:
   x=copy.deepcopy(m);x['workflow_run'][field]=bad;self.assertRaises(ValueError,a.verify_metadata,x)
 def test_row_attestation_rejects_changed_digest_acceptance(self):
  allow=s.load_original(Path(os.environ['ORIGINAL_SYNTHETIC_DB']));cid,m,r,bh,ph,rh,bn,n,rank=next(iter(allow.values()))
  # Numeric fixture, never persisted or represented as actual feature.
  b=bytes(96);row=[cid,m,r,ph,rh,s.VERSION,n,len(rank)//2,b,s.sha(b),'SYNTHETIC_NATIVE_PARITY',0];s.validate_row(row,allow)
  for idx,bad in ((3,'0'*64),(4,'0'*64),(5,'0'*64),(6,n+1),(8,b'x'),(9,'0'*64),(11,1)):
   x=row.copy();x[idx]=bad;self.assertRaises(ValueError,s.validate_row,x,allow)
if __name__=='__main__':unittest.main()
