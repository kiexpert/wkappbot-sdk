#!/usr/bin/env python3
"""Synthetic civilian-room image-source constraints; no audio, sensors or actual room geometry."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python reflection_constraints.py --test | --run (scratch only)')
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

FS,C,BASELINE=16000.,343.,.15
WALL=3.; WALL_Y_LIMIT=3.; FRAME='synthetic-room'; CLOCK='synthetic-clock'; CAL='synthetic-calibration'
GRID=np.stack(np.meshgrid(np.linspace(-2.4,2.4,49),np.linspace(-2.4,2.4,49),indexing='ij'),-1).reshape(-1,2)
METHODS=('direct','reflected-tdoa','reflected-tdoa-excess')


@dataclass(frozen=True)
class Snapshot:
    pair:np.ndarray; direct:np.ndarray; reflected:np.ndarray; excess:np.ndarray
    direct_sigma:np.ndarray; reflected_sigma:np.ndarray; excess_sigma:np.ndarray
    time:np.ndarray; reflection_time:np.ndarray; pose_time:np.ndarray
    wall_x:float=WALL; wall_verified:bool=True; associated:bool=True; stable_path:bool=True; coherent_event:bool=True
    frame:str=FRAME; clock:str=CLOCK; calibration:str=CAL


def distances(x,pair):
    return np.linalg.norm(np.asarray(x)[...,None,:]-pair,axis=-1)*FS/C


def image(x,wall,axis=0):
    q=np.array(x,float,copy=True);q[...,axis]=2*wall-q[...,axis];return q


def path_values(x,pair,wall=WALL,axis=0):
    direct=distances(x,pair);reflected=distances(image(x,wall,axis),pair)
    # Only a coherent same-event excess path delay (at the same left mic) is meaningful.
    return direct[...,0]-direct[...,1],reflected[...,0]-reflected[...,1],reflected[...,0]-direct[...,0]


def visible(x,pair,wall=WALL):
    """Both mics and source lie inside the assumed wall, ray intersects finite segment."""
    x=np.asarray(x);im=image(x,wall)
    numerator=wall-pair[...,0];denominator=im[...,None,0]-pair[...,0]
    t=numerator/np.where(np.abs(denominator)>1e-10,denominator,np.nan)
    hit_y=pair[...,1]+t*(im[...,None,1]-pair[...,1])
    return np.all((pair[...,0]<wall)&(x[...,None,0]<wall)&(t>0)&(t<1)&(np.abs(hit_y)<=WALL_Y_LIMIT),axis=-1)


def valid_direct(s):
    if not isinstance(s,Snapshot) or (s.frame,s.clock,s.calibration)!=(FRAME,CLOCK,CAL):return False
    n=len(s.direct)
    if not (2<=n<=32) or s.pair.shape!=(n,2,2) or any(a.shape!=(n,) for a in (s.direct_sigma,s.time,s.pose_time)):return False
    if not all(np.isfinite(a).all() for a in (s.pair,s.direct,s.direct_sigma,s.time,s.pose_time)):return False
    return (np.all(np.abs(np.linalg.norm(s.pair[:,1]-s.pair[:,0],axis=-1)-BASELINE)<1e-8) and
            np.all(s.direct_sigma>0) and np.all(s.direct_sigma<.6) and len(set(s.time.tolist()))==n and
            np.all(np.abs(s.time-s.pose_time)<=100) and np.all(s.pose_time>=0) and np.all(s.time>=0) and
            np.all(np.abs(s.direct)<=BASELINE*FS/C+1.))


def reflection_guard(s,method):
    """Independent proof is required. Residual fit alone cannot validate a wall or reflection."""
    if not valid_direct(s):return 'invalid-direct'
    if method=='direct':return 'direct-only'
    if method not in METHODS:return 'invalid-method'
    if not (s.wall_verified and s.associated and s.stable_path):return 'unverified-wall-path'
    n=len(s.direct)
    arrays=(s.reflected,s.reflected_sigma,s.reflection_time)
    if any(a.shape!=(n,) or not np.isfinite(a).all() for a in arrays):return 'invalid-reflection'
    if not np.isfinite(s.wall_x) or not 2.5<=s.wall_x<=3.5 or np.any(s.pair[...,0]>=s.wall_x):return 'invalid-wall'
    # Assigned *synthetic* standard deviations, not inferred from amplitude or real SNR.
    if np.any(s.reflected_sigma<=0) or np.any(s.reflected_sigma>.65) or np.any(np.abs(s.reflected)>BASELINE*FS/C+1.):return 'reflection-quality-held'
    if np.any(np.abs(s.reflection_time-s.time)>100):return 'reflection-time-held'
    if method=='reflected-tdoa-excess':
        if not s.coherent_event or any(a.shape!=(n,) or not np.isfinite(a).all() for a in (s.excess,s.excess_sigma)):
            return 'unverified-same-event'
        if np.any(s.excess<=0) or np.any(s.excess_sigma<=0) or np.any(s.excess_sigma>1.):return 'excess-quality-held'
    return 'admitted'


def solve(s,method):
    guard=reflection_guard(s,method)
    if guard in ('invalid-direct','invalid-method'):return None,guard
    use=method if guard=='admitted' else 'direct'
    def residual(x):
        d,r,e=path_values(np.asarray(x)[...,None,:],s.pair,s.wall_x if use!='direct' else WALL)
        chunks=[(d-s.direct)/s.direct_sigma]
        if use!='direct':
            ok=visible(np.asarray(x)[...,None,:],s.pair,s.wall_x)
            chunks.append(np.where(ok,(r-s.reflected)/s.reflected_sigma,1e4))
            if use=='reflected-tdoa-excess':chunks.append(np.where(ok,(e-s.excess)/s.excess_sigma,1e4))
        return np.concatenate(chunks,axis=-1)
    rr=residual(GRID);cost=np.mean(np.sqrt(1+(rr/1.5)**2)-1,axis=-1)
    best=GRID[np.argmin(cost)]
    fit=least_squares(residual,best,bounds=(-2.4,2.4),loss='soft_l1',f_scale=1.5,max_nfev=70)
    x=fit.x if fit.success else best
    if use!='direct' and not np.all(visible(x[None,:],s.pair,s.wall_x)):
        return solve(s,'direct')[0],'invisible-reflection-held'
    # Point estimate solely for evaluating synthetic errors; not a uniqueness or production localization claim.
    return x,guard


def fixture(seed,aperture='limited',mode='correct'):
    rng=np.random.default_rng(seed)
    source=rng.uniform(-2.15,2.15,2)
    while np.linalg.norm(source)<.45:source=rng.uniform(-2.15,2.15,2)
    if aperture=='limited':
        p=np.array([[-.1,-.06],[.08,.03],[.24,.08]]);yaw=np.array([-.09,.05,.21])
    elif aperture=='diverse':
        p=np.array([[-.7,-.6],[.6,-.5],[.65,.7],[-.6,.65],[.1,-.4],[.3,.2]])
        yaw=np.array([0.,.8,-1.1,1.5,-.6,.4])
    else:raise ValueError(aperture)
    def pairs(p,yaw):
        u=np.stack([np.cos(yaw),np.sin(yaw)],axis=-1)*BASELINE/2
        return np.stack([p-u,p+u],axis=1)
    pair=pairs(p,yaw);n=len(pair)
    true_d, true_r, true_e = path_values(source,pair,WALL)
    if mode=='wrong-wall': assumed=2.65
    else:assumed=WALL
    if mode=='wrong-association': _,true_r,true_e=path_values(source,pair,3.,axis=1)
    if mode=='moving-wall':
        rv=[];ev=[]
        for wall,mics in zip(np.linspace(2.6,3.4,n),pair):
            _,r,e=path_values(source,mics,wall);rv.append(r);ev.append(e)
        true_r,true_e=np.array(rv),np.array(ev)
    ds=np.full(n,.09);rs=np.full(n,.18);es=np.full(n,.35)
    if mode=='weak':rs[:]=1.3;es[:]=2.1
    d=true_d+rng.normal(0,ds);r=true_r+rng.normal(0,rs);e=true_e+rng.normal(0,es)
    # Independent reflection corruption represents possible residual peak ambiguity.
    bad=rng.random(n)<.08;r[bad]+=rng.choice([-1.,1.],size=bad.sum())*.9;e[bad]+=rng.choice([-1.,1.],size=bad.sum())*1.5
    ts=np.arange(n)*70+1000
    s=Snapshot(pair,d,r,e,ds,rs,es,ts,ts.copy(),ts.copy(),wall_x=assumed,
               wall_verified=mode!='wrong-wall',associated=mode!='wrong-association',stable_path=mode!='moving-wall')
    # Independent held-out phone poses and direct measurements; never fed into the estimator.
    hp=np.array([[-.35,.7],[.55,.45],[-.8,-.3],[.15,-.8]])
    hy=np.array([.9,-1.3,.2,1.8]);hpair=pairs(hp,hy)
    hd=path_values(source,hpair,WALL)[0]+rng.normal(0,.09,len(hp))
    return s,source,hpair,hd


def metric(x,truth,hpair,hd):
    return (float(np.linalg.norm(x-truth)),float(np.mean(np.abs(path_values(x,hpair,WALL)[0]-hd))))


def summary():
    results={}
    for aperture in ('limited','diverse'):
        rows=[]
        for seed in range(48):
            s,t,p,d=fixture(seed,aperture)
            estimates=[solve(s,m) for m in METHODS]
            rows.append([(metric(x,t,p,d),status) for x,status in estimates])
        results[aperture]={m:{'median_position_error_m':float(np.median([r[i][0][0] for r in rows])),
             'median_held_direct_mae_samples':float(np.median([r[i][0][1] for r in rows])),
             'position_improved_over_direct':sum(r[i][0][0]<r[0][0][0] for r in rows),
             'position_worsened_over_direct':sum(r[i][0][0]>r[0][0][0] for r in rows),
             'reflection_admitted':sum(r[i][1]=='admitted' for r in rows)} for i,m in enumerate(METHODS)}
    controls={}
    for mode in ('wrong-wall','wrong-association','moving-wall','weak'):
        rows=[]
        for seed in range(24):
            s,t,p,d=fixture(seed,'limited',mode)
            direct,_=solve(s,'direct');guarded,status=solve(s,METHODS[-1])
            # Blindly false proof and optimistic weights in controls, only to quantify failure potential.
            blind=replace(s,wall_verified=True,associated=True,stable_path=True,
                          reflected_sigma=np.minimum(s.reflected_sigma,.18),excess_sigma=np.minimum(s.excess_sigma,.35))
            bx,bs=solve(blind,METHODS[-1]);rows.append((metric(direct,t,p,d)[0],metric(guarded,t,p,d)[0],metric(bx,t,p,d)[0],status,bs))
        controls[mode]={'guarded_abstentions':sum(r[3]!='admitted' for r in rows),
             'blind_admitted':sum(r[4]=='admitted' for r in rows),
             'median_direct_position_m':float(np.median([r[0] for r in rows])),
             'median_guarded_position_m':float(np.median([r[1] for r in rows])),
             'median_blind_position_m':float(np.median([r[2] for r in rows])),
             'blind_worsens_position':sum(r[2]>r[0]+1e-8 for r in rows)}
    return {'trials_each_aperture':48,'correct_reflections':results,'trials_each_control':24,'controls':controls}


class Tests(unittest.TestCase):
    def test_specular_path_geometry(self):
        p=np.array([[-.075,0],[.075,0]]);x=np.array([1.,.7]);d,r,e=path_values(x,p)
        self.assertAlmostEqual(r,path_values(image(x,WALL),p)[0]);self.assertGreater(e,0)
        self.assertTrue(visible(x,p));self.assertFalse(visible(np.array([3.1,0.]),p))
    def test_correct_reflections(self):
        s,t,p,d=fixture(6);a,_=solve(s,'direct');b,status=solve(s,METHODS[-1]);self.assertEqual(status,'admitted')
        self.assertLess(np.linalg.norm(b-t),np.linalg.norm(a-t))
    def test_held_out_not_used(self):
        s,t,p,d=fixture(6);x,_=solve(s,METHODS[-1]);np.testing.assert_array_equal(solve(s,METHODS[-1])[0],x)
        self.assertNotEqual(metric(x,t,p,d),metric(x,t+1,p,d))
    def test_unknown_reflections_direct_unchanged(self):
        for mode in ('wrong-wall','wrong-association','moving-wall','weak'):
            s,*_=fixture(6,'limited',mode);a,_=solve(s,'direct');b,status=solve(s,METHODS[-1])
            self.assertNotEqual(status,'admitted');np.testing.assert_array_equal(a,b)
    def test_same_event_required_for_excess(self):
        s,*_=fixture(6);s=replace(s,coherent_event=False);self.assertEqual(solve(s,METHODS[-1])[1],'unverified-same-event')
        self.assertEqual(solve(s,METHODS[1])[1],'admitted')
    def test_time_and_frame_guard(self):
        s,*_=fixture(6)
        self.assertEqual(solve(replace(s,reflection_time=s.time+101),METHODS[-1])[1],'reflection-time-held')
        self.assertEqual(solve(replace(s,frame='foreign'),METHODS[-1]),(None,'invalid-direct'))
        self.assertEqual(solve(replace(s,pose_time=s.time+101),METHODS[-1]),(None,'invalid-direct'))


if __name__=='__main__':
    if sys.argv[1:]==['--test']:unittest.main(argv=[sys.argv[0]])
    elif sys.argv[1:]==['--run']:
        data=summary();Path('reflection_constraints_aggregate.json').write_text(json.dumps(data,indent=2)+'\n');print(json.dumps(data,indent=2))
    else:raise SystemExit(2)
