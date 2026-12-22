if __name__ == '__main__':
    print('Library module; run coupled.py --run or test_coupled.py --run.')
    raise SystemExit(0)
import numpy as np
from recurrence import FS
def instruments(n,seed,repeat=True):
    rng=np.random.default_rng(seed);bar=int(2.048*FS);out=np.zeros(n)
    for b in range(int(np.ceil(n/bar))):
        local=np.zeros(bar);rr=np.random.default_rng(seed if repeat else seed+101*b)
        key=rr.choice([0,2,3,5,7,-2]) if not repeat else 0
        roots=np.array([48,45,43,47])+key
        for j,note in enumerate(roots):
            st=int(j*bar/4);l=min(int(.51*FS),bar-st);t=np.arange(l)/FS;env=(1-np.exp(-t*220))*np.exp(-t*6)
            chord=sum(np.sin(2*np.pi*(440*2**((pitch-69)/12))*k*t+rr.uniform(0,6.28))/(k**1.6) for pitch in note+np.array([12,16,19]) for k in range(1,7))
            f=440*2**((note-69)/12);bass=np.sin(2*np.pi*f*t)+.4*np.sin(4*np.pi*f*t)
            local[st:st+l]+=.15*chord*env+.32*bass*env
            tt=np.arange(min(int(.12*FS),l))/FS
            local[st:st+len(tt)]+=.55*np.sin(2*np.pi*(55*tt+45*(1-np.exp(-tt*20))/20))*np.exp(-tt*23)
        for j in range(8):
            st=int(j*bar/8);l=min(1200,bar-st);t=np.arange(l)/FS;n0=rr.normal(size=l)
            local[st:st+l]+=.17*np.r_[n0[0],np.diff(n0)]*np.exp(-t*45)
        local*=rng.uniform(.90,1.10);st=b*bar;e=min(n,st+bar);out[st:e]=local[:e-st]
    return out
