"""Causal instrument onset evidence: energy, spectral flux, complex prediction residual."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_onset.py (imported by phase_onset_benchmark.py)');raise SystemExit(0)
import numpy as np
FS=16000; HOP=160; N=512; EPS=1e-12
WIN=np.hanning(N); F=np.fft.rfftfreq(N,1/FS); KEEP=(F>=80)&(F<=7000)
EDGES=np.arange(300,3700,200)
BANDS=np.array([(F>=a)&(F<a+200) for a in EDGES])
def signals(x):
    x=np.asarray(x,dtype=float)
    w=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
    X=np.fft.rfft(w*WIN);A=np.abs(X);Z=X[:,KEEP];a=A[:,KEEP];rms=np.sqrt(np.mean(w*w,axis=1))
    db=20*np.log10(rms+EPS);band=10*np.log10(A*A@BANDS.T+EPS)
    n=len(w);out=np.zeros((n,6));local=np.full(n,False)
    for i in range(2,n):
        local[i]=db[i]>=max(-75,np.max(db[max(0,i-24):i+1])-32)
        # Original candidate trigger uses absolute rise and multiple band rises over 20ms.
        out[i,0]=float(db[i]>=max(-75,np.max(db[max(0,i-24):i+1])-28) and db[i]-db[i-2]>=2 and np.count_nonzero(band[i]-band[i-2]>=3)>=3)
        denom=max(np.sum(a[i]),np.sum(a[i-1]),EPS)
        out[i,1]=np.sum(np.maximum(a[i]-a[i-1],0))/denom
        # Extrapolate phase using previous two observations. Use the previous amplitude
        # as a robust short-horizon estimate, rather than amplifying a transient.
        unit=Z[i-1]*np.conj(Z[i-2]);unit/=np.maximum(np.abs(unit),EPS)
        pred=Z[i-1]*unit
        out[i,2]=np.sum(np.abs(Z[i]-pred))/denom
        # phase difference only where previous and current magnitudes are reliable;
        # prior silence cannot support phase, so spectral rise covers that branch.
        weight=np.minimum(np.minimum(a[i-2],a[i-1]),a[i]); reliable=weight>=max(np.max(a[i-1])*0.015,EPS)
        weight*=reliable
        # bounded circular deviation, independent of absolute phase/phase wrapping.
        phase=np.abs(np.angle(Z[i]*np.conj(pred)))/np.pi
        out[i,3]=np.sum(phase*weight)/max(np.sum(weight),EPS)
        # Robust novelty against the acoustic track's trailing context; 80ms min.
        prev=out[max(2,i-12):i,2]
        if len(prev)>=8:
            m=np.median(prev);mad=np.median(np.abs(prev-m))
            out[i,4]=max(0,out[i,2]-m)/(0.12+1.4826*mad)
            # Large phase discontinuity can represent destructive excitation, so
            # no positive-energy requirement; require magnitude-supported phase
            # and compare phase AND complex residual to existing local motion.
            pp=out[max(2,i-12):i,3];pm=np.median(pp);pd=np.median(np.abs(pp-pm))
            out[i,5]=max(0,out[i,3]-pm)/(0.045+1.4826*pd)
    return out,local
def detect(scores,gate,mode,threshold,hold=7):
    out=[];last=-1000;prev=False
    for i in range(2,len(gate)):
        if mode=='rise':hit=bool(scores[i,0]) and gate[i]
        elif mode=='flux':hit=bool(scores[i,1]>=threshold) and gate[i]
        elif mode=='complex':hit=bool(scores[i,2]>=threshold) and gate[i]
        elif mode=='phase':hit=bool(scores[i,3]>=threshold) and gate[i]
        elif mode=='residual':hit=bool(scores[i,4]>=threshold) and gate[i]
        elif mode=='fused':
            # Competing evidence paths: flux for new bands/new source, phase
            # novelty for a strong existing resonance even when energy falls.
            f,p,c=threshold
            hit=bool(scores[i,1]>=f or (scores[i,5]>=p and scores[i,4]>=c)) and gate[i]
        else:raise ValueError(mode)
        if hit and not prev and i-last>=hold:out.append(i*10);last=i
        prev=hit
    return out
