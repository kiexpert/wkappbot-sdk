"""Controlled exact-equivalence timing, using normalized candidate manifests."""
import argparse,json,time,pathlib
import numpy as np
from representative_optimizer import load_rows,load_core,cohort
from threshold_selection import exact_reference,exact_incremental
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--core',required=True);p.add_argument('--input',nargs='+',required=True);p.add_argument('--out',required=True);p.add_argument('--replace-output',action='store_true');p.add_argument('--threshold',type=int,default=150)
 a=p.parse_args();out=pathlib.Path(a.out).resolve()
 if out in {pathlib.Path(x).resolve() for x in a.input+[a.core]} or (out.exists() and not a.replace_output):p.error('refusing to overwrite input/core/existing output')
 R=load_core(a.core);rows,audit=load_rows(a.input,R)
 result=[];common=ref=inc=0.
 for k,picked,total,uniq in cohort(rows,64,20261229):
  arr=np.stack([r['codes'] for r,w in picked]);t=time.perf_counter();D=np.stack([R.dtw24_batch(q,arr) for q in arr]);common+=time.perf_counter()-t
  n=len(D);rtime=[];itime=[]
  for z in range(3):
   methods=[(exact_reference,rtime),(exact_incremental,itime)]
   if z%2:methods.reverse()
   rr={}
   for f,ts in methods:
    t=time.perf_counter();r,near=f(D,n,a.threshold);ts.append(time.perf_counter()-t);rr[f.__name__]=(r,near)
   np.testing.assert_array_equal(rr['exact_reference'][0],rr['exact_incremental'][0]);np.testing.assert_array_equal(rr['exact_reference'][1],rr['exact_incremental'][1])
  ref+=float(np.median(rtime));inc+=float(np.median(itime));result.append({'stratum':k,'candidate_n':n,'prefix_equivalent':True})
 out={'audit':audit,'strata':len(result),'all_3_repeats_exact_equal':True,'common_matrix_s':common,'reference_selection_s':ref,'incremental_selection_s':inc,'selection_speedup':ref/inc,'overall_speedup':(common+ref)/(common+inc),'results':result,'threshold':a.threshold,'canonical_updates':0}
 open(a.out,'w').write(json.dumps(out,indent=2));print({k:v for k,v in out.items() if k!='results'})
if __name__=='__main__':main()
