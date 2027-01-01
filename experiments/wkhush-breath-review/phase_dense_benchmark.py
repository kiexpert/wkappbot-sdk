"""Dense starts on new isolated-note recordings, with previous patch IDs and known digital insertions."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_dense_benchmark.py --data PATH --out PATH');raise SystemExit(0)
import argparse, pathlib, json, collections
import numpy as np, pyarrow.parquet as pq
from phase_onset_benchmark import digest,SHA,FS
from phase_dense_onset import band_evidence,local_events
from phase_onset import detect
from phase_onset_adaptive import adaptive
BASE=(5,.4,.08,.6,100)
def get(data):
 q=pq.ParquetFile(data);meta=q.read(columns=['instrument_str','instrument_family_str','instrument_source_str','pitch','velocity','note_str']).to_pylist();g=collections.defaultdict(dict)
 for i,r in enumerate(meta):
  if r['instrument_family_str']=='vocal' or r['velocity'] not in (25,127) or not 45<=r['pitch']<=81:continue
  g[(r['instrument_source_str'],r['instrument_str'])][r['pitch']]=i
 rng=np.random.default_rng(811);sel={k:sorted(rng.choice(sorted(v.values()),6,replace=False)) for k,v in sorted(g.items()) if len(v)>=6};wanted={int(i) for v in sel.values() for i in v};audio={};idx=0
 for b in q.iter_batches(batch_size=16,columns=['audio']):
  for j in range(len(b)):
   i=idx+j
   if i not in wanted:continue
   a=b.column(0)[j].as_py();x=np.asarray(a['array'],float);assert len(x)==64000 and a['sampling_rate']==FS
   rr=np.sqrt(np.mean(x.reshape(-1,160)**2,axis=1));v=np.flatnonzero(rr>=.01*max(rr));x=x[max(0,int(v[0])*160-160):][:FS*2].copy()
   x/=max(1e-8,np.sqrt(np.mean(x[:FS]**2)));n=min(800,len(x));x[-n:]*=np.linspace(1,0,n);audio[i]=x
  idx+=len(b)
 return sel,audio,meta
def fixture(v,spacing,echo=False):
 y=np.zeros(3*FS);times=[.24,.93,.93+spacing/1000]
 for i,t in enumerate(times):
  z=v[i] if not echo or i!=2 else v[1]
  n=int(t*FS);gain=(1,.7,.6)[i] if not echo or i!=2 else .45
  l=min(len(z),len(y)-n);y[n:n+l]+=z[:l]*gain
 return y/max(1,np.max(np.abs(y))/.85),[t*1000 for t in (times[:2] if echo else times)]
def match(pred,truth,tol):
 p=sorted(pred);taken=set();tp=last=0
 for j,t in enumerate(truth):
  for i,z in enumerate(p):
   if i not in taken and 0<=z-t<=tol:
    taken.add(i);tp+=1;last+=j==len(truth)-1;break
 return tp,len(p)-tp,len(truth)-tp,last
def evaluate(records,m,th,tol=30,detail=False):
 tp=fp=fn=last=0;rows=[]
 for it,s,g,b in records:
  if m=='global':p=adaptive(s,g,BASE,hold=th)
  else:p=local_events(s,g,b,th)
  a,c,d,e=match(p,it['truth'],tol);tp+=a;fp+=c;fn+=d;last+=e
  if detail:rows.append(dict(**it,detected=p,tp=a,fp=c,fn=d,last=e))
 return dict(tp=tp,fp=fp,fn=fn,last=last,f1=2*tp/max(1,2*tp+fp+fn),rows=rows)
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 assert digest(a.data)==SHA
 sel,au,meta=get(a.data);ac=sorted(k for kind,k in sel if kind=='acoustic');rng=np.random.default_rng(811);rng.shuffle(ac);fit=set(ac[::2]);R={'fit':[],'acoustic':[],'electronic':[],'synthetic':[]}
 for (kind,k),ids in sel.items():
  part='fit' if k in fit else kind
  for j in range(2):
   v=[au[i] for i in ids[3*j:3*j+3]]
   for spacing,echo in [(35,False),(50,False),(65,False),(90,False),(110,True)]:
    x,truth=fixture(v,spacing,echo);s,g,b=band_evidence(x);R[part].append((dict(id=k,notes=[meta[i]['note_str'] for i in ids[3*j:3*j+3]],spacing=spacing,echo=echo,truth=truth),s,g,b))
  print(part,k,flush=True)
 grid=[(BASE,t,c) for t in (3,4,5,6,8) for c in (3,4,5,7)]
 scores=[evaluate(R['fit'],'local',t) for t in grid];i=max(range(len(scores)),key=lambda i:(scores[i]['f1'],-scores[i]['fp']));threshold=grid[i]
 arms={'global70':('global',7),'global30':('global',3),'band_local':('local',threshold)};res={}
 for k,(m,t) in arms.items():
  res[k]={'threshold':t,'groups':{}}
  for split,r in R.items():
   v=evaluate(r,m,t,30,True);res[k]['groups'][split]=v;print(k,split,len(r),v['f1'],v['tp'],v['fp'],v['fn'],'last',v['last'],flush=True)
 a.out.write_text(json.dumps(dict(arms=res,scope='Fresh velocity25/127 isolated recordings, earlier work used75/100. Patch identities overlap earlier study; split by patch in this experiment. Known digital insertions, 30ms causal tolerance. No source identity or real-time deployment claim.'),indent=2))
if __name__=='__main__':main()
