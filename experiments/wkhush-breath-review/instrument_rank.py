"""Review-only physical-feature instrument rank. File labels are weak, not per-event ground truth."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python instrument_rank.py --cli PATH --base DIR --new DIR --whisper DIR --expresso-manifest FILE --out FILE [--extra-fit DIR]")
    raise SystemExit(0)
import sys, pathlib, json, subprocess, hashlib, collections, argparse
import numpy as np
from scipy.optimize import minimize
from scipy.special import expit
from karaoke_stress import ff,speed,mix,sha,pcm
FS=16000; HOP=160; N=512
F=np.fft.rfftfreq(N,1/FS); WIN=np.hanning(N)
B=np.array([(F>=i)&(F<i+200) for i in range(300,3700,200)])
M=np.c_[np.ones(len(B)),np.log(np.arange(400,3800,200))]; R=np.eye(len(B))-M@np.linalg.pinv(M)
def events(exe,x):
 r=subprocess.run([str(exe),'--shorthand','--jsonl','--phase0','--tempo-adapt','--stdin','--fast'],input=pcm(x),capture_output=True,check=True,timeout=20)
 return [v['ts_ms'] for v in map(json.loads,r.stdout.splitlines()) if v['kind']=='syllable' and v['status']=='active']
def features(x,ts):
 # Backward 160ms context; FFT uses exactly previous 32ms. No future audio, no absolute amplitude.
 z=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
 p=abs(np.fft.rfft(z*WIN))**2
 band=p@B.T; band=np.maximum(band,np.max(band,axis=1,keepdims=True)*1e-4)+1e-13
 shape=10*np.log10(band)@R
 flat=np.exp(np.mean(np.log(p[:,8:160]+1e-13),1))/np.maximum(np.mean(p[:,8:160]+1e-13,1),1e-13)
 px=p[:,6:160]+1e-12;px/=px.sum(1,keepdims=True)
 flux=np.r_[0,np.sum(np.abs(np.diff(px,axis=0)),axis=1)]
 contrast=np.sqrt(np.mean(shape*shape,axis=1))
 move=np.r_[np.zeros(min(4,len(shape))),np.sqrt(np.mean((shape[4:]-shape[:-4])**2,axis=1))]
 # Spectrum stability across nearby frames; broad envelope change vs narrow-bin flux.
 centroid=(px*np.arange(px.shape[1])).sum(1)/px.shape[1]
 d=np.c_[contrast,move,np.log(flat+1e-8),flux,centroid]
 out=[]
 for t in ts:
  end=min(len(d),int(t//10)+1);start=max(0,end-16);a=d[start:end]
  if not len(a):a=d[:1]
  out.append(np.r_[np.median(a,axis=0),np.percentile(a,90,axis=0),np.std(a,axis=0)])
 return np.array(out).reshape(-1,15)
def load_music(folder):
 out={}
 for r in json.loads((folder/'inputs.json').read_text()):
  b=(folder/(r['id']+'.ogg')).read_bytes();assert sha(b)==r['sha256']
  out[r['id']]=np.frombuffer(ff(b,['-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1']),'<i2').astype(float)/32768
 return out
def main():
 p=argparse.ArgumentParser();p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--base',type=pathlib.Path,required=True);p.add_argument('--new',type=pathlib.Path,required=True);p.add_argument('--whisper',type=pathlib.Path,required=True);p.add_argument('--expresso-manifest',type=pathlib.Path,required=True);p.add_argument('--extra-fit',type=pathlib.Path);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 assert sha(a.cli.read_bytes())=='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b'
 if a.out.exists():raise SystemExit('refuse overwrite')
 old=load_music(a.base);new=load_music(a.new);records=[]
 def one(id,kind,split,x,r):
  y=speed(x,r);ts=events(a.cli,y);v=features(y,ts);records.append(dict(id=id,kind=kind,split=split,rate=r,seconds=len(y)/FS,features=v));return v
 # Fit uses previous known sources, includes true whispered and normal speech from speakers 1–2.
 for id,x in old.items():
  for r in [1,1.5,3]:one(id,'instrument' if id=='piano' else 'vocal','fit',x,r)
 if a.extra_fit:
  for id,x in load_music(a.extra_fit).items():
   for r in (1,1.5,3):one(id,'instrument' if id in ('trio','reitz') else 'vocal','fit',x,r)
 for row in json.loads(a.expresso_manifest.read_text())['inputs']:
  if row['speaker'] not in (1,2):continue
  b=(a.whisper/'expresso'/row['file']).read_bytes();assert sha(b)==row['pcm_sha256'];x=np.frombuffer(b,'<i2').astype(float)/32768
  for r in (1,3):one(row['id'],row['mode'],'fit',x,r)
 fit=[r for r in records if len(r['features'])];X=np.concatenate([r['features'] for r in fit]);Y=np.concatenate([np.full(len(r['features']),r['kind']!='instrument') for r in fit])
 # Equal class mass, and within positive class distinct vocal/normal/whisper source group mass.
 W=np.concatenate([np.full(len(r['features']),1/max(1,sum(len(q['features']) for q in fit if q['kind']==r['kind']))/(3 if r['kind']!='instrument' else 1)) for r in fit]);W/=W.sum()
 mu=np.average(X,axis=0,weights=W);sd=np.sqrt(np.average((X-mu)**2,axis=0,weights=W));X=(X-mu)/np.maximum(sd,1e-6);X=np.c_[np.ones(len(X)),X]
 def obj(b):
  z=X@b;loss=np.sum(W*(np.logaddexp(0,z)-Y*z))+.025*np.sum(b[1:]**2)
  grad=X.T@(W*(expit(z)-Y));grad[1:]+=.05*b[1:];return loss,grad
 fit_obj=minimize(obj,np.zeros(X.shape[1]),jac=True,method='BFGS',options={'gtol':1e-8});coef=fit_obj.x
 def score(v):return expit(np.c_[np.ones(len(v)),(v-mu)/np.maximum(sd,1e-6)]@coef)
 # Preserve at least 95% of existing accepted candidates in every FIT positive mode.
 thresh=min(float(np.quantile(np.concatenate([score(q['features']) for q in fit if q['kind']==k]),.05,method='lower')) for k in ['vocal','normal','whisper'])
 print('frozen threshold',thresh,'fit',fit_obj.success,flush=True)
 # Independent sources not used to pick threshold.
 for id,x in new.items():
  for r in (1,1.5,3):one(id,'instrument' if id in ('trio','reitz','band','tango') else 'vocal','test',x,r)
 for row in json.loads(a.expresso_manifest.read_text())['inputs']:
  if row['speaker'] not in (3,4):continue
  b=(a.whisper/'expresso'/row['file']).read_bytes();assert sha(b)==row['pcm_sha256'];x=np.frombuffer(b,'<i2').astype(float)/32768
  for r in (1,3):one(row['id'],row['mode'],'test',x,r)
 for row in json.loads((a.whisper/'manifest.json').read_text())['inputs']:
  b=(a.whisper/row['file']).read_bytes();assert sha(b)==row['pcm_sha256'];x=np.frombuffer(b,'<i2').astype(float)/32768
  for r in (1,3):one(row['file'],'whisper','test_dictation',x,r)
 out=[]
 for q in records:
  s=score(q.pop('features'));out.append(dict(**q,events=len(s),kept=int(np.sum(s>=thresh))))
 for split,kind in sorted({(q['split'],q['kind']) for q in out}):
  qs=[q for q in out if q['split']==split and q['kind']==kind];n=sum(q['events'] for q in qs);k=sum(q['kept'] for q in qs);print(split,kind,n,k,round(100*k/max(1,n),2),flush=True)
 a.out.write_text(json.dumps(dict(rows=out,threshold=thresh,coefficients=coef.tolist(),mean=mu.tolist(),std=sd.tolist(),fit_success=bool(fit_obj.success),scope='Review-only file-level weak-label score; no lexical labels or source recovery; no production adoption.'),indent=2))
if __name__=='__main__':main()
