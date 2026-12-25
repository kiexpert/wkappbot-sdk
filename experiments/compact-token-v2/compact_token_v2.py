"""Versioned compact projection token: approximate candidate lookup only.
Reference statistics from synthetic candidates; never embed PCM or identity.
"""
import base64, hashlib, json, struct
import numpy as np
PREFIX='=2.'
BITS=256
DIM=384
# Deterministic ±1 random projection. SHA256 hash-derived signs avoid RNG version drift.
def projection():
    b=b''.join(hashlib.sha256(b'WK-PHONETIC-V2:'+struct.pack('>I',i)).digest() for i in range((BITS*DIM+255)//256))
    x=np.unpackbits(np.frombuffer(b,dtype=np.uint8))[:BITS*DIM].reshape(DIM,BITS)
    return np.ascontiguousarray((x.astype(np.float32)*2-1)/np.sqrt(DIM))
PROJECTION=projection()
POPCOUNT=np.array([i.bit_count() for i in range(256)],dtype=np.uint8)
def pack(q):
    # Equal total weight for temporal and robust landmark components.
    if len(q)!=2 or q[0].shape!=(24,12) or q[1].shape!=(8,12) or not all(np.isfinite(v).all() for v in q):raise ValueError('bad features')
    x=np.concatenate((np.clip(q[0].reshape(-1),-6,6)/np.sqrt(288),
                      np.clip(q[1].reshape(-1),-6,6)/np.sqrt(96))).astype(np.float32)
    if x.shape!=(DIM,) or not np.isfinite(x).all(): raise ValueError('bad features')
    return np.packbits(x@PROJECTION>=0)
def encode(bits):
    if bits.shape!=(32,) or bits.dtype!=np.uint8:raise ValueError('bad token')
    return PREFIX+base64.urlsafe_b64encode(bits.tobytes()).decode().rstrip('=')
def decode(token):
    if not token.startswith(PREFIX):raise ValueError('unknown token version')
    raw=token[len(PREFIX):]
    if len(raw)!=43:raise ValueError('bad token length')
    b=base64.b64decode(raw+'=',altchars=b'-_',validate=True)
    if len(b)!=32:raise ValueError('bad token length')
    out=np.frombuffer(b,dtype=np.uint8)
    if encode(out)!=token:raise ValueError('noncanonical token')
    return out
class CompactSearch:
    def __init__(self,engine,index_id):
        if len(index_id)!=64 or any(c not in '0123456789abcdef' for c in index_id):raise ValueError('index_id must be exact reference SHA256')
        self.e=engine
        self.index_id=index_id
        # These are normalized stable reference medians, not real-human learned templates.
        self.bits=np.stack([pack((v,l)) for v,l in zip(engine.ref[0],engine.ref[1])])
        self.tokens=[encode(x) for x in self.bits]
    def hamming(self,token):
        p=decode(token)
        return POPCOUNT[np.bitwise_xor(self.bits,p)].sum(axis=1,dtype=np.int32)
    def shortlist(self,token,k=32):
        if not 1<=k<=len(self.bits):raise ValueError('bad shortlist')
        distance=self.hamming(token)
        edge=np.partition(distance,k-1)[k-1]
        return np.flatnonzero(distance<=edge)
    def rerank(self,q,token,k=32):
        ids=self.shortlist(token,k)
        scores=.65*self.e.dist(0,q[0],ids)+.35*self.e.dist(1,q[1],ids)
        order=np.lexsort((self.e.cp[ids],scores))
        return ids[order],scores[order]
    def candidates(self,token,index_id,k=5):
        if index_id!=self.index_id:raise ValueError('reference index mismatch')
        if not 1<=k<=len(self.bits):raise ValueError('bad top k')
        d=self.hamming(token)
        edge=np.partition(d,k-1)[k-1]
        ids=np.flatnonzero(d<=edge)
        ids=ids[np.lexsort((self.e.cp[ids],d[ids]))]
        return {'status':'REVIEW_ONLY','recognized':False,'index_id':self.index_id,'candidates':[{'text':self.e.labels[i],'distance':int(d[i])} for i in ids]}
