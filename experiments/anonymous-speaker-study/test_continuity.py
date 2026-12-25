"""Fixed feature fixture tests only; no synthesized waveform or identity."""
import numpy as np
from continuity_test import temporal
d=(np.zeros(2),np.ones(2),(np.array([1,1,2,2]),np.array([[0.,0.],[2.,0.]]),np.array([2.,2.])))
def rows(xs,gap_after=None):
 out=[];clock=0
 for i,x in enumerate(xs):
  if i==gap_after:clock+=6400
  out.append((None if x is None else np.array([x,0.]),clock,clock+12800));clock+=12800
 return out
x=rows([0.2,0.4,.9,1.8,1.9])
assert temporal(x,d,'direct').tolist()==[1,1,-1,2,2]
assert temporal(x,d,'hysteresis').tolist()==[-1,1,-1,-1,2]
assert temporal(x,d,'continuity').tolist()==[-1,1,1,-1,2]
assert temporal(rows([.2,.4,.9],gap_after=2),d,'continuity').tolist()==[-1,1,-1]
assert temporal(rows([.2,.4,None,.9]),d,'continuity').tolist()==[-1,1,-1,-1]
print('fixed feature fixture: continuity relaxation, transition confirmation, gap reset, missing feature abstention PASS')
