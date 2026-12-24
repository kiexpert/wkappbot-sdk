import sys as _sys
from pathlib import Path as _Path
if __name__ == '__main__':
    if len(_sys.argv) != 2 or _sys.argv[1] != '--run':
        print('Usage: python SCRIPT --run (isolated scratch copy; public fixtures only)')
        raise SystemExit(0 if len(_sys.argv) == 1 or _sys.argv[1] in ('-h', '--help') else 2)
    if any((parent / '.git').is_file() or (parent / '.git' / 'HEAD').is_file()
           for parent in _Path(__file__).resolve().parents):
        print('Refusing to run in a Git checkout; copy the experiment to scratch first.')
        raise SystemExit(2)

"""Causal stationary-source consistency test with simulated known vs noisy phone pose.
This is not a phone sensor or a speaker-identity classifier. No real audio used.
"""
import numpy as np,json,math
C=343.;FS=16000.;B=.15;D=B*FS/C;dt=.1
angles=np.arange(0,2*np.pi,np.pi/36);ranges=np.array([.18,.25,.35,.5,.7,1.,1.4,2.,3.,4.,6.])
grid=np.stack((np.cos(angles),np.sin(angles)),axis=1)[None,:,:]*ranges[:,None,None];grid=grid.reshape(-1,2)
def td(p,ph,yaw):
 u=np.stack([np.cos(yaw),np.sin(yaw)],axis=-1)*B/2
 return (np.linalg.norm(p-ph+u,axis=-1)-np.linalg.norm(p-ph-u,axis=-1))*FS/C

def scene(seed,near,moving):
 rng=np.random.default_rng(seed);t=np.arange(70)*dt
 # Simulated handheld displacement: walking, sway, and rotation.
 ph=np.stack([.25*t+.08*np.sin(t*3.2),.10*np.sin(t*1.7)+.035*np.sin(t*15)],axis=1)
 yaw=.55*np.sin(t*1.7)+.16*np.sin(t*8)+rng.uniform(-1.,1.)
 dist=rng.uniform(.3,.7) if near else rng.uniform(1.8,3.5);direction=rng.uniform(-np.pi,np.pi);source=np.array([dist*np.cos(direction),dist*np.sin(direction)])
 ps=np.broadcast_to(source,ph.shape).copy()
 if moving:
  phi=rng.uniform(-np.pi,np.pi);ps+=t[:,None]*rng.uniform(.3,1.2)*np.array([np.cos(phi),np.sin(phi)])
 exact=td(ps,ph,yaw);obs=np.clip(exact+rng.normal(0,.15,len(t)),-D,D)
 # Noisy sensor surrogate, cumulative displacement error plus yaw uncertainty, not actual handset measurements.
 yaw_est=yaw+rng.normal(0,.025,len(t));ph_est=ph+np.cumsum(rng.normal(0,.012,ph.shape),axis=0)+t[:,None]*rng.normal(0,.025,2)
 return ph,yaw,ph_est,yaw_est,exact,obs

def predictions(ph,yaw,obs,i,use_translation):
 # Fit only past 12 observations; candidate source positions relative to first observed phone pose.
 lo=max(0,i-12);xy=ph[lo]+grid;past=ph[lo:i] if use_translation else np.broadcast_to(ph[lo],ph[lo:i].shape)
 query=ph[i] if use_translation else ph[lo]
 pred=td(xy[:,None,:],past[None,:,:],yaw[None,lo:i]);loss=np.mean((pred-obs[None,lo:i])**2,axis=1)
 inds=np.argsort(loss)[:8];v=td(xy[inds],query,yaw[i]);w=np.exp(-(loss[inds]-loss[inds[0]])/(2*.20**2));w/=w.sum();return float(np.dot(v,w)),float(loss[inds[0]])

out={}
for near in [True,False]:
 for moving in [False,True]:
  k=('near' if near else 'far')+('_moving' if moving else '_stationary');errors={m:[] for m in ['hold','yaw_only','pose_exact','pose_noisy']};losses={m:[] for m in ['yaw_only','pose_exact','pose_noisy']}
  for seed in range(30):
   ph,yaw,ph_est,yaw_est,exact,obs=scene(20261224+seed,near,moving)
   for i in range(12,len(obs)):
    errors['hold'].append(abs(obs[i-1]-exact[i]));
    for m,p,y,tr in [('yaw_only',ph_est,yaw_est,False),('pose_exact',ph,yaw,True),('pose_noisy',ph_est,yaw_est,True)]:
     v,l=predictions(p,y,obs,i,tr);errors[m].append(abs(v-exact[i]));losses[m].append(l)
  out[k]={m:dict(n=len(v),mae=float(np.mean(v)),p90=float(np.percentile(v,90)),p50=float(np.median(v)),fit_mse_median=float(np.median(losses[m])) if m in losses else None) for m,v in errors.items()}
  print(k,[(m,round(v['mae'],3),round(v['p90'],3),round(v['fit_mse_median'],3) if v['fit_mse_median'] is not None else None) for m,v in out[k].items()])
open('phone_motion_aggregate.json','w').write(json.dumps(out,indent=2))
