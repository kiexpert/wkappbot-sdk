"""Independent-note onset benchmark. No sound/score exported. Artificial overlaps have known insertion times."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_onset_benchmark.py --data PATH --out PATH');raise SystemExit(0)
import argparse, collections, hashlib, json, pathlib, time
import numpy as np, pyarrow.parquet as pq
from phase_onset import signals,detect,FS
SHA='68ad599a7f64541843e55d6f304ab03c0ac1cfa70107718e28d44eda4b0650e5'
def digest(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  for block in iter(lambda:f.read(1024*1024),b''):h.update(block)
 return h.hexdigest()
def get_notes(data):
 q=pq.ParquetFile(data);meta=q.read(columns=['instrument_str','instrument_family_str','instrument_source_str','pitch','velocity','note_str']).to_pylist()
 by=collections.defaultdict(list)
 for i,m in enumerate(meta):
  if m['instrument_source_str']=='acoustic' and m['instrument_family_str']!='vocal' and 45<=m['pitch']<=81 and m['velocity'] in (75,100):by[m['instrument_str']].append(i)
 # Exactly 6 distinct notes per instance, seeded and independent instance split.
 rng=np.random.default_rng(49217);sel={}
 for k,l in sorted(by.items()):
  ids={meta[i]['pitch']:i for i in l}
  if len(ids)>=6:sel[k]=sorted(rng.choice(sorted(ids.values()),6,replace=False).tolist())
 wanted={i for v in sel.values() for i in v};audio={};idx=0
 for b in q.iter_batches(batch_size=16,columns=['audio']):
  for j in range(len(b)):
   i=idx+j
   if i not in wanted:continue
   p=b.column(0)[j].as_py();x=np.asarray(p['array'],float);assert len(x)==64000 and p['sampling_rate']==FS
   # Trim only leading near-silence using 10ms-hop RMS, 1% of full-note peak;
   # label is digital addition, not a human-perceived onset annotation.
   rr=np.sqrt(np.mean(x.reshape(-1,160)**2,axis=1));valid=np.flatnonzero(rr>=.01*max(rr))
   if not len(valid):raise ValueError('silent note')
   x=x[max(0,int(valid[0])*160-160):];x=x/max(1e-8,np.sqrt(np.mean(x[:min(len(x),FS)]**2)))
   x=x[:FS*2];audio[i]=x
  idx+=len(b)
 return sel,audio,meta
def case(x,y,mode,seed):
 rng=np.random.default_rng(seed);n=FS*3;z=np.zeros(n);t0=int(FS*.24);t1=int(FS*(.85+.35*rng.random()));label=[t0*1000/FS]
 def add(dst,v,start,gain):
  m=min(len(v),len(dst)-start)
  if m>0:dst[start:start+m]+=v[:m]*gain
 a=x.copy();b=y.copy()
 for v in (a,b):
  nfade=min(800,len(v));v[-nfade:]*=np.linspace(1,0,nfade)
 if mode=='single':add(z,a,t0,1)
 elif mode=='overlap':
  add(z,a,t0,1);add(z,b,t1,.65);label.append(t1*1000/FS)
 elif mode=='quiet_overlap':
  add(z,a,t0,1);add(z,b,t1,.25);label.append(t1*1000/FS)
 elif mode=='retrigger':
  add(z,a,t0,1);add(z,a,t1,-.75);label.append(t1*1000/FS)
 elif mode=='echo':
  add(z,a,t0,1);add(z,a,t0+int(.11*FS),.45);add(z,a,t0+int(.21*FS),-.25)
 elif mode=='sustain':
  # Smooth modulation of a sustained source; no new excitation label.
  t=np.arange(len(a))/FS;a*=.65+.35*np.cos(2*np.pi*5*t);add(z,a,t0,1)
 elif mode=='noise':
  add(z,a,t0,1);add(z,b,t1,.65);label.append(t1*1000/FS);z+=rng.normal(0,np.sqrt(np.mean(z*z))*.20,n)
 else:raise ValueError(mode)
 # Gentle 50ms taper on end of note to avoid artificial clip-end transient.
 # The generator intentionally does not give the detector source identity.
 z/=max(1.,np.max(np.abs(z))/.85)
 return z,label
def synthetic(seed,mode):
 rng=np.random.default_rng(seed);t=np.arange(2*FS)/FS;f=float(rng.uniform(130,530));t0=.25;t1=.85;u=t-t0;mask=u>=0
 z=np.zeros_like(t);ph=rng.uniform(-np.pi,np.pi,4)
 s=np.zeros_like(t);s[mask]=sum(np.sin(2*np.pi*f*(k+1)*u[mask]+ph[k])/(k+1) for k in range(4))*np.minimum(1,u[mask]/.025)*np.exp(-.45*u[mask])
 z+=s;labels=[t0*1000];v=t-t1;use=v>=0
 if mode in ('constructive','destructive'):
  sign=1 if mode=='constructive' else -1
  z[use]+=sign*.7*sum(np.sin(2*np.pi*f*(k+1)*u[use]+ph[k])/(k+1) for k in range(4))*np.minimum(1,v[use]/.012)*np.exp(-2*v[use]);labels.append(t1*1000)
 elif mode=='vibrato':
  v0=u[mask];z[mask]=sum(np.sin(2*np.pi*f*(k+1)*v0+ph[k]+1.3*np.sin(2*np.pi*5*v0))/(k+1) for k in range(4))*np.minimum(1,v0/.025)*np.exp(-.45*v0)
 elif mode=='tremolo':z[mask]*=.7+.3*np.cos(2*np.pi*6*u[mask])
 return z/max(1,np.max(np.abs(z))/.85),labels
def score(pred,truth):
 # Digital starts: require causal report between t0 and +60ms.
 used=set();delays=[];secondary=0
 for j,t in enumerate(truth):
  eligible=[(p-t,i) for i,p in enumerate(pred) if i not in used and 0<=p-t<=60]
  if eligible:
   d,i=min(eligible);used.add(i);delays.append(d)
   if j>0:secondary+=1
 return len(used),len(pred)-len(used),len(truth)-len(used),delays,secondary
def evaluate(records,mode,threshold):
 aggregate=[0,0,0,0];delays=[];rows=[]
 for item,s,g in records:
  pred=detect(s,g,mode,threshold);tp,fp,fn,d,secondary=score(pred,item['truth'])
  aggregate[0]+=tp;aggregate[1]+=fp;aggregate[2]+=fn;aggregate[3]+=secondary;delays+=d
  rows.append(dict(**item,detected=pred,tp=tp,fp=fp,fn=fn,secondary=secondary))
 tp,fp,fn,sec=aggregate;return dict(tp=tp,fp=fp,fn=fn,secondary=sec,f1=2*tp/max(1,2*tp+fp+fn),delay_p95_ms=float(np.percentile(delays,95)) if delays else None,rows=rows)
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 assert digest(a.data)==SHA
 by,audio,meta=get_notes(a.data);keys=list(sorted(by));rng=np.random.default_rng(5278);rng.shuffle(keys);fit=set(keys[::2]);test=set(keys[1::2]);assert not fit&test
 records={'fit':[],'test':[]}
 modes=['single','overlap','quiet_overlap','retrigger','echo','sustain','noise']
 for k in keys:
  for j in range(3):
   i,ix=by[k][2*j:2*j+2]
   for m in modes:
    seed=49217+i;z,lab=case(audio[i],audio[ix],m,seed);s,g=signals(z)
    item=dict(id=k,note=meta[i]['note_str'],other=meta[ix]['note_str'],mode=m,truth=lab);records['fit' if k in fit else 'test'].append((item,s,g))
  print('notes',k,flush=True)
 for seed in range(24):
  for m in ('constructive','destructive','vibrato','tremolo'):
   z,lab=synthetic(3000+seed,m);s,g=signals(z);records['fit' if seed<12 else 'test'].append((dict(id='synthetic-'+str(seed),mode=m,truth=lab),s,g))
 grids={'rise':[0],'flux':[.05,.08,.12,.16,.22,.30,.4],'complex':[.08,.15,.22,.3,.4,.55,.7],'phase':[.035,.06,.1,.15,.22,.32],'residual':[.8,1.2,1.8,2.5,3.5,5],'fused':[(f,p,c) for f in [.12,.16,.22,.3,.4] for p in [1.5,2.5,4] for c in [1,1.8,2.8]]}
 out={}
 for m,ts in grids.items():
  # Select threshold on FIT F1 only, ties use fewer FP, then first grid entry.
  trials=[evaluate(records['fit'],m,t) for t in ts];i=max(range(len(ts)),key=lambda i:(trials[i]['f1'],-trials[i]['fp']))
  t=ts[i];r=trials[i];v=evaluate(records['test'],m,t);out[m]={'threshold':t,'fit':{k:z for k,z in r.items() if k!='rows'},'test':v}
  print(m,t,'FIT',r['f1'],'TEST',v['f1'],'TP/FN/FP',v['tp'],v['fn'],v['fp'],'secondary',v['secondary'],'p95',v['delay_p95_ms'],flush=True)
 a.out.write_text(json.dumps(dict(source_sha=SHA,fit_instruments=sorted(fit),test_instruments=sorted(test),fit_cases=len(records['fit']),test_cases=len(records['test']),arms=out,scope='Digital onset injection over real isolated NSynth notes and analytic resonator controls. Not human-perceived onset labels, song recognition, or runtime deployment.'),indent=2))
if __name__=='__main__':main()
