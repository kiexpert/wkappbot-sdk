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

# Hypothetical 2D acoustic mapping with known source association and noisy handset poses.
import numpy as np,json
B=.15; FS=16000.;C=343.;D=B*FS/C;dt=.1
def tdoa(x,p,yaw):
 u=np.array([np.cos(yaw),np.sin(yaw)])*B/2
 return (np.linalg.norm(x-p+u,axis=-1)-np.linalg.norm(x-p-u,axis=-1))*FS/C
def scene(seed,moving,far):
 r=np.random.default_rng(seed);t=np.arange(100)*dt
 # Phone moves on a non-collinear path. Translation and yaw are noisy, not real IMU.
 p=np.stack([.24*t+.22*np.sin(t*1.3),.30*np.sin(t*.74)+.10*np.sin(t*3.5)],1)
 yaw=.75*np.sin(t*.92)+.33*np.sin(t*2.1)+r.uniform(-1,1)
 theta=r.uniform(-np.pi,np.pi);rr=r.uniform(2.5,5.) if far else r.uniform(.45,1.3)
 x0=np.array([rr*np.cos(theta),rr*np.sin(theta)]);x=np.tile(x0,(len(t),1))
 if moving:
  a=r.uniform(-np.pi,np.pi);v=r.uniform(.15,.55)*np.array([np.cos(a),np.sin(a)]);x+=t[:,None]*v
  x+=.25*np.stack([np.sin(t*.55),np.cos(t*.66)-1],1)
 actual=np.array([tdoa(z,q,y) for z,q,y in zip(x,p,yaw)])
 # include sparse corrupt observations, and missed observations
 obs=actual+r.normal(0,.16,len(t));bad=r.random(len(t))<.08;obs[bad]+=r.normal(0,1.8,bad.sum());obs[r.random(len(t))<.10]=np.nan
 pp=p+np.cumsum(r.normal(0,.006,p.shape),axis=0)+t[:,None]*r.normal(0,.015,2)
 yy=yaw+r.normal(0,.025,len(t))
 return x,p,yaw,pp,yy,actual,obs
angles=np.arange(-np.pi,np.pi,np.pi/60);rr=np.geomspace(.18,9,65);grid=np.stack([np.cos(angles),np.sin(angles)],1)[None,:,:]*rr[:,None,None];grid=grid.reshape(-1,2)
def robust_loglike(res,sigma=.28):
 # mixture of a localized Gaussian and wide clutter likelihood, never treating outlier as certainty
 return np.log(.9*np.exp(-.5*(res/sigma)**2)+.1*.05+1e-12)
def particle(seed,pp,yy,obs,adaptive=True,N=1800):
 rng=np.random.default_rng(seed+901);theta=rng.uniform(-np.pi,np.pi,N);r=np.exp(rng.uniform(np.log(.18),np.log(9),N))
 pos=np.stack([np.cos(theta)*r,np.sin(theta)*r],1)+pp[0];vel=rng.normal(0,.5,(N,2))
 # mix stationary and moving hypotheses; retain small diffusion for static hypotheses
 moving=rng.random(N)>.55;vel[~moving]=0;w=np.ones(N)/N
 est=[];pred=[];spread=[];sigma=.28
 for i,o in enumerate(obs):
  if i:
   # physically plausible prediction with different maneuver noise hypotheses
   vel+=rng.normal(0,.09,(N,2))*moving[:,None];vel=np.clip(vel,-2.0,2.0);vel[~moving]=0
   pos+=vel*dt+rng.normal(0,.009,(N,2))
   # occasional reversible model switches to accommodate stopping or starting
   switch=rng.random(N)<.002;moving[switch]=~moving[switch];vel[~moving]=0
  delay=tdoa(pos,pp[i],yy[i])
  if np.isfinite(o):
   if adaptive:
    residual=float(abs(o-np.dot(w,delay)))
    sigma=np.clip(.995*sigma+.005*min(.7,max(.2,residual)),.20,.55)
   logw=np.log(w+1e-300)+robust_loglike(delay-o,sigma);logw-=logw.max();w=np.exp(logw);w/=w.sum()
  center=np.sum(pos*w[:,None],axis=0);est.append(center)
  spread.append(np.sqrt(np.sum(w*np.sum((pos-center)**2,axis=1))))
  if i+1<len(obs):pred.append(float(np.dot(w,tdoa(pos+vel*dt,pp[i+1],yy[i+1]))))
  if 1/np.sum(w*w)<N*.45:
   c=np.cumsum(w);inds=np.searchsorted(c,(rng.uniform()+np.arange(N))/N).clip(0,N-1);pos=pos[inds].copy();vel=vel[inds].copy();moving=moving[inds].copy();w.fill(1/N)
   pos+=rng.normal(0,.018,(N,2))
 return np.array(est),np.array(pred),np.array(spread)
rows=[]
for moving in [False,True]:
 for far in [False,True]:
  for seed in range(32):
   x,p,y,pp,yy,actual,ob=scene(5512+seed,moving,far)
   log=np.zeros(len(grid));short=[];long=[];shortpred=[];longpred=[];spread=[];history=[]
   for i,o in enumerate(ob):
    if np.isfinite(o):history.append(robust_loglike(tdoa(grid,pp[i],yy[i])-o))
    else:history.append(np.zeros(len(grid)))
    log+=history[-1];h=np.sum(history[-12:],axis=0)
    for l,v,pred,lspread in [(h,short,shortpred,None),(log,long,longpred,spread)]:
     w=np.exp(l-l.max());w/=w.sum();e=np.sum(grid*w[:,None],axis=0);v.append(e)
     if lspread is not None:lspread.append(np.sqrt(np.sum(w*np.sum((grid-e)**2,axis=1))))
     if i+1<len(ob):pred.append(float(np.dot(w,tdoa(grid,pp[i+1],yy[i+1]))))
   e,pred,unc=particle(5512+seed,pp,yy,ob,True)
   ef,predf,uncf=particle(5512+seed,pp,yy,ob,False)
   def metrics(pos,forecast):
    pos=np.array(pos);p90=np.linalg.norm(pos[30:]-x[30:],axis=1)
    return dict(pos_mae=float(np.mean(p90)),final=float(np.linalg.norm(pos[-1]-x[-1])),delay_mae=float(np.mean(abs(np.array(forecast)[29:]-actual[30:]))))
   rows.append(dict(moving=moving,far=far,seed=seed,window=metrics(short,shortpred),accum=metrics(long,longpred),particle=metrics(e,pred),fixed_particle=metrics(ef,predf),particle_unc=float(np.mean(unc[30:])),accum_unc=float(np.mean(spread[30:]))))
open('mapping_aggregate.json','w').write(json.dumps(rows,indent=2))
for moving in [False,True]:
 for far in [False,True]:
  a=[q for q in rows if q['moving']==moving and q['far']==far]
  print('moving',moving,'far',far,[(k,round(float(np.median([q[k]['pos_mae'] for q in a])),3),round(float(np.median([q[k]['delay_mae'] for q in a])),3)) for k in ['window','accum','fixed_particle','particle']],flush=True)
