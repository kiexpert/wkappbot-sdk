"""Prefix invariance checks for research onset scores and detectors."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python test_phase_causality.py --run');raise SystemExit(0)
import numpy as np
from phase_onset import signals,detect
from phase_onset_adaptive import evidence,adaptive
from phase_dense_onset import band_evidence,local_events
def main():
 rng=np.random.default_rng(901);x=rng.normal(0,.1,16000);s,g=signals(x);a,h=evidence(x);d,j,k=band_evidence(x);n=0
 for i in range(100):
  y=x[:i*160];ss,gg=signals(y);aa,hh=evidence(y);dd,jj,kk=band_evidence(y)
  for t,u in [(ss,s),(aa,a),(dd,d),(kk,k)]:np.testing.assert_allclose(t,u[:i+1],atol=1e-12);n+=1
  for t,u in [(gg,g),(hh,h),(jj,j)]:np.testing.assert_array_equal(t,u[:i+1]);n+=1
  for mode,th in [('rise',0),('fused',(.2,2.5,1.8))]:assert detect(ss,gg,mode,th)==[z for z in detect(s,g,mode,th) if z<=i*10];n+=1
  t=(5,.4,.18,.6,100);assert adaptive(aa,hh,t)==[z for z in adaptive(a,h,t) if z<=i*10];n+=1
  t=((5,.4,.08,.6,100),5,3);assert local_events(dd,jj,kk,t)==[z for z in local_events(d,j,k,t) if z<=i*10];n+=1
 print('prefix assertions',n,'PASS')
if __name__=='__main__':main()
