"""Fresh resonator controls with harsh gain/noise/echo, frozen thresholds."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_analytic_hard_stress.py --out FILE [--workers 4]');raise SystemExit(0)
import argparse,concurrent.futures,json,pathlib
import numpy as np
from phase_onset_benchmark import synthetic,FS
from phase_onset_hard_stress import BASE,BAND,match,pink,aggregate
from phase_onset import detect
from phase_onset_adaptive import adaptive
from phase_dense_onset import band_evidence,local_events
def one(task):
 seed,mode,cond=task;x,truth=synthetic(seed,mode);rng=np.random.default_rng(seed+197)
 if cond in ('echo','echo_pink0'):
  dry=x.copy()
  for dt,g in [(13,.37),(37,-.28),(82,.22),(161,.12)]:
   j=int(dt*16);x[j:]+=g*dry[:-j]
 if cond in ('pink10','pink0','pink-6','echo_pink0'):
  z=pink(rng,len(x));snr=10 if cond=='pink10' else -6 if cond=='pink-6' else 0
  x+=z*np.sqrt(np.mean(x*x))/max(1e-10,np.sqrt(np.mean(z*z)))*10**(-snr/20)
 x/=max(1,np.max(abs(x))/.85)
 if cond=='quiet24':x*=10**(-24/20)
 s,g,b=band_evidence(x)
 arms={'rise':detect(s,g,'rise',0),'flux':detect(s,g,'flux',.4),'residual':detect(s,g,'residual',5),'adaptive':adaptive(s,g,BASE),'band_local':local_events(s,g,b,BAND)}
 return dict(seed=seed,mode=mode,condition=cond,truth=truth,arms={k:dict(candidates=v,tol60=match(v,truth,60),tol30=match(v,truth,30)) for k,v in arms.items()})
def main():
 p=argparse.ArgumentParser();p.add_argument('--out',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=4);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 modes=('constructive','destructive','vibrato','tremolo');conds=('clean','quiet24','echo','pink10','pink0','pink-6','echo_pink0')
 tasks=[(seed,m,c) for seed in range(81000,81012) for m in modes for c in conds];rows=[]
 with concurrent.futures.ProcessPoolExecutor(max_workers=max(1,min(8,a.workers))) as ex:
  for i,r in enumerate(ex.map(one,tasks,chunksize=2),1):
   rows.append(r)
   if i%48==0 or i==len(tasks):print(i,'/',len(tasks),flush=True)
 summary={}
 for m in modes:
  summary[m]={c:{k:aggregate([r for r in rows if r['mode']==m and r['condition']==c],k,'tol60') for k in rows[0]['arms']} for c in conds}
 for c in conds:
  print('destructive',c,[(k,v['last'],v['fp']) for k,v in summary['destructive'][c].items()],flush=True)
 a.out.write_text(json.dumps(dict(summary=summary,rows=rows,scope='Fresh synthetic resonator controls, no music. Known digital reexcitation; frozen prior thresholds.'),indent=2))
if __name__=='__main__':main()
