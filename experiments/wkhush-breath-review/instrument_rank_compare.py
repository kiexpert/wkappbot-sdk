"""Same fresh sources, frozen score v1 vs v2; no lexical claims."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python instrument_rank_compare.py --cli PATH --input DIR --v1 FILE --v2 FILE --out FILE")
    raise SystemExit(0)
import argparse,json,pathlib
import numpy as np
from scipy.special import expit
from instrument_rank import features,events,load_music
from karaoke_stress import speed
def main():
 p=argparse.ArgumentParser();p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--input',type=pathlib.Path,required=True);p.add_argument('--v1',type=pathlib.Path,required=True);p.add_argument('--v2',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 arms=[json.loads(x.read_text()) for x in [a.v1,a.v2]]
 out=[]
 for key,x in load_music(a.input).items():
  for r in (1,1.5,3):
   y=speed(x,r);ts=events(a.cli,y);v=features(y,ts);d=dict(id=key,rate=r,n=len(v))
   for j,m in enumerate(arms,1):
    z=np.c_[np.ones(len(v)),(v-np.array(m['mean']))/np.maximum(m['std'],1e-6)]@m['coefficients']
    d['retained_v'+str(j)]=int(np.sum(expit(z)>=m['threshold']))
   out.append(d);print(d,flush=True)
 a.out.write_text(json.dumps(out,indent=2))
if __name__=='__main__':main()
