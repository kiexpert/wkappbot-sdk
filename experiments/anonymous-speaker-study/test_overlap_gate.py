import numpy as np
from overlap_gate import Overlap
class Fake:
 def __init__(self,start,length):self.start=start;self.length=length
 def run(self,*args):
  y=np.zeros((1,589,7))
  y[0,self.start:self.start+self.length,4]=1
  return [y]
m=Overlap.__new__(Overlap);m.input='x';m.output='y';m.min_frames=15
x=np.ones(160000)
m.s=Fake(10,14);assert not m.query(x)
m.s=Fake(10,15);assert m.query(x)
m.s=Fake(300,20);assert not m.query(np.ones(16000))
m.s=Fake(0,15);assert m.query(np.ones(16000))
print('four fixed duration/padding controls PASS')
