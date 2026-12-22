"""Review-only: public Zeroth speech, constructed stereo geometry/repeating instrumental. No device.
Direction oracle is explicitly separate from blind peak detection; reference assignment only scoring.
"""
import sys as _sys
if __name__ == "__main__":
 if "--run" not in _sys.argv[1:]:
  print("Review-only: explicit --run required; no work performed.")
  raise SystemExit(0)
 _sys.argv.remove("--run")
import argparse,hashlib,json,pathlib,time,re,unicodedata,itertools,math,resource
import numpy as np
from scipy import signal,optimize
from pywhispercpp.model import Model
FS=16000; ROOT=pathlib.Path('cache'); MODEL_SHA='be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21'
CASE_SPEC={'two':dict(rows=[150,350],start=[.6,.8],gain_db=[0,-6],lag=[-4,4],duration=12.),'four':dict(rows=[150,350,250,180],start=[.6,1.2,0.,.9],gain_db=[0,-6,-9,-12],lag=[-5,-2,2,5],duration=15.6)}
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def rms(x):return float(np.sqrt(np.mean(np.asarray(x,dtype='float64')**2)))
def delay(x,d):
 out=np.zeros_like(x)
 if d>0:out[d:]=x[:-d]
 elif d<0:out[:d]=x[-d:]
 else:out[:]=x
 return out
def tokens(s):return re.findall(r'[a-z]+|[가-힣]|[0-9]+',unicodedata.normalize('NFC',s).casefold())
def chars(s):return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if c.isalnum())
def edit(a,b):
 q=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  z=[i]
  for j,y in enumerate(b,1):z.append(min(z[-1]+1,q[j]+1,q[j-1]+(x!=y)))
  q=z
 return q[-1]
def metrics(ref,hyp):return dict(cer_errors=edit(chars(ref),chars(hyp)),cer_ref=len(chars(ref)),mer_errors=edit(tokens(ref),tokens(hyp)),mer_ref=len(tokens(ref)))
def sisdr(y,s):
 s=np.asarray(s,dtype=np.float64);y=np.asarray(y,dtype=np.float64);s=s-s.mean();y=y-y.mean();a=np.dot(y,s)/(np.dot(s,s)+1e-20);desired=a*s;return float(10*np.log10((np.dot(desired,desired)+1e-20)/(np.dot(y-desired,y-desired)+1e-20)))
def activity(y,s):
 def active(x):
  n=len(x)//320; e=np.sqrt(np.mean(x[:n*320].reshape(n,320)**2,axis=1));return e>=max(1e-4,float(np.percentile(e,95))*.1)
 a,b=active(y),active(s); tp=int(np.sum(a&b));fp=int(np.sum(a&~b));fn=int(np.sum(~a&b));return dict(tp=tp,fp=fp,fn=fn,f1=2*tp/max(1,2*tp+fp+fn))
def music(n):
 """One deterministic 1.2s bar, distinct four-note/chord intervals, repeating."""
 period=19200;rng=np.random.default_rng(20261222);bar=np.zeros(period)
 for j,notes in enumerate([[196.,246.94,293.66],[220.,277.18,329.63],[174.61,220.,261.63],[246.94,311.13,369.99]]):
  t=np.arange(4800)/FS;env=(1-np.exp(-t*70))*np.exp(-t*6)*np.minimum(1.,(0.3-t)*40);tone=sum(np.sin(2*np.pi*f*t+.13*j)+.38*np.sin(4*np.pi*f*t+.27*j)+.12*np.sin(6*np.pi*f*t) for f in notes)/len(notes)
  kick=.35*np.sin(2*np.pi*(90*t-80*t*t))*np.exp(-t*35);hat=.08*rng.normal(size=len(t))*np.exp(-t*110)
  bar[j*4800:(j+1)*4800]=env*tone+kick+hat
 bar=bar/rms(bar)*.16
 tiled=np.concatenate([bar*(1+.10*np.sin(2*np.pi*k/5)) for k in range(int(np.ceil(n/period)))])[:n]
 return tiled.astype(np.float64)
def build(spec,sources):
 n=round(spec['duration']*FS);d=[]
 for row,start,db,lag in zip(spec['rows'],spec['start'],spec['gain_db'],spec['lag']):
  x=sources[row].astype(np.float64);x=x-x.mean();x=x/max(rms(x),1e-9)*.10*10**(db/20);z=np.zeros(n);i=round(start*FS);assert i+len(x)<=n;z[i:i+len(x)]=x;d.append(z)
 music_l=music(n);music_r=.85*delay(music_l,0)
 speech=np.array([sum(d),sum(delay(x,l) for x,l in zip(d,spec['lag']))]);m=np.array([music_l,music_r]);mix=speech+m
 gain=min(1.,.9/max(1e-9,np.max(np.abs(mix)),np.max(np.abs(speech)),np.max(np.abs(d))))
 return mix*gain,speech*gain,m*gain,np.array(d)*gain,gain
