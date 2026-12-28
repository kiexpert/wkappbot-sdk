import hashlib,json,struct,tempfile
from pathlib import Path
import numpy as np
from full_compact_index import FullIndex,MAGIC,sha
from compact_token_v2 import PROJECTION,encode
with tempfile.TemporaryDirectory() as td:
 p=Path(td)/'fixture.idx';db='a'*64
 header=json.dumps({'version':'2','count':11172,'db_sha256':db,'projection_sha256':hashlib.sha256(PROJECTION.tobytes()).hexdigest()}).encode('ascii')
 cp=np.arange(44032,55204,dtype='<u2');bits=np.zeros((11172,32),dtype=np.uint8)
 bits[:,0]=(cp%256).astype(np.uint8)
 p.write_bytes(MAGIC+struct.pack('<I',len(header))+header+cp.tobytes()+bits.tobytes())
 h=sha(p);x=FullIndex(p,db,h)
 r=x.candidates(encode(bits[0]),db,5)
 assert r['recognized'] is False and r['candidates'][0]['cp']==44032 and len(r['candidates'])>5
 for f in [lambda:FullIndex(p,'b'*64,h),lambda:FullIndex(p,db,'0'*64),lambda:x.candidates(encode(bits[0]),'b'*64),lambda:x.candidates(encode(bits[0]),db,0)]:
  try:f()
  except ValueError:pass
  else:raise AssertionError('invalid lookup accepted')
 print('full index provenance, canonical cp, tie retention, mismatch tests PASS')
