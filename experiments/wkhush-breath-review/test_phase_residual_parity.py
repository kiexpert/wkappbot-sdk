"""Run actual scalar C++ kernel against Python complex-spectrum evidence."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python test_phase_residual_parity.py EXE');raise SystemExit(0)
import numpy as np,subprocess,json
from phase_onset import signals,N,HOP,WIN
from phase_onset_benchmark import synthetic
def main(exe):
 rows=0
 for i in range(5):
  for mode in ['constructive','destructive','vibrato','tremolo']:
   x,_=synthetic(680+i,mode);s,_=signals(x)
   w=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP];z=np.fft.rfft(w*WIN)
   vals=np.c_[np.stack((z.real,z.imag),axis=2).reshape(len(z),-1),s[:,1:6]]
   raw='\n'.join(' '.join(format(v,'.17g') for v in row) for row in vals)+'\n'
   r=subprocess.run([exe],input=raw,text=True,capture_output=True,check=True)
   print(mode,r.stdout.strip(),flush=True);rows+=len(vals)
 print('total parity rows',rows,flush=True)
if __name__=='__main__':main(sys.argv[1])
