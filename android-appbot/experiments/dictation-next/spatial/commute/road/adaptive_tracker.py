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

# Host-only test of anonymous two-source delay tracking. Actual audio excerpts; hypothetical geometry.
import numpy as np,json,pathlib
from scipy.signal import stft,istft,find_peaks
from scipy.optimize import linear_sum_assignment
from scipy.ndimage import gaussian_filter1d
from itertools import product
P=pathlib.Path(__file__).resolve().parent
# use exact same public input helper
from track_support import mono, shift, sd
def obs(x,target_lag):
 f,t,L=stft(x[:,0],fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
 _,_,R=stft(x[:,1],fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
 cross=L*np.conj(R);phat=cross/(abs(cross)+1e-12);lags=np.arange(-7,8,.5);phase=np.exp(-2j*np.pi*f[:,None]*lags[None,:]/16000)
 w=((f>=300)&(f<=6000)).astype(float);score=np.real((phat*w[:,None]).T@phase)/(w.sum()+1e-12)
 target=np.interp(t,np.arange(len(target_lag))/16000,target_lag)
 return score,lags,t,target
def baseline(score,lags,target):
 track=[];prev=None
 for i,tar in enumerate(target):
  row=score[i].copy()
  if i:row=.65*row+.35*score[i-1]
  eligible=np.abs(lags-tar)>1.5;one=int(np.argmax(np.where(eligible,row,-1e9)))
  other=eligible & (abs(lags-lags[one])>=2);two=int(np.argmax(np.where(other,row,-1e9)))
  raw=np.array([lags[one],lags[two]])
  if prev is None:prev=np.sort(raw)
  else:
   raw=raw if np.sum(abs(raw-prev))<=np.sum(abs(raw[::-1]-prev)) else raw[::-1]
   prev=prev+np.clip(raw-prev,-.45,.45)
  track.append(prev.copy())
 return np.array(track)
def candidates(row,lags,target):
  peaks=list(find_peaks(row,distance=3)[0])
  if row[0]>=row[1]: peaks.append(0)
  if row[-1]>=row[-2]: peaks.append(len(row)-1)
  peaks=sorted([i for i in peaks if abs(lags[i]-target)>1.5],key=lambda i:row[i],reverse=True)[:5]
  out=[]
  for i in peaks:
   # amplitude and local curvature inform measurement uncertainty; no truth
   local=row[max(i-2,0):min(i+3,len(row))]
   sharp=max(0,row[i]-np.min(local));strength=max(0,row[i])
   r=np.clip((.18/(sharp+.03))**2, .18, 6.)
   out.append((lags[i],r,strength))
  return out
def kalman(score,lags,target,dt,adaptive):
 x=None;Pcov=None;out=[];unc=[]
 F=np.array([[1,dt],[0,1]])
 Qbase=np.array([[dt**4/4,dt**3/2],[dt**3/2,dt**2]])
 eye=np.eye(2);Qscale=np.full(2,50.);learnR=np.ones(2);innovation=np.ones(2)
 for k,tar in enumerate(target):
  cs=candidates(score[k],lags,tar)
  if x is None:
   if len(cs)>=2:
    z=np.sort([cs[0][0],cs[1][0]]);x=np.stack([z,np.zeros(2)],1)
   else:x=np.array([[-4.,0],[4.,0]])
   Pcov=np.stack([np.diag([4.,36.])]*2)
  for j in range(2):
   q=Qscale[j] if adaptive else 50.
   x[j]=F@x[j];Pcov[j]=F@Pcov[j]@F.T+Qbase*q+np.diag([.003,.01])
   x[j,0]=np.clip(x[j,0],-7,7);x[j,1]=np.clip(x[j,1],-22,22)
  # Assign each anonymous measurement at most once; dummy means coast instead of forced reassign.
  C=np.zeros((2,len(cs)+2))
  for j in range(2):
   for k1,(z,r,s) in enumerate(cs):
    rr=learnR[j]*r if adaptive else 1.0
    S=Pcov[j,0,0]+rr;d=(z-x[j,0])**2/S
    C[j,k1]=d+np.log(S)-2.0*s if d<=12 else 100.
   C[j,len(cs):]=3.9+np.log(Pcov[j,0,0]+1)
  _,assign=linear_sum_assignment(C)
  for j,a in enumerate(assign):
   if a>=len(cs): continue
   z,r,s=cs[a];rr=learnR[j]*r if adaptive else 1.;S=Pcov[j,0,0]+rr;e=z-x[j,0]
   if adaptive:
    # limited online innovation adaptation: persistent large residual increases maneuver variance;
    # low-quality peaks contribute less, updates bounded to prevent learning outliers as motion.
    nis=e*e/(S+1e-9);innovation[j]=.98*innovation[j]+.02*min(9.,nis)
    Qscale[j]=np.clip(Qscale[j]*np.exp(.015*(innovation[j]-1.)),10.,2500.)
    learnR[j]=np.clip(.995*learnR[j]+.005*np.clip((e*e-Pcov[j,0,0])/(r+1e-9),.4,4.),.5,3.)
   K=Pcov[j,:,0]/S;x[j]+=K*e;A=eye-np.outer(K,[1,0]);Pcov[j]=A@Pcov[j]@A.T+np.outer(K,K)*rr
  out.append(x[:,0].copy());unc.append(np.sqrt(Pcov[:,0,0]))
 return np.array(out),np.array(unc)
def evaluate(t,track,truth_lags):
 actual=np.stack([np.interp(t,np.arange(len(na))/16000,na) for na in truth_lags],1)
 # track set error; not identity continuity, because incident acoustic peaks can be ambiguous
 costs=np.minimum(np.sum(abs(track-actual),axis=1),np.sum(abs(track-actual[:,::-1]),axis=1))/2
 return float(np.mean(costs)),float(np.percentile(costs,90))
rows=[]
# Compare with prior conditions and new braking/variable-speed paths. No parameter tuning using held-out labels.
for si,sf in enumerate(['whisper93.wav','ko1.wav']):
 s=mono(sf);n=len(s);u=np.arange(n)/16000
 for scenario in ['separate','crossing','coincident','accelerating','abrupt_turn']:
  for seed in range(2):
   a=mono('road3.mp3',at=12+seed*20,t=14)[:n];b=mono('road2.ogg',at=40+seed*30,t=14)[:n]
   target=.8*np.sin(.9*u)
   if scenario=='separate':na=-4.5-1.3*np.sin(u*.7);nb=4.8+1.2*np.sin(u*.9+.2)
   elif scenario=='crossing':na=6*np.sin(u*.5-.8);nb=-6*np.sin(u*.4+.2)
   elif scenario=='coincident':na=target+.2*np.sin(u);nb=4.2+np.sin(u*.6)
   elif scenario=='accelerating':na=6*np.sin(.23*u+.035*u*u-.4);nb=-6*np.sin(.37*u+.024*u*u+.1)
   else:na=5*np.tanh((u-4.5)*1.8);nb=-5*np.tanh((u-5.5)*1.2)
   a=a*(.7+.3*np.sin(u*.6+.5));b=b*(.7+.3*np.cos(u*.7-.1))
   s2=np.stack([s,shift(s,target)],1);noise=np.stack([a+b,shift(a,na)+shift(b,nb)],1)
   for snr in [-5,0,5]:
    z=noise*(np.mean(s2*s2)**.5/np.mean(noise*noise)**.5)*10**(-snr/20);x=s2+z
    score,lags,t,tar=obs(x,target)
    base=baseline(score,lags,tar);k0,u0=kalman(score,lags,tar,.01,False);ka,ua=kalman(score,lags,tar,.01,True)
    rows.append(dict(speech=sf,scenario=scenario,seed=seed,snr=snr,baseline=evaluate(t,base,[na,nb]),fixed=evaluate(t,k0,[na,nb]),adaptive=evaluate(t,ka,[na,nb]),adaptive_unc=float(np.median(ua))))
(P/'adaptive_aggregate.json').write_text(json.dumps(rows,indent=2))
for name in ['separate','crossing','coincident','accelerating','abrupt_turn']:
 r=[x for x in rows if x['scenario']==name]; print(name,len(r),*[round(float(np.median([x[k][0] for x in r])),3) for k in ['baseline','fixed','adaptive']], 'adaptive improved',sum(x['adaptive'][0]<x['baseline'][0] for x in r),flush=True)
