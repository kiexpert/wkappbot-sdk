"""Fresh patch-domain check for adaptive complement; acoustic re-eval is exploratory."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_onset_adaptive_benchmark.py --data PATH --out PATH');raise SystemExit(0)
import argparse,collections,json,pathlib
import numpy as np,pyarrow.parquet as pq
from phase_onset import detect
from phase_onset_adaptive import evidence,adaptive
from phase_onset_benchmark import digest,SHA,case,synthetic,score,FS
def get_notes(data):
 q=pq.ParquetFile(data);meta=q.read(columns=['instrument_str','instrument_family_str','instrument_source_str','pitch','velocity','note_str']).to_pylist()
 by=collections.defaultdict(list)
 for i,m in enumerate(meta):
  if m['instrument_family_str']!='vocal' and 45<=m['pitch']<=81 and m['velocity'] in (75,100):by[(m['instrument_source_str'],m['instrument_str'])].append(i)
 # Match the original acoustic sampling exactly; fresh electric/synthetic patches use independent RNG.
 rng=np.random.default_rng(49217);fresh=np.random.default_rng(74429);sel={}
 for (kind,k),l in sorted(by.items()):
  ids={meta[i]['pitch']:i for i in l}
  if len(ids)>=6:sel[(kind,k)]=sorted((rng if kind=='acoustic' else fresh).choice(sorted(ids.values()),6,replace=False).tolist())
 wanted={i for v in sel.values() for i in v};audio={};idx=0
 for b in q.iter_batches(batch_size=16,columns=['audio']):
  for j in range(len(b)):
   i=idx+j
   if i not in wanted:continue
   p=b.column(0)[j].as_py();x=np.asarray(p['array'],float);assert len(x)==64000 and p['sampling_rate']==FS
   rr=np.sqrt(np.mean(x.reshape(-1,160)**2,axis=1));valid=np.flatnonzero(rr>=.01*max(rr))
   if not len(valid):raise ValueError('silent note')
   x=x[max(0,int(valid[0])*160-160):];x=x/max(1e-8,np.sqrt(np.mean(x[:min(len(x),FS)]**2)))
   audio[i]=x[:FS*2]
  idx+=len(b)
 return sel,audio,meta
def evaluate(records,mode,th,detail=False):
 tp=fp=fn=secondary=0;delay=[];rows=[]
 for it,s,g in records:
  pred=adaptive(s,g,th) if mode=='adaptive' else detect(s,g,mode,th)
  a,b,c,d,e=score(pred,it['truth']);tp+=a;fp+=b;fn+=c;delay+=d;secondary+=e
  if detail:rows.append(dict(**it,detected=pred,tp=a,fp=b,fn=c,secondary=e))
 return dict(tp=tp,fp=fp,fn=fn,secondary=secondary,f1=2*tp/max(1,2*tp+fp+fn),p95=float(np.percentile(delay,95)) if delay else None,rows=rows)
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 assert digest(a.data)==SHA
 by,audio,meta=get_notes(a.data);keys=sorted(k for kind,k in by if kind=='acoustic');rng=np.random.default_rng(5278);rng.shuffle(keys);fit=set(keys[::2])
 R={k:[] for k in ['fit','acoustic_recheck','electronic_fresh','synthetic_patch_fresh','analytic_fresh']}
 for (kind,k),ids in by.items():
  part=('fit' if k in fit else 'acoustic_recheck') if kind=='acoustic' else kind+'_patch_fresh' if kind=='synthetic' else 'electronic_fresh'
  for j in range(3):
   i,ix=ids[2*j:2*j+2]
   for m in ('single','overlap','quiet_overlap','retrigger','echo','sustain','noise'):
    x,lab=case(audio[i],audio[ix],m,49217+i);s,g=evidence(x)
    R[part].append((dict(id=k,note=meta[i]['note_str'],other=meta[ix]['note_str'],mode=m,truth=lab),s,g))
  print(part,k,flush=True)
 for seed in range(36):
  for m in ('constructive','destructive','vibrato','tremolo'):
   x,lab=synthetic((3000+seed if seed<12 else 80000+seed),m);s,g=evidence(x)
   R['fit' if seed<12 else 'analytic_fresh'].append((dict(id='analytic-'+str(seed),mode=m,truth=lab),s,g))
 # The only selection data are original FIT instruments and original FIT analytic signals.
 grid=[(r,f,fl,p,e) for r in (3.5,5,6) for f in (.30,.40,.50) for fl in (.08,.18,.32) for p in (.35,.60) for e in (3.5,100)]
 v=[evaluate(R['fit'],'adaptive',t) for t in grid];ix=max(range(len(v)),key=lambda i:(v[i]['f1'],-v[i]['fp']));frozen=grid[ix]
 arms={'rise':0,'flux':.4,'residual':5,'fused':(.4,4,1),'adaptive':frozen};out={}
 for m,t in arms.items():
  out[m]={'threshold':t,'groups':{}}
  for k,r in R.items():
   q=evaluate(r,m,t,True);out[m]['groups'][k]=q;print(m,k,len(r),'F1',round(q['f1'],4),'TP/FP/FN',q['tp'],q['fp'],q['fn'],'secondary',q['secondary'],'p95',q['p95'],flush=True)
 a.out.write_text(json.dumps(dict(arms=out,scope='Fit on original acoustic training patches; acoustic recheck not fresh. Independent electronic/synthetic instrument patches plus fresh analytic control seeds never used for threshold selection. Digital injection onset only. No production modification.'),indent=2))
if __name__=='__main__':main()
