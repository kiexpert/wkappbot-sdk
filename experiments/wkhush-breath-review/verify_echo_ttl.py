"""No-future-input and replay checks for independent echo TTL experiment."""
import argparse, json, pathlib
from echo_ttl_stress import Engine, fixture, label, pairs, simulate, CONDITIONS, ARMS

def main():
 p=argparse.ArgumentParser();p.add_argument('--lib',type=pathlib.Path,required=True);p.add_argument('--results',type=pathlib.Path,required=True);a=p.parse_args()
 old=json.loads(a.results.read_text());engine=Engine(a.lib);replayed=0;prefixes=0;pair_prefixes=0
 for name in CONDITIONS:
  x,g=fixture(982300,name);out,stats=engine.detect(x);alltimes=[t for t,_ in out]
  for cutoff in (400,800,1200,1800):
   if cutoff*16>=len(x):continue
   z,_=engine.detect(x[:cutoff*16])
   assert z==[(t,f) for t,f in out if t<=cutoff],(name,cutoff)
   prefixes+=1
  for mode,times in [('live',alltimes),('controlled',[v['t']+20 for v in g])]:
   times=sorted(set(times));lab,cov=label(times,g);m=pairs(x,times)
   row=next(r for r in old['rows'] if r['condition']==name and r['mode']==mode and r['seed']==0)
   assert row['coverage']==cov and row['actual_engine']==stats
   for k in ARMS:
    assert simulate(times,lab,g,m,k,int(len(x)/16))==row['arms'][k]
    replayed+=1
   # All scores at decision index j must match when the waveform is truncated
   # exactly at that decision time and all later t0s are removed.
   for j in (len(times)//3,len(times)//2):
    if j<=0 or j>=len(times) or (times[j]+45)*16>=len(x):continue
    sub=pairs(x[:(times[j]+45)*16],times[:j+1])
    assert sub=={k:v for k,v in m.items() if k[1]<=j},(name,mode,j)
    pair_prefixes+=1
 print(json.dumps(dict(replayed_exact_arm_rows=replayed,actual_engine_prefix_checks=prefixes,causal_wave_match_prefix_checks=pair_prefixes)))
if __name__=='__main__':main()
