"""Exact differential: synthetic full-domain and adversarial ties, no data mutations."""
import argparse,pathlib,sys
import numpy as np
from native_batch import NativeBatch

sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-representative-opt'))
from representative_optimizer import load_core

def require(ok,message):
    if not ok: raise AssertionError(message)

def main():
    p=argparse.ArgumentParser();p.add_argument('--core',required=True);p.add_argument('--library',required=True);a=p.parse_args()
    core=load_core(a.core);n=NativeBatch(a.library);rng=np.random.default_rng(1838)
    rows=rng.integers(0,32768,(1024,24),dtype=np.uint16)
    q=np.arange(24,dtype=np.uint16)
    extras=np.stack([np.zeros(24,np.uint16),np.full(24,32767,np.uint16),q,q[::-1],q,np.resize(np.array([0,32767],np.uint16),24)])
    rows=np.concatenate((rows,extras));queries=np.concatenate((rows[:32],extras));comparisons=0
    for q in queries:
        expected=core.dtw24_batch(q,rows);actual=n.dtw24_batch(q,rows)
        require(np.array_equal(expected,actual),'score mismatch'); comparisons+=len(rows)
        require(np.array_equal(np.argsort(expected,kind='stable'),np.argsort(actual,kind='stable')),'tie/order mismatch')
        scalar=np.array([core.dtw24_scalar(q,r) for r in rows[-6:]])
        require(np.array_equal(scalar,actual[-6:]),'scalar mismatch')
    require(n.dtw24_batch(q,rows[:0]).shape==(0,),'empty')
    require(np.array_equal(n.dtw24_batch(q,rows[::2]),core.dtw24_batch(q,rows[::2])),'strided refs')
    for x,y in [(q.astype(np.int32),rows),(q[:23],rows),(q,rows[:,:23]),(q,rows.astype(np.int32)),(np.full(24,65535,np.uint16),rows),(q,np.full((2,24),65535,np.uint16))]:
        try:n.dtw24_batch(x,y)
        except ValueError:continue
        raise AssertionError('bad input accepted')
    print('PASS',comparisons,'synthetic pair scores, stable ranking/duplicates, scalar checks, empty, strided and six invalid inputs')
if __name__=='__main__':main()
