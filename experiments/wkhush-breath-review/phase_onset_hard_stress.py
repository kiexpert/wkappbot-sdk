"""Frozen t0 detectors against unseen NSynth validation patches and known digital onsets."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python phase_onset_hard_stress.py --data FILE --out FILE [--workers 4] [--novel-only]');raise SystemExit(0)
import argparse,collections,concurrent.futures,hashlib,json,pathlib,subprocess,time
import numpy as np,pyarrow.parquet as pq
from scipy.signal import sosfilt,butter
from phase_onset import detect,FS
from phase_onset_adaptive import adaptive
from phase_dense_onset import band_evidence,local_events
SHA='a8f5b5b6db152c25c7f5bb6a72737470d1ae7744cd4d8e933bd5637decf3ac44'
BASE=(5,.4,.08,.6,100); BAND=(BASE,3,4)
CONDITIONS=('clean','tempo1.5','tempo3','quiet24dB','close50ms','close25ms','echo','pink0dB','pink-6dB','tempo3_echo_pink0dB','reverse_retrigger','pink_only')
def sha(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  for b in iter(lambda:f.read(1024*1024),b''):h.update(b)
 return h.hexdigest()
def load_notes(data,novel=False):
 q=pq.ParquetFile(data);cols=['instrument_str','instrument_family_str','instrument_source_str','pitch','velocity','note_str'];meta=q.read(columns=cols).to_pylist()
 by=collections.defaultdict(dict)
 for i,r in enumerate(meta):
  if r['instrument_family_str']=='vocal' or not 45<=r['pitch']<=81 or r['velocity'] not in (75,100):continue
  by[(r['instrument_source_str'],r['instrument_str'])][r['pitch']]=i
 rng=np.random.default_rng(811057);eligible={k:v for k,v in by.items() if len(v)>=6};sel={}
 # Pick at most eight per production source, prioritizing different families.
 for kind in ('acoustic','electronic','synthetic'):
  keys=sorted(k for k in eligible if k[0]==kind and (not novel or k[1] in ('string_acoustic_080','string_acoustic_012','flute_acoustic_002','string_acoustic_071')));rng.shuffle(keys);chosen=[];seen=set()
  for k in keys:
   f=meta[next(iter(eligible[k].values()))]['instrument_family_str']
   if f not in seen and len(chosen)<8:chosen.append(k);seen.add(f)
  for k in keys:
   if k not in chosen and len(chosen)<8:chosen.append(k)
  for k in chosen:sel[k]=sorted(rng.choice(sorted(eligible[k].values()),6,replace=False).tolist())
 wanted={i for v in sel.values() for i in v};notes={};idx=0
 for batch in q.iter_batches(batch_size=16,columns=['audio']):
  for j in range(len(batch)):
   i=idx+j
   if i not in wanted:continue
   v=batch.column(0)[j].as_py();x=np.asarray(v['array'],float);assert len(x)==64000 and v['sampling_rate']==FS
   rr=np.sqrt(np.mean(x.reshape(-1,160)**2,axis=1));valid=np.flatnonzero(rr>=.01*max(rr));assert len(valid)
   x=x[max(0,int(valid[0])*160-160):][:FS*2].copy();x/=max(1e-8,np.sqrt(np.mean(x[:FS]**2)));n=min(800,len(x));x[-n:]*=np.linspace(1,0,n)
   notes[i]=x
  idx+=len(batch)
 assert len(notes)==len(wanted);return sel,notes,meta
def tempo(x,rate):
 if rate==1:return x
 # Pitch-preserving time scaling before known source insertion. No mixed-file
 # timestamp approximation: digital ground truth remains the scheduled start.
 b=np.clip(np.rint(x/max(1.,np.max(abs(x))/.95)*32768),-32768,32767).astype('<i2').tobytes()
 filt='atempo=1.5' if rate==1.5 else 'atempo=1.5,atempo=2'
 out=subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',filt,'-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=20)
 x=np.frombuffer(out.stdout,'<i2').astype(float)/32768
 rms=np.sqrt(np.mean(x[:min(len(x),FS)]**2));return x/max(1e-8,rms)
def pink(rng,n):
 z=rng.normal(size=n);f=np.fft.rfftfreq(n);spec=np.fft.rfft(z);spec/=np.sqrt(np.maximum(f,1/n));spec[0]=0;return np.fft.irfft(spec,n=n)
def synth_fixture(notes,cond,seed):
 rng=np.random.default_rng(seed);rate=1.5 if cond=='tempo1.5' else 3 if cond in ('tempo3','tempo3_echo_pink0dB') else 1
 n=3*FS;mix=np.zeros(n);starts=[.24,.95,1.18]
 if rate!=1:starts=[.24,.24+.71/rate,.24+.94/rate]
 if cond.startswith('close'):starts=[.24,.95,.95+(.05 if cond=='close50ms' else .025)]
 if cond=='pink_only':starts=[]
 for i,t in enumerate(starts):
  src=notes[i] if cond!='reverse_retrigger' or i!=2 else notes[1]
  v=tempo(src,rate);gain=(1,.7,.5)[i]
  if cond=='reverse_retrigger' and i==2:gain=-.8
  st=int(t*FS);m=min(len(v),len(mix)-st);mix[st:st+m]+=v[:m]*gain
 if cond in ('echo','tempo3_echo_pink0dB'):
  dry=mix.copy()
  # Known stationary room response: delays only; source onset labels unchanged.
  for d,g in [(17,.45),(41,-.30),(89,.25),(147,-.18),(231,.10)]:
   k=round(FS*d/1000);mix[k:]+=g*dry[:-k]
 if cond in ('pink0dB','pink-6dB','tempo3_echo_pink0dB','pink_only'):
  z=pink(rng,n);sig=np.sqrt(np.mean(mix*mix)) if starts else .2
  snr=-6 if cond=='pink-6dB' else 0;mix+=z*(sig/max(1e-10,np.sqrt(np.mean(z*z)))*10**(-snr/20))
 mix/=max(1.,np.max(abs(mix))/.85)
 if cond=='quiet24dB':mix*=10**(-24/20)
 return mix,[float(int(t*FS)*1000/FS) for t in starts]
def match(pred,truth,tol):
 # Max cardinality matching for sorted equal-length ordered intervals (causal).
 used=set();d=[];last=0
 for j,t in enumerate(truth):
  for i,z in enumerate(pred):
   if i not in used and 0<=z-t<=tol:
    used.add(i);d.append(z-t);last+=j==len(truth)-1;break
 return dict(tp=len(used),fp=len(pred)-len(used),fn=len(truth)-len(used),last=last,delay=d)
def one(task):
 kind,inst,ids,notes,cond,seed=task;x,truth=synth_fixture(notes,cond,seed)
 s,g,b=band_evidence(x)
 arms={'rise':detect(s,g,'rise',0),'flux':detect(s,g,'flux',.4),'residual':detect(s,g,'residual',5),'fused':detect(s,g,'fused',(.4,4,1)),'adaptive':adaptive(s,g,BASE),'band_local':local_events(s,g,b,BAND)}
 # For continuous noise, remove warmup/stream start from both sides.
 if cond=='pink_only':arms={k:[t for t in v if t>=250] for k,v in arms.items()}
 return dict(kind=kind,patch=inst,notes=ids,condition=cond,seed=seed,n_samples=len(x),truth=truth,arms={k:dict(candidates=v,tol60=match(v,truth,60),tol30=match(v,truth,30)) for k,v in arms.items()})
def aggregate(rows,arm,tol):
 q=[v['arms'][arm][tol] for v in rows];tp=sum(v['tp'] for v in q);fp=sum(v['fp'] for v in q);fn=sum(v['fn'] for v in q);d=[z for v in q for z in v['delay']]
 return dict(cases=len(q),tp=tp,fp=fp,fn=fn,last=sum(v['last'] for v in q),f1=2*tp/max(1,2*tp+fp+fn),p95_ms=float(np.percentile(d,95)) if d else None)
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=4);p.add_argument('--novel-only',action='store_true');a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 if sha(a.data)!=SHA:raise SystemExit('input hash mismatch')
 sel,notes,meta=load_notes(a.data,a.novel_only);print('selected',len(sel),'patches',len(notes),'notes',flush=True);tasks=[]
 for (kind,k),indices in sel.items():
  for j in range(2):
   ix=indices[3*j:3*j+3];v=[notes[i] for i in ix];ids=[meta[i]['note_str'] for i in ix]
   # All three sources are independent notes; patch identity is held out, not source separation.
   for cond in CONDITIONS:tasks.append((kind,k,ids,v,cond,9000+ix[0]))
 out=[];t=time.perf_counter()
 with concurrent.futures.ProcessPoolExecutor(max_workers=max(1,min(8,a.workers))) as ex:
  for i,r in enumerate(ex.map(one,tasks,chunksize=1),1):
   out.append(r)
   if i%48==0 or i==len(tasks):print(i,'/',len(tasks),'elapsed',round(time.perf_counter()-t,1),flush=True)
 arms=list(out[0]['arms']);summary={}
 for kind in ('all','acoustic','electronic','synthetic'):
  rows=[r for r in out if kind=='all' or r['kind']==kind]
  summary[kind]={c:{m:aggregate([v for v in rows if c=='all' or v['condition']==c],m,'tol60') for m in arms} for c in ('all',*CONDITIONS)}
 for c in ('all',*CONDITIONS):
  print(c,[(m,round(summary['all'][c][m]['f1']*100,2),summary['all'][c][m]['tp'],summary['all'][c][m]['fp'],summary['all'][c][m]['fn']) for m in arms],flush=True)
 a.out.write_text(json.dumps(dict(source_sha=SHA,selected_patches=[dict(kind=k[0],patch=k[1],notes=[meta[i]['note_str'] for i in v]) for k,v in sel.items()],summary=summary,rows=out,scope=('Four distinct acoustic patch IDs absent from prior phase-test patch list. ' if a.novel_only else 'NSynth mirror validation notes; patch IDs overlap prior test split. Selected note IDs checked disjoint separately. ')+'All thresholds frozen. Digital onset injection, synthetic room/noise, 60/30ms causal tolerance. No waveform, lexical, or runtime deployment claim.'),indent=2))
if __name__=='__main__':main()
