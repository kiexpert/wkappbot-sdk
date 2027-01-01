"""Research-only band-local onset evidence for close/overlapping isolated notes."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_dense_onset.py (imported by phase_dense_benchmark.py)');raise SystemExit(0)
import numpy as np
from phase_onset import N,HOP,WIN,F,EPS
from phase_onset_adaptive import evidence,adaptive
# Nonoverlapping bands, no claim that a band is an independent source.
EDGES=[80,250,500,1000,2000,4000,7001]
def band_evidence(x):
 s,g=evidence(x);w=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
 X=np.fft.rfft(w*WIN);A=np.abs(X);R=np.zeros((len(w),len(EDGES)-1))
 for j,(a,b) in enumerate(zip(EDGES,EDGES[1:])):
  mask=(F>=a)&(F<b);z=X[:,mask];mag=A[:,mask]
  u=z[1:-1]*np.conj(z[:-2]);u/=np.maximum(np.abs(u),EPS);pred=z[1:-1]*u
  denom=np.maximum(np.maximum(mag[2:].sum(1),mag[1:-1].sum(1)),EPS)
  residual=np.abs(z[2:]-pred).sum(1)/denom
  mass=mag[2:].sum(1)/np.maximum(A[2:].sum(1),EPS)
  for i in range(10,len(w)):
   k=i-2;h=residual[max(0,k-12):k];m=np.median(h);d=np.median(np.abs(h-m))
   if mass[k]>=.025:R[i,j]=max(0,residual[k]-m)/(0.12+1.4826*d)
 return s,g,R
def local_events(s,g,b,threshold):
 base,band_threshold,cool=threshold
 # Existing adaptive candidate + band-local rescue with separate cooldown.
 # Coincident band changes in the current frame represent one event.
 primary=adaptive(s,g,base,hold=cool)
 local=np.full(b.shape[1],-10000);out=[];prev=np.zeros(b.shape[1],bool);last=-1000
 for i in range(2,len(g)):
  hit=(b[i]>=band_threshold)&g[i]
  new=hit&~prev&((i-local)>=cool);prev=hit
  local[new]=i
  if np.count_nonzero(new)>=2 and i-last>=2:
   out.append(i*10);last=i
 # Merge within ±10ms using already observed timestamps in sorted order;
 # streaming implementation can suppress a later coincident duplicate.
 merged=[]
 for t in sorted(primary+out):
  if not merged or t-merged[-1]>10:merged.append(t)
 return merged
