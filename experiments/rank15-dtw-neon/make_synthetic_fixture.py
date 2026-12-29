"""Usage: python make_synthetic_fixture.py CORE_DIR OUTPUT_FILE"""
import pathlib
import struct
import sys
import numpy as np
sys.path.insert(0,sys.argv[1])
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
with pathlib.Path(sys.argv[2]).open('wb') as f:
    f.write(struct.pack('<I',len(cases)))
    for q,refs in cases:
        f.write(struct.pack('<I',len(refs)))
        f.write(q.astype('<u2').tobytes())
        f.write(refs.astype('<u2').tobytes())
        f.write(core.dtw24_batch(q,refs).astype('<i4').tobytes())
print('generated 72 cases / 2556 synthetic expected distances')
