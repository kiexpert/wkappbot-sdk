"""Usage: python make_synthetic_fixture.py CORE_DIR OUTPUT_FILE
With no arguments: write the fixture to a temporary folder, build test_neon.cpp and run it."""
import pathlib
import shutil
import struct
import subprocess
import sys
import tempfile
try:
    import numpy as np
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
arguments=sys.argv[1:]
work=None
if not arguments:
    compiler=shutil.which('g++')
    if not compiler:
        print('SKIP: missing compiler g++')
        raise SystemExit(0)
    here=pathlib.Path(__file__).resolve().parent
    work=tempfile.TemporaryDirectory()
    arguments=[str(here.parent/'rank15-expansion'),str(pathlib.Path(work.name)/'fixture.bin')]
sys.path.insert(0,arguments[0])
import rank15_core as core
rng=np.random.default_rng(15687)
valid=np.array([i for i in range(32768) if core.valid_code(i)],np.uint16)
cases=[]
for n in range(72):
    q=rng.choice(valid,24);refs=rng.choice(valid,(n,24))
    if n:refs[0]=q
    if n>1:refs[1]=q
    if n>2:refs[2]=np.roll(q,4)
    if n>3:refs[3]=np.roll(q,-4)
    if n>4:refs[4]=q[0]
    if n>5:refs[5]=valid[np.argmax(core.POPCOUNT[q[0]^valid])]
    cases.append((q,refs))
with pathlib.Path(arguments[1]).open('wb') as f:
    f.write(struct.pack('<I',len(cases)))
    for q,refs in cases:
        f.write(struct.pack('<I',len(refs)))
        f.write(q.astype('<u2').tobytes())
        f.write(refs.astype('<u2').tobytes())
        f.write(core.dtw24_batch(q,refs).astype('<i4').tobytes())
print('generated 72 cases / 2556 synthetic expected distances')
if work:
    test=str(pathlib.Path(work.name)/'test_neon')
    subprocess.run([compiler,'-std=c++20','-O3','-Wall','-Wextra','-Werror',str(here.parent/'rank15-dtw-native'/'dtw24_native.cpp'),str(here/'dtw24_neon.cpp'),str(here/'test_neon.cpp'),'-o',test],check=True)
    with open(arguments[1],'rb') as fixture:
        subprocess.run([test],stdin=fixture,check=True)
