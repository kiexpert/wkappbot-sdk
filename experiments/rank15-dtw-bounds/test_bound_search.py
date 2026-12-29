"""Usage: python test_bound_search.py BOUND_LIBRARY SCORER_MODULE_DIR SCORER_LIBRARY CORE_DIR"""
import sys
import numpy as np
from bound_search import BoundSearch
sys.path.insert(0, sys.argv[2])
from native_batch import NativeBatch
sys.path.insert(0, sys.argv[4])
import rank15_core as core

def test():
    rng = np.random.default_rng(812734)
    scorer = NativeBatch(sys.argv[3])
    valid = np.array([i for i in range(32768) if core.valid_code(i)], dtype=np.uint16)
    cases = []
    for i in range(100):
        q = rng.choice(valid, size=24)
        r = rng.choice(valid, size=(48,24))
        r[0]=q; r[1]=q; r[2]=np.roll(q,4);r[3]=np.roll(q,-4)
        r[4]=q[0];r[5]=valid[np.argmax(core.POPCOUNT[q[0]^valid])]
        cases.append((q,r))
    for i in range(16):
        q = np.repeat(valid[i],24)
        r = np.repeat(valid[i:i+48,None],24,axis=1)
        r[0,23]=valid[i+100];r[1,0]=valid[i+100]
        cases.append((q,r))
    for q,refs in cases:
        search = BoundSearch(sys.argv[1], scorer, refs)
        d = core.dtw24_batch(q, refs)
        # Changes to caller's reference array cannot invalidate cached envelopes.
        refs[:] = valid[0]
        for method in ('full','strong','envelope'):
            value, ids, scored = search.nearest(q, method)
            assert value == int(d.min())
            assert np.array_equal(ids,np.flatnonzero(d==d.min()))
            assert len(ids)<=scored<=len(d)
    empty=BoundSearch(sys.argv[1],scorer,np.empty((0,24),np.uint16))
    assert empty.nearest(q,'envelope')[0] is None
    for bad in (q.astype(np.int32),q[:23],np.full(24,32768,np.uint16)):
        try: empty.nearest(bad,'strong')
        except ValueError: pass
        else: raise AssertionError('invalid query accepted')
    for bad in (np.zeros((2,24),np.int32),np.zeros((2,23),np.uint16),np.full((2,24),65535,np.uint16)):
        try: BoundSearch(sys.argv[1],scorer,bad)
        except ValueError: pass
        else: raise AssertionError('invalid bank accepted')
    try: empty.nearest(q,'bad')
    except ValueError: pass
    else: raise AssertionError('invalid method accepted')
    print('PASS: 116 adversarial cases, 5568 comparisons, exact score and all ties; invalid shapes/ranges/method, snapshot stability, empty bank')
if __name__=='__main__': test()
