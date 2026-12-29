"""Differential across vector block/tail sizes and explicit scalar fallback."""
import argparse,pathlib,sys
import numpy as np
from simd_batch import SimdBatch,NativeBatch
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-representative-opt'))
from representative_optimizer import load_core

def check(ok,message):
    if not ok:raise AssertionError(message)

def main():
    p=argparse.ArgumentParser();p.add_argument('--core',required=True);p.add_argument('--baseline',required=True);p.add_argument('--library',required=True);p.add_argument('--expect-disabled',action='store_true');a=p.parse_args()
    core=load_core(a.core);native=NativeBatch(a.baseline);simd=SimdBatch(a.library);fallback=SimdBatch(a.library,True)
    if a.expect_disabled:check(not simd.has_avx2,'disabled build reports AVX2')
    else:print('runtime AVX2:',simd.has_avx2)
    rng=np.random.default_rng(3939);r=rng.integers(0,32768,(1024,24),dtype=np.uint16);q=np.arange(24,dtype=np.uint16);extras=np.stack([q,q,q[::-1],np.zeros(24,np.uint16),np.full(24,32767,np.uint16),np.resize([0,32767],24).astype(np.uint16)])
    r=np.concatenate((extras,r,extras));queries=np.concatenate((extras,r[6:22]));n=0
    for q in queries:
        for size in list(range(34))+[47,48,49,63,64,65,127,128,129,len(r)]:
            bank=r[:size];ref=native.dtw24_batch(q,bank);actual=simd.dtw24_batch(q,bank);fall=fallback.dtw24_batch(q,bank)
            check(np.array_equal(ref,actual) and np.array_equal(ref,fall),'distance mismatch');n+=size
            check(np.array_equal(np.argsort(actual,kind='stable'),np.argsort(ref,kind='stable')),'tie order')
        check(np.array_equal(core.dtw24_batch(q,r[::2]),simd.dtw24_batch(q,r[::2])),'Python/strided mismatch');n+=len(r[::2])
    for x,y in [(q.astype(np.int32),r),(q[:23],r),(q,r[:,:23]),(q,r.astype(np.int32)),(np.full(24,65535,np.uint16),r),(q,np.full((2,24),65535,np.uint16))]:
        try:simd.dtw24_batch(x,y)
        except ValueError:continue
        raise AssertionError('invalid input accepted')
    print('PASS',n,'synthetic comparisons, 0..33 and boundary/tail sizes, forced fallback, stable ties, inherited validation')
if __name__=='__main__':main()
