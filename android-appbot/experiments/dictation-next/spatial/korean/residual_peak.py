"""Offline, review-only residual direction discovery; no speaker identities or raw output saved."""
import sys as _sys
if __name__ == "__main__":
 if "--run" not in _sys.argv[1:]:
  print("Review-only: explicit --run required; no work performed.")
  raise SystemExit(0)
 _sys.argv.remove("--run")
from benchmark import *
GRID=np.arange(-6,7)
# Freeze before heldout conditions. Suppress only high-specificity TF bins, identical factor
# in both channels; do NOT subtract estimated beam independently, which creates phase artifacts.
def extend(stereo,baseline):
 f,L,R,phase=tf(stereo); hi=(f>=1200)&(f<=5000); w=2*np.pi*f[hi]/FS
 energy=np.sqrt(np.abs(L[hi])*np.abs(R[hi]))
 cos=np.array([np.cos(phase[hi]-w[:,None]*d) for d in GRID])
 # Fixed original window eligibility and energy floor.
 original=energy.sum(axis=0); eligible=original>=max(1e-8,np.percentile(original,80)*.12)
 n=int(eligible.sum()); out=list(baseline); diag=[]
 if not n or not out or len(out)>=4:return out,diag
 W=energy.copy(); total=energy[:,eligible].sum(); original_best=np.argmax(cos,axis=0)
 # Start with strongest accepted original peak(s) in baseline support order.
 for j,d in enumerate(baseline):
  k=int(d-GRID[0]); other=np.abs(GRID-d)>=2
  # Phase evidence must favor the nominated direction relative to alternatives.
  good=(cos[k]>=.94)&(cos[k]-cos[other].max(axis=0)>=.035)&(np.abs(GRID[original_best]-d)<=1)
  W*=np.where(good,.04,1.)
  den=W.sum(axis=0); valid=eligible&(den>=original*.12)
  if not valid.any():break
  score=np.einsum('kft,ft->kt',cos,W)/np.maximum(den,1e-15)
  win=np.argmax(score[:,valid],axis=0)
  hist=np.bincount(win,minlength=len(GRID)); supp=hist/n
  # Relative support alone can explode after subtraction. Require fixed original
  # window denominator and absolute original high-frequency energy.
  for q in sorted(range(len(GRID)),key=lambda i:(-supp[i],abs(GRID[i]),GRID[i])):
   lag=int(GRID[q])
   if any(abs(lag-p)<2 for p in out) or supp[q]<.05:continue
   if (q>0 and supp[q]<=supp[q-1]) or (q<len(GRID)-1 and supp[q]<=supp[q+1]):continue
   good_q=(cos[q]>=.94)&(cos[q]-cos[np.abs(GRID-lag)>=2].max(axis=0)>=.035)
   absolute=float(W[:,eligible][good_q[:,eligible]].sum()/max(total,1e-20))
   if absolute<.015:continue
   out.append(lag);diag.append(dict(after=int(d),lag=lag,fixed_window_support=float(supp[q]),original_energy_support=absolute))
   if len(out)>=4:return out,diag
   break
 return out,diag

def load_sources():
 meta=json.loads((ROOT/'meta.json').read_text())+json.loads((ROOT/'heldout_meta.json').read_text());sources={}
 for m in meta:
  p=ROOT/f"{m['row']}.f32"; assert sha(p)==m['pcm_sha256'];sources[m['row']]=np.fromfile(p,dtype='<f4')
 return sources
def fixture(rows,start,gains,lags,noise=False):
 spec=dict(rows=rows,start=start,gain_db=gains,lag=lags,duration=16.)
 mix,speech,noise_true,refs,_=build(spec,sources)
 return (mix if noise else speech),refs
def eval_case(name,rows,start,gains,lags,noise):
 mix,refs=fixture(rows,start,gains,lags,noise);t=time.perf_counter()
 res,pd=periodic_residual(mix);old,bdiag=blind_lags(res);new,diag=extend(res,old)
 prev=separate(res,old);next=separate(res,new);a,_=assignment(prev,refs);b,_=assignment(next,refs)
 def one(ys,ass,i):
  if i not in ass:return dict(lag=None,sisdr=None,f1=0.)
  j=ass[i];y=ys[j];s=refs[i];return dict(lag=j,sisdr=sisdr(y,s),f1=activity(y,s)['f1'])
 out=dict(name=name,spec=dict(rows=rows,start=start,gains_db=gains,lags=lags,music=noise),period=pd,baseline=old,candidate=new,add=diag,rows=[],wall_s=time.perf_counter()-t)
 for i,row in enumerate(rows):
  x=one(prev,a,i);y=one(next,b,i);x['lag']=None if x['lag'] is None else old[x['lag']];y['lag']=None if y['lag'] is None else new[y['lag']]
  out['rows'].append(dict(row=row,true_lag=lags[i],gain_db=gains[i],baseline=x,candidate=y))
 # Exact direction recall and spurious directions; reference identity only eval.
 out['direction']={k:dict(exact=len(set(v)&set(lags)),false=len(set(v)-set(lags))) for k,v in [('baseline',old),('candidate',new)]}
 print(name,old,new,diag,out['direction'],[(r['true_lag'],r['baseline']['sisdr'],r['candidate']['sisdr']) for r in out['rows']],flush=True)
 return out
sources=load_sources()
if __name__=='__main__':
 import sys
 dev=[('dev_prior_four',[150,350,250,180],[.6,1.2,0.,.9],[0,-6,-9,-12],[-5,-2,2,5],True)]
 hold=[
  ('four_new_no_music',[30,300,250,180],[.4,1.,.1,1.8],[0,-5,-8,-12],[-5,-2,2,5],False),
  ('four_new_music',[30,300,250,180],[.4,1.,.1,1.8],[0,-5,-8,-12],[-5,-2,2,5],True),
  ('four_reverse_music',[30,300,250,180],[1.5,0.,1.1,.4],[-12,-8,-5,0],[5,2,-2,-5],True),
  ('four_close_no_music',[30,300,250,180],[.2,1.,0.,1.7],[0,-6,-9,-12],[-5,-3,1,3],False),
  ('two_new_music',[30,300],[.35,.9],[0,-9],[-3,5],True),
  ('two_new_clean',[30,300],[.35,.9],[0,-9],[-3,5],False),
  ('one_clean',[30],[.35],[0],[-3],False)]
 cases=dev if '--dev' in sys.argv else hold
 results=[eval_case(*case) for case in cases]
 pathlib.Path('residual_dev.json' if '--dev' in sys.argv else 'residual_results.json').write_text(json.dumps(results,indent=2))
