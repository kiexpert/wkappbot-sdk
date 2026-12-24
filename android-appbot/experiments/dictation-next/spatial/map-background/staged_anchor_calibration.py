#!/usr/bin/env python3
"""Synthetic 2D fixed-anchor calibration; separate anchor validation and held-out source."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python staged_anchor_calibration.py --test | --run (scratch only)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

from dataclasses import dataclass, replace
import json, unittest
import numpy as np
from scipy.optimize import least_squares

FS, C, B = 16000.,343.,.15
FRAME, CLOCK, CALIBRATION = 'synthetic-world-2d','synthetic-clock','synthetic-calibration'
ANCHORS=np.array([[-1.7,1.6],[1.65,1.4],[.3,-1.8],[-1.7,-.9]])
SCALE=np.array([1.,.25,.3,.3]) # delay samples, yaw radians, world x/y metres
BOUND=np.array([3.,.65,.65,.65])
NAMES=('raw','delay','delay-yaw','delay-yaw-translation')
GRID=np.stack(np.meshgrid(np.linspace(-3,3,61),np.linspace(-3,3,61),indexing='ij'),-1).reshape(-1,2)


@dataclass(frozen=True)
class Series:
    p: np.ndarray; yaw: np.ndarray; x: np.ndarray; d: np.ndarray; q: np.ndarray
    ts: np.ndarray; pose_ts: np.ndarray; ids: np.ndarray
    verified: bool=True; stationary: bool=True
    frame: str=FRAME; clock: str=CLOCK; calibration: str=CALIBRATION


def prediction(p,yaw,x,params):
    bias,dyaw,dx,dy=params
    center=p+np.array([dx,dy]);theta=yaw+dyaw
    u=np.stack([np.cos(theta),np.sin(theta)],axis=-1)*B/2
    return (np.linalg.norm(x-center+u,axis=-1)-np.linalg.norm(x-center-u,axis=-1))*FS/C+bias


def valid(s):
    if not isinstance(s,Series) or not s.verified or not s.stationary or (s.frame,s.clock,s.calibration)!=(FRAME,CLOCK,CALIBRATION): return False
    n=len(s.d)
    arrays=(s.p,s.yaw,s.x,s.d,s.q,s.ts,s.pose_ts)
    if n<8 or n>256 or s.p.shape!=(n,2) or s.x.shape!=(n,2) or any(a.shape!=(n,) for a in arrays[1:2]+arrays[3:]) or s.ids.shape!=(n,): return False
    if any(not np.isfinite(a).all() for a in arrays) or not np.all((s.q>=.75)&(s.q<=1.)): return False
    if np.any(np.abs(s.ts-s.pose_ts)>100) or np.any(s.pose_ts<0) or np.any(s.ts<0) or np.any(np.abs(s.d)>B*FS/C+BOUND[0]): return False
    if len(set(zip(s.ts.tolist(),s.ids.tolist())))!=n: return False
    return True


def diversity(s):
    # Must observe multiple known anchors and diverse poses; no single-pose self-certification.
    return len(set(s.ids.tolist()))>=3 and len(np.unique(np.round(s.p,2),axis=0))>=4 and np.ptp(s.yaw)>.3


def err(s,params): return prediction(s.p,s.yaw,s.x,params)-s.d


def medabs(s,p): return float(np.median(np.abs(err(s,p))))


def calibrate(train, validation):
    """Only calibration anchor data are accepted; never receives the held-out source."""
    zero=np.zeros(4);stages=[zero.copy() for _ in NAMES]
    if not valid(train) or not valid(validation): return stages,['raw','invalid-anchor-or-clock']+['held']*2
    if (set(train.ts.tolist())&set(validation.ts.tolist())) or not diversity(train) or not diversity(validation):
        return stages,['raw','insufficient-independent-geometry','held','held']
    status=['raw'];cur=zero.copy()
    for k in (1,2,4):
        def expand(x): return np.pad(x,(0,4-k))
        def residual(x): return np.sqrt(train.q)*err(train,expand(x))
        fit=least_squares(residual,cur[:k],bounds=(-BOUND[:k],BOUND[:k]),loss='soft_l1',f_scale=.14,
                         x_scale=SCALE[:k],max_nfev=80)
        candidate=expand(fit.x)
        sv=np.linalg.svd(fit.jac*SCALE[:k],compute_uv=False)
        ratio=float(sv[-1]/max(sv[0],1e-12))
        old,new=medabs(validation,cur),medabs(validation,candidate)
        # Independent anchor-only validation, no source truth / response in stage selection.
        if not fit.success or ratio<.025 or np.any(np.abs(candidate[:k])>=BOUND[:k]*.98):
            status.append('unobservable-or-boundary')
        elif new<old-.005 and new<old*.98:
            cur=candidate;status.append('accepted')
        else: status.append('validation-no-gain')
        stages[len(status)-1]=cur.copy()
    return stages,status


def synth(seed, mode='known'):
    rng=np.random.default_rng(seed)
    bias=float(rng.uniform(-.85,.85));yaw_error=float(rng.uniform(-.24,.24));shift=rng.uniform(-.23,.23,2)
    if mode=='same': shift*=.4
    actual_correction=np.r_[bias,-yaw_error,-shift]
    def poses(n,phase):
        a=np.linspace(phase,phase+3.5,n)
        p=np.stack([.55*np.sin(a),.45*np.cos(1.5*a)],axis=-1)
        yaw=1.1*np.sin(.9*a)+.4*np.cos(2*a)
        if mode=='same':p[:]=0;yaw[:]=0
        return p,yaw
    def anchor_series(n,phase,start):
        p,y=poses(n,phase);ep=p+shift+rng.normal(0,.006,p.shape);ey=y+yaw_error+rng.normal(0,.006,n)
        xp=np.tile(ANCHORS,(n,1));nA=len(ANCHORS)
        p=np.repeat(p,nA,axis=0);y=np.repeat(y,nA);ep=np.repeat(ep,nA,axis=0);ey=np.repeat(ey,nA)
        measured_x=xp.copy();known_x=xp.copy()
        if mode=='moving':
            t=np.arange(len(xp))/len(xp)
            measured_x+=np.stack([.8*np.sin(5*t),-.6*np.cos(6*t)],axis=-1)
        if mode=='wrong': known_x+=np.array([.35,-.25]) # consistent wrong world origin; can fool residual checks
        d=prediction(p,y,measured_x,[bias,0,0,0])+rng.normal(0,.04,len(p))
        # Independent observations, occasional corrupt residuals. Known anchor geometry remains a premise.
        bad=rng.random(len(d))<.08;d[bad]+=rng.choice([-1.,1.],size=bad.sum())*.9
        ts=np.repeat(start+np.arange(n)*70,nA);ids=np.tile(np.arange(nA),n)
        return Series(ep,ey,known_x,d,rng.uniform(.86,1.,len(d)),ts,ts.copy(),ids,
                      verified=mode!='wrong',stationary=mode!='moving')
    train=anchor_series(15,0.,0);validation=anchor_series(9,1.6,1500)
    # Held-out source and poses never reach calibrate(). Position is deliberately off-grid.
    while True:
        source=rng.uniform(-2.1,2.1,2)
        if np.min(np.linalg.norm(ANCHORS-source,axis=-1))>.55:break
    p,y=poses(14,2.8);ep=p+shift+rng.normal(0,.006,p.shape);ey=y+yaw_error+rng.normal(0,.006,len(y))
    d=prediction(p,y,np.tile(source,(len(y),1)),[bias,0,0,0])+rng.normal(0,.04,len(y))
    ts=3000+np.arange(len(y))*70
    held=Series(ep,ey,np.tile(source,(len(y),1)),d,np.ones(len(y)),ts,ts.copy(),np.full(len(y),99))
    return train,validation,held,source,actual_correction


def estimate(held,params):
    # Only observations + prior bounded grid, never held.x or source truth. Refine robust fit from grid minimum.
    r=prediction(held.p[None,:,:],held.yaw[None,:],GRID[:,None,:],params)-held.d[None,:]
    cost=np.mean(np.sqrt(1+(r/.14)**2)-1,axis=1)
    x0=GRID[np.argmin(cost)]
    fit=least_squares(lambda x:prediction(held.p,held.yaw,x,params)-held.d,x0,
        bounds=(-3.,3.),loss='soft_l1',f_scale=.14,max_nfev=60)
    return fit.x if fit.success else x0


def evaluate(stages,held,truth):
    return [{'held_delay_mae_samples':float(np.mean(np.abs(err(held,p)))),
             'held_position_error_m':float(np.linalg.norm(estimate(held,p)-truth))} for p in stages]


def summary():
    rows=[]
    for seed in range(48):
        t,v,h,x,_=synth(seed);stages,status=calibrate(t,v)
        rows.append((evaluate(stages,h,x),status))
    main={name:{'median_delay_mae_samples':float(np.median([r[0][i]['held_delay_mae_samples'] for r in rows])),
                'median_position_error_m':float(np.median([r[0][i]['held_position_error_m'] for r in rows])),
                'accepted':sum(r[1][i]=='accepted' for r in rows),
                'delay_improved_over_raw':sum(r[0][i]['held_delay_mae_samples']<r[0][0]['held_delay_mae_samples'] for r in rows),
                'position_improved_over_raw':sum(r[0][i]['held_position_error_m']<r[0][0]['held_position_error_m'] for r in rows)}
          for i,name in enumerate(NAMES)}
    controls={}
    for mode in ('moving','wrong','same'):
        rr=[]
        for seed in range(24):
            t,v,h,x,_=synth(seed,mode);guarded,gs=calibrate(t,v)
            # Blind external proof bypass only in synthetic negative-control experiment, never proposed behavior.
            blind,bs=calibrate(replace(t,verified=True,stationary=True),replace(v,verified=True,stationary=True))
            rr.append((evaluate([guarded[0],guarded[-1],blind[-1]],h,x),gs,bs))
        controls[mode]={'guarded_abstentions':sum(all(s!='accepted' for s in r[1]) for r in rr),
                        'blind_any_stage_accepted':sum('accepted'in r[2] for r in rr),
                        'median_raw_position_m':float(np.median([r[0][0]['held_position_error_m'] for r in rr])),
                        'median_guarded_position_m':float(np.median([r[0][1]['held_position_error_m'] for r in rr])),
                        'median_blind_position_m':float(np.median([r[0][2]['held_position_error_m'] for r in rr])),
                        'blind_worsens_position':sum(r[0][2]['held_position_error_m']>r[0][0]['held_position_error_m'] for r in rr)}
    return {'known_anchor_trials':48,'known':main,'controls_trials_each':24,'controls':controls}


class Tests(unittest.TestCase):
    def test_held_source_not_used(self):
        t,v,h,x,_=synth(4);st,s=calibrate(t,v)
        np.testing.assert_array_equal(estimate(h,st[-1]),estimate(replace(h,x=h.x+100),st[-1]))
        self.assertFalse(set(t.ts.tolist())&set(v.ts.tolist()));self.assertNotIn(99,t.ids.tolist()+v.ids.tolist())
    def test_stages_improve_known(self):
        t,v,h,x,_=synth(4);st,s=calibrate(t,v);r=evaluate(st,h,x)
        self.assertIn('accepted',s);self.assertLess(r[-1]['held_delay_mae_samples'],r[0]['held_delay_mae_samples'])
    def test_unproven_anchor_static(self):
        for m in ('wrong','moving','same'):
            t,v,*_=synth(4,m);st,status=calibrate(t,v)
            self.assertNotIn('accepted',status);np.testing.assert_array_equal(st[-1],np.zeros(4))
    def test_validation_separate(self):
        t,v,*_=synth(4);_,s=calibrate(t,t);self.assertNotIn('accepted',s)
    def test_clock_and_pose_gate(self):
        t,v,*_=synth(4)
        for u in (replace(t,clock='wrong'),replace(t,pose_ts=t.ts+101),replace(t,frame='foreign')):
            _,s=calibrate(u,v);self.assertNotIn('accepted',s)
    def test_validation_rejects_wrong_gain(self):
        t,v,*_=synth(4);v=replace(v,d=prediction(v.p,v.yaw,v.x,np.zeros(4)))
        _,s=calibrate(t,v);self.assertNotIn('accepted',s)


if __name__=='__main__':
    if sys.argv[1:]==['--test']:unittest.main(argv=[sys.argv[0]])
    elif sys.argv[1:]==['--run']:
        data=summary();Path('staged_anchor_calibration_aggregate.json').write_text(json.dumps(data,indent=2)+'\n');print(json.dumps(data,indent=2))
    else:raise SystemExit(2)
