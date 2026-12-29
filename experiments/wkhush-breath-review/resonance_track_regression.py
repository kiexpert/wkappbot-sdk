"""Replay prefix causality and maximum-rate candidate injection against the scratch lattice."""
import argparse,json,pathlib
import numpy as np
from resonance_transition_stress import resonance,formant,switch,FS
from resonance_lattice_experiment import run
def main():
    p=argparse.ArgumentParser();p.add_argument('--runner',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
    assert not a.out.exists();n=0
    for i in range(12):
        rng=np.random.default_rng(94001+i);z=rng.normal(size=FS*2)
        x,_=switch(formant(z,(300,2250,3000)),formant(z,(750,1250,2600)),45)
        for th,pers in ((.24,2),(.32,3)):
            full=resonance(x,th,pers)
            for end in range(1600,len(x)+1,1600):
                assert resonance(x[:end],th,pers)==[t for t in full if t<=end//16]
                n+=1
    x=formant(np.random.default_rng(95001).normal(size=FS*60),(300,2250,3000))
    flags=list(range(10,60001,10))
    d={k:run(a.runner,x,c,p) for k,c,p in [('baseline',[],False),('naive',flags,False),('provisional',flags,True)]}
    assert d['baseline']['raw']==0 and d['naive']['raw']==d['provisional']['raw']==3000
    assert d['naive']['accepted']==3000 and d['provisional']['accepted']==0
    assert d['provisional']['peak_tracks']==101 and d['provisional']['cap_hits']==0
    a.out.write_text(json.dumps(dict(prefix_tests=n,dense=d),indent=2));print('prefix tests',n,'dense events',d['provisional']['raw'])
if __name__=='__main__':main()
