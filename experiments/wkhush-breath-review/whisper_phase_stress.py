"""Frozen onset detectors on real whisper-style read speech: digital clip entry, not phoneme accuracy."""
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1] in ('-h','--help')):
 print('Usage: python whisper_phase_stress.py --data FILE --breath DIR --manifest FILE --prior-manifest FILE --out FILE [--workers 4]');raise SystemExit(0)
import argparse,collections,concurrent.futures,hashlib,json,pathlib,subprocess
import numpy as np,pyarrow.parquet as pq
from phase_onset import detect,FS
from phase_onset_adaptive import adaptive
from phase_dense_onset import band_evidence,local_events
from tzero_candidate_probe import candidates as prior_candidates
SHA='5887c0ec016800797faffc45776e73fe14f7bd0a6ab75973e859e1d2bf5e9087'
BASE=(5,.4,.08,.6,100);BAND=(BASE,3,4)
CONDS=('clean','quiet12','tempo1.5','tempo3','breath10','breath0','echo','tempo3_breath0_echo')
def sha(b):return hashlib.sha256(b).hexdigest()
def decode(raw):
 q=subprocess.run(['ffmpeg','-v','error','-i','pipe:0','-vn','-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=30)
 return q.stdout
def select(data,prior_manifest=None):
 if sha(data.read_bytes())!=SHA:raise SystemExit('input hash mismatch')
 q=pq.ParquetFile(data);r=q.read(columns=['id','speaker_id','style','text','audio']).to_pylist()
 assert {v['style'] for v in r}<={'default','happy','sad','whisper','laughing','confused','enunciated'}
 normal=collections.defaultdict(list)
 for v in r:
  if v['style']=='default':normal[(v['speaker_id'],v['text'].strip().casefold())].append(v)
 whisper=[v for v in r if v['style']=='whisper'];pairs={}
 for v in whisper:
  k=(v['speaker_id'],v['text'].strip().casefold());c=normal.get(k,[])
  if len(c)==1:pairs[v['id']]=c[0]
 # Select verified style labels only; do not export transcripts or personal attributes.
 selected={v['id']:v for v in whisper};selected.update({v['id']:v for v in pairs.values()})
 if prior_manifest:
  old={m['id'] for m in json.loads(prior_manifest.read_text())['inputs']};assert not selected.keys()&old
 out=[]
 for id,v in sorted(selected.items()):
  b=v['audio']['bytes'];raw=decode(b);x=np.frombuffer(raw,'<i2').astype(float)/32768
  rr=np.sqrt(np.mean(x[:len(x)//160*160].reshape(-1,160)**2,axis=1));ok=np.flatnonzero(rr>=.02*max(rr));assert len(ok)
  i=max(0,int(ok[0])*160-160);x=x[i:i+FS*3].copy()
  n=min(160,len(x));x[-n:]*=np.linspace(1,0,n)
  out.append((dict(id=id,speaker_group=int(v['speaker_id']),mode='whisper' if v['style']=='whisper' else 'normal',paired_normal=pairs[id]['id'] if id in pairs else None,source_sha=sha(b),pcm_sha=sha(raw),trim_sample=i,raw_rms_dbfs=20*np.log10(max(1e-12,np.sqrt(np.mean(x*x))))),x))
 return out
def load_breath(root,manifest):
 out=[]
 for v in json.loads(manifest.read_text()):
  p=root/(pathlib.Path(v['path']).stem+'.pcm');b=p.read_bytes();assert sha(b)==v['pcm_sha256']
  out.append((v['path'],np.frombuffer(b,'<i2').astype(float)/32768))
 return out
def speed(x,r):
 if r==1:return x
 b=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes();flt='atempo=1.5' if r==1.5 else 'atempo=1.5,atempo=2'
 q=subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=30)
 return np.frombuffer(q.stdout,'<i2').astype(float)/32768
def signals(x):
 s,g,b=band_evidence(x)
 c=prior_candidates(x,True)
 return {'rise':detect(s,g,'rise',0),'flux':detect(s,g,'flux',.4),'residual':detect(s,g,'residual',5),'fused':detect(s,g,'fused',(.4,4,1)),'adaptive':adaptive(s,g,BASE),'band_local':local_events(s,g,b,BAND),'shape_raw':[r['candidate_ms'] for r in c],'shape_confirmed':sorted(r['strong_ms'] for r in c if r['strong_ms'] is not None)}
def fixture(x,b,cond,key):
 rate=1.5 if cond=='tempo1.5' else 3 if cond in ('tempo3','tempo3_breath0_echo') else 1
 v=speed(x,rate);y=np.zeros(len(v)+int(.5*FS));t0=250;start=t0*16;y[start:start+len(v)]=v
 if cond=='quiet12':y*=10**(-12/20)
 if cond in ('echo','tempo3_breath0_echo'):
  dry=y.copy()
  for d,g in [(13,.37),(37,-.28),(82,.22),(161,.12)]:
   i=int(d*16);y[i:]+=g*dry[:-i]
 control=np.zeros(len(y))
 if cond in ('breath10','breath0','tempo3_breath0_echo'):
  z=b.copy();r=min(160,len(z)//4);z[:r]*=np.linspace(0,1,r);z[-r:]*=np.linspace(1,0,r)[::-1]
  offset=key%len(z);control=np.resize(np.r_[z[offset:],z[:offset]],len(y))
  snr=10 if cond=='breath10' else 0
  control*=np.sqrt(np.mean(y*y))/max(1e-10,np.sqrt(np.mean(control*control)))*10**(-snr/20)
 mix=y+control;scale=max(1,np.max(abs(mix))/.95)
 return mix/scale,control/scale,t0,rate
def match(a,b,tol=75):
 i=j=n=0
 while i<len(a) and j<len(b):
  d=a[i]-b[j]
  if abs(d)<=tol:n+=1;i+=1;j+=1
  elif d<0:i+=1
  else:j+=1
 return n
def one(task):
 meta,x,bname,b=task;key=int(meta['pcm_sha'][:12],16);rows=[];ref={}
 for cond in CONDS:
  y,ctrl,t0,rate=fixture(x,b,cond,key);c=signals(y)
  background=signals(ctrl) if np.any(ctrl) else {k:[] for k in c}
  if cond=='clean':ref={k:[t-t0 for t in v if t>=t0] for k,v in c.items()}
  rec=dict(id=meta['id'],mode=meta['mode'],speaker_group=meta['speaker_group'],condition=cond,background=bname if np.any(ctrl) else None,n_samples=len(y),arms={})
  for k,v in c.items():
   eligible=[t for t in v if t0<=t<=t0+120];control_hit=[t for t in background[k] if t0<=t<=t0+120]
   unique=[t for t in eligible if all(abs(t-u)>30 for u in background[k])]
   orig=ref[k];cur=[(t-t0)*rate for t in v if t>=t0];n=match(orig,cur)
   rec['arms'][k]=dict(events=len(v),pre_events=sum(t<t0 for t in v),control_events=len(background[k]),hit60=any(t<=t0+60 for t in eligible),hit120=bool(eligible),unique120=bool(unique),control_hit120=bool(control_hit),delay_ms=min(eligible)-t0 if eligible else None,anchor_ref=len(orig),anchor_count=len(cur),anchor_match=n)
  rows.append(rec)
 return rows
def summary(rows,k):
 v=[r['arms'][k] for r in rows];n=len(v);delays=[x['delay_ms'] for x in v if x['delay_ms'] is not None];rr=sum(x['anchor_ref']+x['anchor_count'] for x in v)
 return {**{t:sum(x[t] for x in v) for t in ['hit60','hit120','unique120','control_hit120','pre_events','control_events','events']},'n':n,'p95_ms':float(np.percentile(delays,95)) if delays else None,'anchor_f1':2*sum(x['anchor_match'] for x in v)/max(1,rr)}
def main():
 p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--breath',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--prior-manifest',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=4);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 items=select(a.data,a.prior_manifest);breath=load_breath(a.breath,a.manifest)
 print('new utterances',len(items),'mode groups',collections.Counter(m['mode'] for m,x in items),flush=True)
 tasks=[]
 for m,x in items:
  # Breath selection keyed to content, excludes mixed reverse-phonation control.
  pool=[v for v in breath if 'InhaleToExhale' not in v[0]];name,b=pool[int(m['pcm_sha'][:12],16)%len(pool)];tasks.append((m,x,name,b))
 rows=[]
 with concurrent.futures.ProcessPoolExecutor(max_workers=max(1,min(8,a.workers))) as ex:
  for i,r in enumerate(ex.map(one,tasks,chunksize=1),1):
   rows.extend(r)
   if i%16==0 or i==len(tasks):print(i,'/',len(tasks),flush=True)
 neg=[]
 for name,b in breath:neg.append(dict(id=name,seconds=len(b)/FS,counts={k:len(v) for k,v in signals(b).items()}))
 arms=list(rows[0]['arms']);summ={}
 for mode in ('whisper','normal'):
  summ[mode]={c:{k:summary([r for r in rows if r['mode']==mode and r['condition']==c],k) for k in arms} for c in CONDS}
  for c in CONDS:print(mode,c,[(k,v['hit120'],v['unique120'],v['n'],round(v['anchor_f1']*100,1)) for k,v in summ[mode][c].items()],flush=True)
 print('nonlexical breath control', {k:sum(v['counts'][k] for v in neg) for k in arms},flush=True)
 a.out.write_text(json.dumps(dict(source_sha=SHA,inputs=[m for m,x in items],rows=rows,summary=summ,breath_controls=neg,scope='Real whisper-style and normal read-speech dev recordings; same four speaker groups as prior test, independent utterances. Digital clip entry metrics only; control-matched unique candidate proxy, no phoneme/lexical/voice identity ground truth. Timing self-match not true accuracy. NC research only.'),indent=2))
if __name__=='__main__':main()
