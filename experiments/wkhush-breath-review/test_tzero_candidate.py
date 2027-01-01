"""Prefix-causality and candidate retention contracts; synthetic only."""
import numpy as np
from tzero_candidate_probe import candidates
rng=np.random.default_rng(20261231); checks=0
for i in range(16):
    n=16000;t=np.arange(n)/16000
    x=(rng.normal(size=n)*.001+np.sin(2*np.pi*(200+i*11)*t)*.004)*(0.1+.9*(np.sin(2*np.pi*(3+i%4)*t)>0))
    for stable in (False,True):
        full=candidates(x,stable)
        if not all(b['candidate_ms']-a['candidate_ms']>=70 for a,b in zip(full,full[1:])):raise AssertionError('refractory')
        checks+=1
        if not all(e['strong_ms'] is None or 0<=e['strong_ms']-e['candidate_ms']<=(180 if stable else 120) for e in full):raise AssertionError('deadline')
        checks+=1
        for cutoff in (160,800,1600,3200,6400,9600,12800):
            observed=candidates(x[:cutoff],stable); tmax=cutoff//160*10
            expected=[]
            for e in full:
                if e['candidate_ms']>tmax:continue
                q=e.copy()
                if q['strong_ms'] is not None and q['strong_ms']>tmax:q['state']='unknown';q['strong_ms']=None
                expected.append(q)
            if observed!=expected:raise AssertionError((i,stable,cutoff,observed,expected))
            checks+=1
for stable in (False,True):
    if candidates(np.zeros(32000),stable):raise AssertionError('silence')
    checks+=1
print(f'prefix/spacing/evidence-deadline/silence checks={checks} PASS')
