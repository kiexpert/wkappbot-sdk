"""Review-only REPET-inspired recurrence mask. No reference at inference."""
if __name__ == '__main__':
    print('Library module; run coupled.py --run or test_coupled.py --run.')
    raise SystemExit(0)
import numpy as np
from scipy.signal import stft,istft
FS=16000; OP=dict(fs=FS,nperseg=1024,noverlap=896); HOP=128
def estimate(x,min_score=.18,min_contrast=.16):
    x=np.asarray(x,dtype='float64')
    if x.ndim!=1 or not np.isfinite(x).all() or len(x)<4*FS or np.max(abs(x))<1e-7:
        return x.copy(),dict(accepted=False,reason='input')
    f,_,X=stft(x,**OP); P=abs(X)**2
    feat=np.log1p(P/(np.median(P,axis=1,keepdims=True)+1e-10))
    feat-=feat.mean(1,keepdims=True);feat/=np.linalg.norm(feat,axis=0,keepdims=True)+1e-10
    lo=int(.70*FS/HOP);hi=min(int(3.6*FS/HOP),P.shape[1]//3)
    if hi<=lo:return x.copy(),dict(accepted=False,reason='too-few-repeat-cycles')
    ks=np.arange(lo,hi+1);corr=np.array([np.mean(np.sum(feat[:,k:]*feat[:,:-k],axis=0)) for k in ks])
    j=int(np.argmax(corr));lag=int(ks[j]);score=float(corr[j]);contrast=score-float(np.median(corr))
    if score<min_score or contrast<min_contrast:return x.copy(),dict(accepted=False,reason='weak-recurrence',lag=lag,score=score,contrast=contrast)
    bg=np.zeros_like(P)
    for phase in range(lag):
        ids=np.arange(phase,P.shape[1],lag)
        if len(ids)<3:continue
        bg[:,ids]=np.quantile(P[:,ids],.35,axis=1)[:,None]
    weight=np.sqrt(np.maximum(.04,1-np.minimum(.96,1.05*bg/(P+1e-12))))
    y=istft(X*weight,**OP)[1][:len(x)]
    if not np.isfinite(y).all() or np.max(abs(y))>1.5*np.max(abs(x)):return x.copy(),dict(accepted=False,reason='output-bound')
    return y,dict(accepted=True,lag=lag,period_secs=lag*HOP/FS,score=score,contrast=contrast,min_gain=float(weight.min()),max_gain=float(weight.max()))
