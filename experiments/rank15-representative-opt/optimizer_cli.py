"""Experimental read-only CLI. Exact medoid default. Shortlist mode opt-in."""
import argparse,json,pathlib
from representative_optimizer import load_core,load_rows,cohort,optimize_group,full_group,threshold_group
def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('--core',default=str(pathlib.Path(__file__).resolve().parent.parent/'rank15-expansion'/'rank15_core.py'))
 p.add_argument('--input',required=True,nargs='+');p.add_argument('--output',required=True);p.add_argument('--budget',type=int,default=4,help='unknown-label per-acoustic-stratum target')
 p.add_argument('--target-per-label',type=int,choices=[8,16,32,64],default=32,help='target for explicitly verified label groups only; no label promotion')
 p.add_argument('--cohort',type=int,default=64);p.add_argument('--shortlist',type=int,default=12);p.add_argument('--shift',type=int,default=3);p.add_argument('--tail',type=float,default=.25)
 p.add_argument('--mode',choices=['full','shortlist-experiment','threshold-experiment'],default='full');p.add_argument('--threshold',type=int,default=150,help='diagnostic exact DTW cutoff, not recognition correctness');p.add_argument('--replace-output',action='store_true');p.add_argument('--seed',type=int,default=20261229)
 a=p.parse_args()
 if not (0<a.budget<=a.shortlist<=a.cohort and a.target_per_label<=a.cohort and 0<=a.shift<=8 and a.tail>=0):p.error('require budget <= shortlist <= cohort; target-per-label <= cohort; 0<=shift<=8; tail>=0')
 out=pathlib.Path(a.output).resolve()
 if out in {pathlib.Path(x).resolve() for x in a.input} or out==pathlib.Path(a.core).resolve():p.error('refusing to overwrite input/core')
 if out.exists() and not a.replace_output:p.error('output exists; use --replace-output for output only')
 if a.threshold<0:p.error('threshold must be nonnegative')
 core=load_core(a.core);rows,audit=load_rows(a.input,core);groups=[]
 for key,picked,total,unique in cohort(rows,a.cohort,a.seed):
  rr=[r for r,w in picked];w=[w for r,w in picked];target=a.target_per_label if key[0]=='verified-label' else a.budget;b=min(target,len(rr))
  if a.mode=='full':rep,metrics=full_group(rr,w,core,b,tail=0.)
  elif a.mode=='threshold-experiment':rep,metrics=threshold_group(rr,core,b,a.threshold)
  else:rep,metrics=optimize_group(rr,w,core,b,max(a.shortlist,b),a.shift,a.tail)
  groups.append({'stratum':key,'target':target,'observations':total,'unique24':unique,'evaluated':len(rr),'representatives':rep,'metrics':metrics,'additional_candidates_available':len(rr)>b})
 out.write_text(json.dumps({'experimental_only':True,'cohort_restricted':True,'canonical_updates':0,'pruned_rows':0,'confirmed_hits':0,'source_audit':audit,'representative_groups':groups,'parameters':vars(a)|{'input':None,'output':None,'core':None}},indent=2));print(json.dumps({'groups':len(groups),'representatives':sum(len(g['representatives']) for g in groups),**audit,'canonical_updates':0}))
if __name__=='__main__':main()
