"""Full Hangul versioned projection lookup (review-only). No waveform storage."""
import hashlib,json,struct
from pathlib import Path
import numpy as np
from compact_token_v2 import PROJECTION,POPCOUNT,decode,encode,pack
MAGIC=b'WKPV2IDX'
def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def build_bits(engine):
    a=np.clip(engine.ref[0],-6,6).reshape(-1,288)/np.sqrt(288)
    b=np.clip(engine.ref[1],-6,6).reshape(-1,96)/np.sqrt(96)
    x=np.ascontiguousarray(np.concatenate((a,b),axis=1),dtype=np.float32)
    return np.packbits(x@PROJECTION>=0,axis=1)
def write_index(engine,db,path):
    bits=build_bits(engine)
    cp=np.asarray(engine.cp,dtype='<u2')
    if len(cp)!=11172 or list(cp)!=list(range(44032,55204)):raise ValueError('incomplete inventory')
    if bits.shape!=(11172,32):raise ValueError('wrong index shape')
    head={'version':'2','count':len(cp),'db_sha256':sha(db),'projection_sha256':hashlib.sha256(PROJECTION.tobytes()).hexdigest(),'codec':'=2. + base64url 256-bit packed signs','schema':'u16-le-codepoint array, then 32-byte token rows'}
    text=json.dumps(head,sort_keys=True,separators=(',',':')).encode('ascii')
    path.write_bytes(MAGIC+struct.pack('<I',len(text))+text+cp.tobytes()+bits.tobytes())
    return head,bits
class FullIndex:
    def __init__(self,path,expected_db_hash):
        b=Path(path).read_bytes();assert b[:8]==MAGIC
        n=struct.unpack('<I',b[8:12])[0];h=json.loads(b[12:12+n]);c=h['count']
        if h['version']!='2' or c!=11172 or h['db_sha256']!=expected_db_hash or h['projection_sha256']!=hashlib.sha256(PROJECTION.tobytes()).hexdigest():raise ValueError('wrong index version or reference hash')
        if len(b)!=12+n+c*34:raise ValueError('bad index length')
        self.cp=np.frombuffer(b,dtype='<u2',count=c,offset=12+n)
        self.bits=np.frombuffer(b,dtype=np.uint8,count=c*32,offset=12+n+2*c).reshape(c,32)
        if list(self.cp)!=list(range(44032,55204)):raise ValueError('bad codepoint inventory')
        self.header=h
    def hamming(self,t):
        q=decode(t);return POPCOUNT[np.bitwise_xor(self.bits,q)].sum(axis=1,dtype=np.int32)
    def shortlist(self,t,k=32):
        if not 1<=k<=len(self.cp):raise ValueError('bad shortlist')
        d=self.hamming(t);edge=np.partition(d,k-1)[k-1];return np.flatnonzero(d<=edge)
    def candidates(self,t,k=5):
        d=self.hamming(t);edge=np.partition(d,k-1)[k-1]
        return {'status':'REVIEW_ONLY','recognized':False,'candidates':[{'cp':int(self.cp[i]),'distance':int(d[i])} for i in np.flatnonzero(d<=edge)]}
