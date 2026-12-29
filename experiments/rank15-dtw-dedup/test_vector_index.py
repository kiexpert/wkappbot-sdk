"""Usage: python test_vector_index.py SCORER_DIR SCORER_LIBRARY CORE_DIR"""
import pathlib,shutil,subprocess,sys,tempfile
try:
    import numpy as np
    from vector_index import VectorIndex
except ImportError as error:
    # Run as a script without an optional module: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name not in ('numpy',):
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
arguments=sys.argv[1:]
if not arguments:
    # No arguments: build the scorer from the sibling source in a temporary folder.
    compiler=shutil.which('g++')
    if not compiler:
        print('SKIP: missing compiler g++')
        raise SystemExit(0)
    experiments=pathlib.Path(__file__).resolve().parent.parent
    build=tempfile.TemporaryDirectory()
    library=str(pathlib.Path(build.name)/'libdtw24.so')
    subprocess.run([compiler,'-std=c++20','-O3','-fPIC','-shared','-Wall','-Wextra','-Werror',str(experiments/'rank15-dtw-native'/'dtw24_native.cpp'),'-o',library],check=True)
    arguments=[str(experiments/'rank15-dtw-native'),library,str(experiments/'rank15-expansion')]
sys.path.insert(0,arguments[0])
from native_batch import NativeBatch
sys.path.insert(0,arguments[2])
import rank15_core as core
score=NativeBatch(arguments[1])
rng=np.random.default_rng(42)
valid=np.array([i for i in range(32768) if core.valid_code(i)],np.uint16)
q=rng.choice(valid,24)
base=rng.choice(valid,(100,24))
base[0]=q;base[1]=q
for refs in (np.empty((0,24),np.uint16),base.copy(),np.repeat(base[:1],100,axis=0),base[np.tile(np.arange(20),5)]):
 expected=core.dtw24_batch(q,refs)
 index=VectorIndex(score,refs,4096)
 orig=refs.copy()
 refs[:]=valid[0]
 for repeat in range(3):
  d=index.dtw24_batch(q)
  assert np.array_equal(d,expected)
  if len(d):d[0]=-100
 assert index.cache_bytes<=4096
 assert np.array_equal(index.unique[index.inverse],orig)
 if len(orig):assert index.hits>=2
 # Exact byte key, no reliance on hash equality; altered query invalidates cache.
 q2=q.copy();q2[0]=valid[(np.where(valid==q[0])[0][0]+1)%len(valid)]
 assert np.array_equal(index.dtw24_batch(q2),core.dtw24_batch(q2,orig))
 index.clear_cache();assert index.cache_bytes==0
# many distinct queries force LRU eviction, exact scores and no growth
index=VectorIndex(score,base,4096)
for _ in range(200):
 query=rng.choice(valid,24)
 assert np.array_equal(index.dtw24_batch(query),core.dtw24_batch(query,base))
 assert index.cache_bytes<=4096
assert len(index.cache)<200
for refs in (base.astype(np.int32),base[:,:23],np.full_like(base,32768)):
 try:VectorIndex(score,refs)
 except ValueError:pass
 else:raise AssertionError('invalid references')
for query in (q.astype(np.int32),q[:23],np.full(24,65535,np.uint16)):
 try:index.dtw24_batch(query)
 except ValueError:pass
 else:raise AssertionError('invalid query')
print('PASS: empty, duplicate/no duplicate, all tied, input mutation, output mutation, exact key, LRU, invalid shape/range')
