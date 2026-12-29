"""C++/Python complex-spectrum parity on actual heldout instrument-note mixtures."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_hard_cpp_parity.py --data FILE --exe FILE');raise SystemExit(0)
import argparse,pathlib,subprocess
import numpy as np
from phase_onset_hard_stress import load_notes,synth_fixture,sha,SHA
from phase_onset import signals,N,HOP,WIN
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--exe',required=True);a=p.parse_args()
 if sha(a.data)!=SHA:raise SystemExit('input hash mismatch')
 sel,notes,meta=load_notes(a.data);n=0
 for (kind,k),ids in sel.items():
  for cond in ('clean','tempo3_echo_pink0dB'):
   x,_=synth_fixture([notes[i] for i in ids[:3]],cond,3777+ids[0]);s,_=signals(x)
   w=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP];z=np.fft.rfft(w*WIN)
   vals=np.c_[np.stack((z.real,z.imag),axis=2).reshape(len(z),-1),s[:,1:6]]
   raw='\n'.join(' '.join(format(v,'.17g') for v in row) for row in vals)+'\n'
   r=subprocess.run([a.exe],input=raw,text=True,capture_output=True,check=True);print(kind,k,cond,r.stdout.strip(),flush=True);n+=len(vals)
 print('total parity rows',n,flush=True)
if __name__=='__main__':main()
