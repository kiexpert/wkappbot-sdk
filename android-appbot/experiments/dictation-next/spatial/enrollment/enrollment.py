"""Review-only stereo enrollment; no microphone, file, or automatic ASR switching."""
from __future__ import annotations
import numpy as np
from scipy import signal
SR=16000; FRAME=512; HOP=128; ENROLL_SECONDS=2.4; MIN_SAMPLES=int(SR*ENROLL_SECONDS); MAX_SAMPLES=288000
GRID=np.arange(-4,4.01,.5)

def validate(x,p):
    x=np.asarray(x,dtype=np.float64); p=np.asarray(p,dtype=np.float64)
    if x.ndim!=2 or x.shape[0]!=2 or not MIN_SAMPLES<=x.shape[1]<=MAX_SAMPLES: raise ValueError('expected bounded 16k stereo capture')
    if p.ndim!=1 or len(p)!=MIN_SAMPLES//FRAME or not np.isfinite(p).all() or np.any((p<0)|(p>1)): raise ValueError('expected fresh native 512-sample VAD scores for first 2.4s')
    if not np.isfinite(x).all() or np.max(np.abs(x))>1.: raise ValueError('expected normalized finite PCM')
    return x,p

def stft(x):
    f,t,z=signal.stft(x,fs=SR,nperseg=FRAME,noverlap=FRAME-HOP,axis=-1)
    return f,t,np.moveaxis(z,0,-1)

def interval_evidence(f,t,X,p,lo,hi):
    band=(f>=500)&(f<=5000);phase=np.exp(2j*np.pi*f[band,None]*GRID[None,:]/SR)
    i=np.arange(len(p));voiced=(p>=.5)&(i*FRAME>=lo*SR)&((i+1)*FRAME<=hi*SR)
    ids=np.clip((t*SR/FRAME).astype(int),0,len(p)-1)
    mask=(t>=lo+.016)&(t<hi-.016)&voiced[ids]
    count=int(voiced.sum())
    if count<5 or not mask.any(): return dict(voiced=count,lag=None,score=None,margin=None)
    xx=X[band][:,mask,:];cross=np.mean(xx[:,:,1]*xx[:,:,0].conj(),axis=1)
    w=abs(cross);w=w/(w+np.quantile(w,.40)+1e-12)
    coh=abs(cross)/(np.sqrt(np.mean(abs(xx[:,:,0])**2,axis=1)*np.mean(abs(xx[:,:,1])**2,axis=1))+1e-12)
    w*=coh
    sc=np.real((cross/(abs(cross)+1e-12)*w)@phase)/(w.sum()+1e-12)
    j=int(sc.argmax());return dict(voiced=count,lag=float(GRID[j]),score=float(sc[j]),margin=float(sc[j]-np.max(sc[abs(GRID-GRID[j])>=1.5])))

def accepted_lag(a,b):
    # Never promote an individual high-confidence interval when another disagrees.
    for z in (a,b):
        if z['voiced']<5 or z['lag'] is None or z['score'] is None or z['margin'] is None: return None
        if not np.isfinite([z['lag'],z['score'],z['margin']]).all() or abs(z['lag'])>4 or z['score']<.50 or z['margin']<.08: return None
    if abs(a['lag']-b['lag'])>.5:return None
    return (a['lag']+b['lag'])/2

def enrollment(x,p):
    x,p=validate(x,p);f,t,X=stft(x)
    a,b=interval_evidence(f,t,X,p,0,1.2),interval_evidence(f,t,X,p,1.2,2.4)
    return accepted_lag(a,b),[a,b]

def review_candidate(x,p):
    x,p=validate(x,p);f,t,X=stft(x);F,T,_=X.shape
    a,b=interval_evidence(f,t,X,p,0,1.2),interval_evidence(f,t,X,p,1.2,2.4)
    evidence=[a,b]; init=accepted_lag(a,b)
    if init is None:return None,evidence,None
    band=(f>=300)&(f<=3200);phase=np.exp(2j*np.pi*f[band,None]*GRID[None,:]/SR)
    est=np.full(T,init);prior=init;step=31;beg=int(np.searchsorted(t,2.4))
    for lo in range(beg,T,step):
        hi=min(T,lo+step);xx=X[band,lo:hi];cross=np.mean(xx[:,:,1]*xx[:,:,0].conj(),axis=1)
        w=abs(cross);w=w/(w+np.quantile(w,.40)+1e-12)
        sc=np.real((cross/(abs(cross)+1e-12)*w)@phase)/(w.sum()+1e-12)
        sc[abs(GRID-prior)>1]=-10;j=int(sc.argmax());d=float(GRID[j]);c=float(sc[j])
        if c<.4:d=prior
        est[lo:hi]=d;prior=d
    out=np.zeros((F,T),complex)
    for k in range(T):
        steer=np.column_stack((np.ones(F),np.exp(-2j*np.pi*f*est[k]/SR)))
        z=X[:,max(0,k-15):min(T,k+16),:]
        R=np.einsum('ftm,ftn->fmn',z,z.conj())/z.shape[1]
        lam=.1*np.trace(R,axis1=1,axis2=2).real/2+1e-9
        R+=lam[:,None,None]*np.eye(2)[None,:,:]
        w=np.linalg.solve(R,steer[:,:,None])[:,:,0];w/=np.maximum(np.sum(steer.conj()*w,axis=1).real,1e-10)[:,None]
        out[:,k]=np.sum(w.conj()*X[:,k],axis=1)
    _,y=signal.istft(out,fs=SR,nperseg=FRAME,noverlap=FRAME-HOP)
    return y[:x.shape[1]],evidence,est