def periodic_residual(stereo):
 """Blind constrained period search (0.6–2.4s), verify repeat at 2p; noncausal review only."""
 n=stereo.shape[1]; hi=min(round(2.4*FS),n//3);lo=round(.6*FS);scores=[]
 for x in stereo:
  z=x-x.mean(); c=signal.fftconvolve(z,z[::-1],mode='full')[n-1:];cs=np.r_[0,np.cumsum(z*z)];k=np.arange(hi*2+1)
  c=c[:len(k)];den=np.sqrt(np.maximum(cs[n-k]*(cs[n]-cs[k]),1e-20));scores.append(c/den)
 a=np.mean(scores,axis=0); seg=a[lo:hi+1]; peaks=signal.find_peaks(seg)[0]+lo
 if not len(peaks):return stereo.copy(),dict(period=None,peak=None,repeat=None,accepted=False)
 best=float(max(a[peaks]));
 if best<=0:return stereo.copy(),dict(period=None,peak=best,repeat=None,accepted=False)
 candidates=[int(k) for k in peaks if a[k]>=.96*best]; p=min(candidates);peak=float(a[p]);repeat=float(a[2*p]);accepted=peak>=.38 and repeat>=.28 and n//p>=4
 if not accepted:return stereo.copy(),dict(period=p,peak=peak,repeat=repeat,accepted=False)
 out=[];cycles=n//p
 for x in stereo:
  full=x[:cycles*p].reshape(cycles,p);template=np.median(full,axis=0);den=float(np.dot(template,template))+1e-20
  result=x.copy()
  for i in range(0,n,p):
   block=x[i:i+p];t=template[:len(block)];g=float(np.dot(block,t)/(np.dot(t,t)+1e-20));g=np.clip(g,.6,1.4);result[i:i+len(block)]-=.90*g*t
  out.append(result)
 return np.array(out),dict(period=p,peak=peak,repeat=repeat,accepted=True,cycles=cycles)
def tf(stereo):
 f,t,L=signal.stft(stereo[0],fs=FS,nperseg=1024,noverlap=768,window='hann',boundary='zeros',padded=True)
 _,_,R=signal.stft(stereo[1],fs=FS,nperseg=1024,noverlap=768,window='hann',boundary='zeros',padded=True)
 phase=np.angle(L*np.conj(R)); return f,L,R,phase
def blind_lags(stereo):
 f,L,R,phase=tf(stereo);good=(f>=500)&(f<=5000);energy=np.sqrt(np.abs(L[good])*np.abs(R[good])); score=[]; grid=np.arange(-6,7)
 omega=2*np.pi*f[good]/FS;den=np.maximum(energy.sum(axis=0),1e-15)
 for d in grid: score.append(np.sum(energy*np.cos(phase[good]-omega[:,None]*d),axis=0)/den)
 score=np.array(score);mask=den>=max(1e-8,np.percentile(den,80)*.12);dominant=np.argmax(score[:,mask],axis=0);hist=np.bincount(dominant,minlength=len(grid));support=hist/max(1,hist.sum());inds=sorted(range(len(grid)),key=lambda k:(-support[k],abs(grid[k]),grid[k]));selected=[]
 for k in inds:
  if support[k]<.08:break
  if all(abs(grid[k]-x)>=2 for x in selected):selected.append(int(grid[k]))
  if len(selected)>=4:break
 return selected,dict(grid=grid.tolist(),dominant_counts=hist.tolist(),valid_windows=int(mask.sum()),support=support.tolist())
def separate(stereo,lags):
 if not lags:return np.zeros((0,stereo.shape[1]))
 f,L,R,phase=tf(stereo);w=2*np.pi*f/FS;score=np.stack([np.exp(4*(np.cos(phase-w[:,None]*d)-1)) for d in lags]);den=score.sum(axis=0)+.20;outs=[]
 for i,d in enumerate(lags):
  beam=.5*(L+R*np.exp(1j*w[:,None]*d));mask=score[i]/den;_,x=signal.istft(beam*mask,fs=FS,nperseg=1024,noverlap=768,window='hann',boundary=True);outs.append(x[:stereo.shape[1]])
 return np.array(outs)
def assignment(candidates,refs):
 if not len(candidates):return {},[]
 matrix=np.array([[sisdr(y,s) for s in refs] for y in candidates]);rr,cc=optimize.linear_sum_assignment(-matrix);return {int(j):int(i) for i,j in zip(rr,cc)},matrix.tolist()
def main():
 meta={m['row']:m for m in json.loads((ROOT/'meta.json').read_text())};assert sha(ROOT/'ggml-tiny.bin')==MODEL_SHA
 sources={}
 for k,v in meta.items():
  p=ROOT/f'{k}.f32';assert sha(p)==v['pcm_sha256'];sources[k]=np.fromfile(p,dtype='<f4').copy()
 assert len({m['speaker_id'] for m in meta.values()})==4
 m=Model(str(ROOT/'ggml-tiny.bin'),n_threads=2,language='ko',no_context=True,no_timestamps=True,temperature=0.,print_progress=False,print_realtime=False,print_timestamps=False,redirect_whispercpp_logs_to='/dev/null')
 def decode(x):
  x=np.asarray(x,np.float32);t=time.perf_counter();z=''.join(s.text for s in m.transcribe(x)).strip();return z,time.perf_counter()-t
 out=dict(runtime='pywhispercpp1.5.1',model_sha256=MODEL_SHA,model_revision='fb5ed9369c26eaf08392504d8446da431e0fffb9',threads=2,language='ko',no_context=True,no_timestamps=True,metadata=[{k:v for k,v in r.items() if k!='reference'} for r in meta.values()],cases=[],controls=[])
 def save():pathlib.Path('results.json').write_text(json.dumps(out,ensure_ascii=False,indent=2))
 for name,spec in CASE_SPEC.items():
  mix,speech,music_true,refs,gain=build(spec,sources); t=time.perf_counter();res,diag=periodic_residual(mix);lags,bdiag=blind_lags(res);oracle=separate(res,spec['lag']);blind=separate(res,lags);elapsed=time.perf_counter()-t;assign,matrix=assignment(blind,refs)
  clean_diag=[]
  for i,s in enumerate(refs):
   x=np.array([s,delay(s,spec['lag'][i])]);rr,di=periodic_residual(x);clean_diag.append(dict(accepted=di['accepted'],peak=di['peak'],repeat=di['repeat'],unchanged=bool(np.array_equal(x,rr))))
  case=dict(name=name,spec=spec,gain=gain,period=diag,blind_lags=lags,blind_peak=bdiag,assign=assign,assignment_sisdr=matrix,filter_wall_s=elapsed,clean_guard=clean_diag,music_SDR_before=sisdr(mix[0],speech[0]),music_SDR_after=sisdr(res[0],speech[0]),rows=[]);out['cases'].append(case);save()
  base_text,base_time=decode(mix[0]);res_text,res_time=decode(res[0]);nomusic_text,nomusic_time=decode(speech[0]);case['shared_decode_wall_s']={'raw':base_time,'recurrence':res_time,'no_music':nomusic_time}
  for i,row in enumerate(spec['rows']):
   ref=meta[row]['reference'];s=refs[i];clean_text,clean_time=decode(s);o_text,o_time=decode(oracle[i]);inds=assign.get(i);b_text,b_time=('',0.) if inds is None else decode(blind[inds]);cand=np.zeros_like(s) if inds is None else blind[inds]
   entry=dict(row=row,speaker_id=meta[row]['speaker_id'],gain_db=spec['gain_db'][i],true_lag=spec['lag'][i],assigned_blind_lag=None if inds is None else lags[inds],raw=metrics(ref,base_text),recurrence=metrics(ref,res_text),nomusic=metrics(ref,nomusic_text),clean=metrics(ref,clean_text),oracle=metrics(ref,o_text),blind=metrics(ref,b_text),si_sdr={x: sisdr(y,s) for x,y in [('raw',mix[0]),('recurrence',res[0]),('oracle',oracle[i]),('blind',cand)] if x!='blind' or inds is not None} | ({'blind':None} if inds is None else {}),activity={x:activity(y,s) for x,y in [('raw',mix[0]),('oracle',oracle[i]),('blind',cand)]},decode_wall_s={'clean':clean_time,'oracle':o_time,'blind':b_time});case['rows'].append(entry);save();print(name,row,'raw',entry['raw'],'clean',entry['clean'],'oracle',entry['oracle'],'blind',entry['blind'],'SI',entry['si_sdr'],flush=True)
  print(name,'period',diag,'blind',lags,'music SDR',case['music_SDR_before'],case['music_SDR_after'],'filter',elapsed,'clean guard',clean_diag,flush=True)
  if name=='two':
   residual_only,di=periodic_residual(music_true);a,ta=decode(music_true[0]);b,tb=decode(residual_only[0]);out['controls'].append(dict(name='music_only',period=di,raw_false_tokens=len(tokens(a)),filtered_false_tokens=len(tokens(b)),residual_rms_ratio=rms(residual_only[0])/rms(music_true[0]),raw_wall=ta,filtered_wall=tb));save()
 out['rss_kib']=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss;save()
if __name__=='__main__':main()
