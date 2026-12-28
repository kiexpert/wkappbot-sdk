#!/usr/bin/env python3
"""Synthetic abstract observations only; not microphone/audio or real speaker identification."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python multisource_hypotheses.py --test | --run (scratch only)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

from dataclasses import dataclass
import json, unittest
import numpy as np
from scipy.optimize import linear_sum_assignment
from collections import Counter

FRAMES=36; STAGES=9; DT=.12
@dataclass(frozen=True)
class Obs:
    frame: int
    pos: np.ndarray
    desc: np.ndarray  # abstract simulation cue, not a voice embedding
    idx: int

@dataclass
class Track:
    id: int
    obs: list
    def prediction(self,frame):
        seq=self.obs[-6:]
        xs=np.array([o.pos for o in seq])
        ts=np.array([o.frame for o in seq],float)*DT
        vel=np.zeros(2)
        if len(seq)>=3:
            a=ts-ts.mean()
            vel=(a@xs)/(a@a)
            speed=np.linalg.norm(vel)
            if speed>1.8: vel*=1.8/speed
        return xs[-1]+vel*((frame-seq[-1].frame)*DT)
    def desc(self):
        return np.median(np.array([o.desc for o in self.obs[-7:]]),axis=0)
    def confirmed(self):
        return len(self.obs)>=6 and self.obs[-1].frame-self.obs[0].frame>=5

def scene(seed,n,kind):
    rng=np.random.default_rng(seed)
    ang=np.linspace(0,2*np.pi,max(1,n),endpoint=False)+rng.uniform(-.2,.2,max(1,n))
    origins=np.stack([np.cos(ang),np.sin(ang)],axis=1)*1.45
    velocity=rng.uniform(-.18,.18,(n,2))
    descriptors=rng.uniform(-1,1,(n,3))
    if kind=='stationary': velocity[:]=0
    elif kind=='cross':
        velocity=-origins/(DT*18)+rng.normal(0,.04,(n,2))
    elif kind=='collinear':
        origins=np.stack([np.linspace(-.9,.9,n),np.zeros(n)],axis=-1)
        velocity=rng.normal(0,.10,(n,2))
        descriptors[:]=rng.normal(0,.07,(1,3))+rng.normal(0,.04,(n,3))
    obs=[]; truth={}
    for t in range(FRAMES):
        frame=[]
        for j in range(n):
            if rng.random()<.76:
                x=origins[j]+velocity[j]*DT*t+rng.normal(0,.075,2)
                f=descriptors[j]+rng.normal(0,.16,3)
                frame.append((x,f,j))
        # Deliberately coherent non-speech control (e.g. a stationary machine cue).
        # Geometry/descriptor association cannot certify that an acoustic track is speech.
        if kind=='coherent_noise' and rng.random()<.8:
            frame.append((np.array([.75,-.5])+rng.normal(0,.05,2),
                          np.array([.3,.1,-.4])+rng.normal(0,.12,3),-1))
        for _ in range(rng.poisson(.58)):
            frame.append((rng.uniform(-2.8,2.8,2),rng.uniform(-1.3,1.3,3),-1))
        rng.shuffle(frame)
        for x,f,j in frame:
            idx=len(obs); obs.append(Obs(t,x,f,idx)); truth[idx]=j
    return obs,truth

def fit(obs):
    """Causal one-to-one association with tentative births and explicit ambiguous abstention."""
    tracks=[]; next_id=0; history=[]; ambiguous=set(); assigned={}
    for frame in range(FRAMES):
        now=[o for o in obs if o.frame==frame]
        active=[t for t in tracks if frame-t.obs[-1].frame<=5]
        C=np.full((len(active),len(now)),np.inf)
        for i,t in enumerate(active):
            gap=frame-t.obs[-1].frame
            pred=t.prediction(frame)
            for j,o in enumerate(now):
                dp=np.linalg.norm(o.pos-pred)
                df=np.linalg.norm(o.desc-t.desc())
                p_gate=.28+.085*gap
                if len(t.obs)<3: p_gate+=.13
                if dp<=p_gate and df<=.88:
                    C[i,j]=(dp/p_gate)**2+(df/.88)**2
        done=set()
        if active and now:
            # Null assignment cost 1.15, never force an association. Rows/columns
            # get private dummy decisions; gated candidate with competition may abstain.
            size=len(active)+len(now)
            A=np.full((size,size),1e4); A[:len(active),:len(now)]=np.where(np.isfinite(C),C,1e4)
            for i in range(len(active)): A[i,len(now)+i]=.575
            for j in range(len(now)): A[len(active)+j,j]=.575
            A[len(active):,len(now):]=0
            rr,cc=linear_sum_assignment(A)
            for i,j in zip(rr,cc):
                if i>=len(active) or j>=len(now) or C[i,j]>=1.15: continue
                opts=[C[i,k] for k in range(len(now)) if k!=j]+[C[k,j] for k in range(len(active)) if k!=i]
                nearest=min(opts,default=np.inf)
                if nearest-C[i,j]<.16:
                    ambiguous.add(now[j].idx); continue
                t=active[i]; t.obs.append(now[j]); assigned[now[j].idx]=t.id; done.add(j)
        for j,o in enumerate(now):
            if j in done: continue
            if C.shape[0] and np.any(np.isfinite(C[:,j]) & (C[:,j]<1.15)):
                ambiguous.add(o.idx); continue
            t=Track(next_id,[o]); tracks.append(t); assigned[o.idx]=next_id; next_id+=1
        if (frame+1)%4==0:
            confirmed={t.id for t in tracks if t.confirmed()}
            history.append((dict(assigned),set(confirmed),set(ambiguous),frame))
    return history

def score(result,obs,truth,n):
    assigned,confirmed,ambiguous,frame=result
    relevant=[o for o in obs if o.frame<=frame]
    accepted={o.idx:assigned[o.idx] for o in relevant if o.idx in assigned and assigned[o.idx] in confirmed}
    ids=sorted(confirmed); rows={t:i for i,t in enumerate(ids)}
    counts=np.zeros((len(ids),n),int)
    for idx,t in accepted.items():
        if truth[idx]>=0: counts[rows[t],truth[idx]]+=1
    matches={}
    if n and len(ids):
        r,c=linear_sum_assignment(-counts)
        matches={ids[i]:int(j) for i,j in zip(r,c) if counts[i,j]>=3}
    good=sum(truth[idx]==matches.get(t,-2) for idx,t in accepted.items())
    true_count=sum(truth[o.idx]>=0 for o in relevant)
    wrong_noise=sum(truth[idx]==-1 for idx in accepted)
    switch=0
    for j in range(n):
        a=[accepted[o.idx] for o in relevant if truth[o.idx]==j and o.idx in accepted]
        switch+=sum(p!=q for p,q in zip(a,a[1:]))
    return dict(observations=len(relevant),tracks=len(ids),matched=len(matches),accepted=len(accepted),
                correct=good,true=true_count,noise_accepted=wrong_noise,unknown=len(relevant)-len(accepted),
                ambiguous=len(ambiguous),id_switches=switch)

def run():
    rows=[]
    for n in (0,1,3,6):
        for kind in ('stationary','moving','cross','collinear') if n else ('noise','coherent_noise'):
            for seed in range(12):
                obs,truth=scene(24000+700*n+seed,n,kind)
                h=fit(obs)
                # Earliest *review* stability marker, not safe stream termination:
                # same confirmed track set, no new ambiguity, three consecutive stages.
                stable=9
                for k in range(2,len(h)):
                    if h[k][1] and h[k][1]==h[k-1][1]==h[k-2][1] and h[k][2]==h[k-1][2]==h[k-2][2]:
                        stable=k+1;break
                rows.append(dict(n=n,kind=kind,seed=seed,raw_candidates=len(obs),stability_candidate=stable,
                    stages=[score(x,obs,truth,n) for x in h]))
    output={}
    for n in (0,1,3,6):
        group=[r for r in rows if r['n']==n]
        output[str(n)]={}
        for kind in sorted({r['kind'] for r in group}):
            g=[r for r in group if r['kind']==kind]
            report={'trials':len(g),'raw_median':float(np.median([r['raw_candidates'] for r in g]))}
            for k in (1,3,9):
                z=[r['stages'][k-1] for r in g]; tot=lambda key:sum(q[key] for q in z)
                report[str(k)]={'median_tracks':float(np.median([q['tracks'] for q in z])),
                    'exact_count':sum(q['tracks']==n for q in z),'fully_matched_count':sum(q['tracks']==n and q['matched']==n for q in z),
                    'median_unknown':float(np.median([q['unknown'] for q in z])),
                    'observation_precision':(round(tot('correct')/tot('accepted'),4) if tot('accepted') else None),
                    'observation_recall':(round(tot('correct')/tot('true'),4) if tot('true') else None),'noise_accepted':tot('noise_accepted'),
                    'ambiguous':tot('ambiguous'),'id_switches':tot('id_switches')}
            report['early_stability_candidates']=sum(r['stability_candidate']<9 for r in g)
            report['early_count_differs_final']=sum(r['stability_candidate']<9 and r['stages'][r['stability_candidate']-1]['tracks']!=r['stages'][-1]['tracks'] for r in g)
            output[str(n)][kind]=report
    return {'scope':'synthetic abstract position and descriptor; no actual audio or human identity','frames':FRAMES,'stages':STAGES,'seed_scheme':'24000+700*n+seed',
            'scenes':output,'example_3_static':rows[[r['n']==3 and r['kind']=='stationary' and r['seed']==0 for r in rows].index(True)]}

class Tests(unittest.TestCase):
    def test_prefix_causal(self):
        obs,_=scene(17,3,'cross'); full=fit(obs)
        cut=[x for x in obs if x.frame<12]
        self.assertEqual(full[2],fit(cut)[2])
    def test_noise_controls(self):
        for seed in range(12):
            obs,truth=scene(24000+seed,0,'noise'); self.assertEqual(score(fit(obs)[-1],obs,truth,0)['tracks'],0)
    def test_coherent_noise_not_identifiable_as_speech(self):
        obs,truth=scene(24000,0,'coherent_noise')
        s=score(fit(obs)[-1],obs,truth,0)
        self.assertGreater(s['tracks'],0)
        self.assertGreater(s['noise_accepted'],0)
        self.assertEqual(s['correct'],0)
    def test_variable_count(self):
        for n in (1,3,6):
            obs,truth=scene(24000+700*n,n,'stationary')
            s=score(fit(obs)[-1],obs,truth,n)
            self.assertEqual(s['matched'],n)
    def test_stage1_unconfirmed(self):
        obs,t=scene(37,3,'stationary'); self.assertEqual(score(fit(obs)[0],obs,t,3)['tracks'],0)
    def test_no_duplicate_assignment(self):
        o,t=scene(81,6,'cross'); h=fit(o)
        for a,_,_,f in h:
            self.assertEqual(len([(o[k].frame,v) for k,v in a.items()]),len(set((o[k].frame,v) for k,v in a.items())))

if __name__=='__main__':
    if sys.argv[1:]==['--test']: unittest.main(argv=[sys.argv[0]])
    elif sys.argv[1:]==['--run']:
        d=run()
        print(json.dumps(d,indent=2))
    else: raise SystemExit(2)
