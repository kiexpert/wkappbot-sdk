"""Construct spatial stereo fixtures from public 16k mono speech. No user audio."""
import argparse,json,wave,hashlib
from pathlib import Path
import numpy as np
p=argparse.ArgumentParser();p.add_argument("wav");p.add_argument("out");args=p.parse_args()
src=Path(args.wav);out=Path(args.out);out.mkdir(parents=True,exist_ok=True)
with wave.open(str(src)) as w:
    assert (w.getframerate(),w.getnchannels(),w.getsampwidth())==(16000,1,2)
    x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(float)/32768
a=x[16000:64000];b=x[8*16000:11*16000]
assert len(a)==len(b)==48000
rng=np.random.default_rng(123)
def shift(x,n):
    y=np.zeros_like(x)
    if n>0:y[n:]=x[:-n]
    elif n<0:y[:n]=x[-n:]
    else:y=x.copy()
    return y
def noise(x,db):return x+rng.normal(0,np.sqrt(np.mean(x*x))*10**(-db/20),len(x))
def save(name,left,right,truth):
    pcm=np.stack((left,right),axis=1)
    peak=np.max(np.abs(pcm))
    if peak>.97:pcm*=.97/peak
    (out/(name+".pcm")).write_bytes(np.rint(pcm*32767).astype('<i2').tobytes())
    print(json.dumps(dict(case=name,truth=truth)))
l=a+b;r=shift(a,4)+shift(b,-4)
print(json.dumps(dict(source_sha256=hashlib.sha256(src.read_bytes()).hexdigest())))
save('left',a,shift(a,4),[4]);save('right',b,shift(b,-4),[-4])
save('noise15',noise(a,15),noise(shift(a,4),15),[4])
save('overlap',l,r,[4,-4])
save('overlap_noise15',noise(l,15),noise(r,15),[4,-4])
save('overlap_weak',a+.25*b,shift(a,4)+.25*shift(b,-4),[4,-4])
save('single_echo',a+.35*shift(a,80),shift(a,4)+.35*shift(a,76),[4])
save('overlap_echo',l+.25*shift(l,80),r+.25*shift(l,75),[4,-4])
save('zero_lag',noise(a,25),noise(a,25),[])
save('duplicate',a,a,[]);save('dead_channel',a,np.zeros_like(a),[])
save('independent',a,b,[])
# Strong short reflection (single source, competing spatial path), intentionally hard.
save('single_strong_echo',a+.9*shift(a,20),shift(a,4)+.9*shift(a,16),[4])
# Two spatial sources alternating, never intentionally overlapping.
mask=(np.arange(len(a))//2048)%2==0
alt_a=a*mask;alt_b=b*~mask
save('alternating',alt_a+alt_b,shift(alt_a,4)+shift(alt_b,-4),[4,-4])
