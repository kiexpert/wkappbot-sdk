"""Adaptive onset research: complement residual novelty with noise-aware flux."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_onset_adaptive.py (imported by phase_onset_adaptive_benchmark.py)');raise SystemExit(0)
import numpy as np
from phase_onset import signals,detect,N,HOP,WIN,KEEP,EPS
def evidence(x):
    s,g=signals(x)
    frames=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
    p=np.abs(np.fft.rfft(frames*WIN))[:,KEEP]**2+EPS
    flat=np.exp(np.mean(np.log(p),axis=1))/np.mean(p,axis=1)
    db=10*np.log10(np.mean(frames*frames,axis=1)+EPS)
    extra=np.zeros((len(g),4))
    for i in range(2,len(g)):
        prior=s[max(2,i-12):i,2]
        prior_phase=s[max(2,i-12):i,3]
        if len(prior)<8:continue
        extra[i]=np.median(flat[max(0,i-12):i]),np.median(prior),np.median(prior_phase),db[i]-db[i-2]
    return np.c_[s,extra],g
def adaptive(s,g,threshold,hold=7):
    res,flux,flat,prior,rise=threshold
    out=[];last=-1000;prev=False
    for i in range(2,len(g)):
        # Keep clean/resonant path sensitive to relative novelty. Use flux
        # fallback when preceding context is broad/noisy or unstable.
        noisy=s[i,6]>=flat or s[i,7]>=prior
        # A fast gain increase on stable resonant history is an additional
        # evidence path; smooth tremolo can still cause false candidates.
        energy=rise<100 and s[i,0]>0 and s[i,9]>=rise and s[i,8]<.055
        hit=bool(s[i,4]>=res or (noisy and s[i,1]>=flux) or energy) and g[i]
        if hit and not prev and i-last>=hold:out.append(i*10);last=i
        prev=hit
    return out
