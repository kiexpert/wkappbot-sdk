"""Fixed conservative noise adaptation on existing authorized synthetic speech/CC0 noise.
No user recording. Candidate lookup only, never automatic speech acceptance.
"""
import argparse,collections,hashlib,json,statistics,sys,tempfile,time,wave
from pathlib import Path
import numpy as np
from scipy.signal import stft,istft
ROOT=Path(__file__).resolve().parents[1]/'wk-pronunciation-pilot'
sys.path[:0]=[str(ROOT/x) for x in ('phase3','phase4','phase5','phase6-four')]
from pattern_search import Search
from tempo_invariance import load
from evaluate_holdout import hash_file
from build_fast import wav
from compact_token_v2 import pack,encode
from full_compact_index import FullIndex
def read(p):
 sr,x=wav(p);assert sr==16000;return x
def write(p,x):
 with wave.open(str(p),'wb') as w:
  w.setnchannels(1);w.setsampwidth(2);w.setframerate(16000)
  w.writeframes(np.round(np.clip(x,-1,32767/32768)*32768).astype('<i2').tobytes())
def rms(x):return float(np.sqrt(np.mean(x*x)))
def denoise(x,cal):
 # Separate noise-only w.r.t target, not necessarily free of other ambient talk.
 # Fixed under-subtraction and 35% magnitude floor; preserve uncertain spectral energy.
 _,_,z=stft(x,fs=16000,window='hann',nperseg=400,noverlap=240,nfft=512,boundary='zeros',padded=True)
 _,_,n=stft(cal,fs=16000,window='hann',nperseg=400,noverlap=240,nfft=512,boundary=None,padded=False)
 est=np.median(abs(n)**2,axis=1)[:,None]
 gain=np.sqrt(np.maximum(1-0.8*est/np.maximum(abs(z)**2,1e-12),.35**2))
 _,y=istft(z*gain,fs=16000,window='hann',nperseg=400,noverlap=240,nfft=512,boundary=True)
 if len(y)<len(x):raise ValueError('short inverse')
 return y[:len(x)]
def mix(s,n,offset,snr):
 env=np.convolve(s*s,np.ones(160)/160,'same');active=env>max(1e-7,.005*env.max());assert active.sum()>=800
 p=n[offset:offset+len(s)];assert len(p)==len(s)
 scale=rms(s[active])/max(rms(p[active]),1e-12)*10**(-snr/20)
 x=s+scale*p;gain=min(1,.95/max(abs(x).max(),1e-12));return x*gain,n[:16000]*scale*gain,20*np.log10(rms(s[active])/rms((scale*p)[active]))
def rank(scores,target):
 x=scores[target];return (1+int(np.sum(scores<x-1e-7)),int(np.sum(scores<=x+1e-7)))
def query(e,idx,path,expected=None):
 try:
  t=time.perf_counter_ns();q=e.prepare(path);v=encode(pack(q));feature_ns=time.perf_counter_ns()-t
 except ValueError as er:return {'status':'UNSUPPORTED','reason':str(er),'recognized':False}
 t=time.perf_counter_ns();d=idx.hamming(v);ids=idx.shortlist(v,32);scores=.65*e.dist(0,q[0],ids)+.35*e.dist(1,q[1],ids);ns=time.perf_counter_ns()-t
 r={'status':'REVIEW_ONLY','recognized':False,'feature_us':feature_ns/1000,'search_us':ns/1000,'shortlist_size':len(ids),'best_hamming':int(d.min()),'best_spectral':float(scores.min())}
 if expected is not None:
  target=ord(expected)-44032; r['hamming_rank']=rank(d,target); found=np.flatnonzero(ids==target);r['rerank_rank']=rank(scores,found[0]) if len(found) else None
 return r
def summary(rows):
 out={}
 for k in ('raw','adaptive'):
  good=[r[k] for r in rows if r[k]['status']=='REVIEW_ONLY'];v={'n':len(rows),'supported':len(good),'coverage':sum(r['rerank_rank'] is not None for r in good)}
  for m in ('hamming_rank','rerank_rank'):
   v[m]={f'top{n}_{name}':sum(r[m] is not None and r[m][i]<=n for r in good) for n in (1,5) for i,name in enumerate(('possible','guaranteed'))}
  v['median_feature_us']=round(statistics.median(r['feature_us'] for r in good),2) if good else None
  v['median_search_us']=round(statistics.median(r['search_us'] for r in good),2) if good else None
  out[k]=v
 out['median_denoise_us']=round(statistics.median(r['denoise_us'] for r in rows),2)
 return out
def main():
 p=argparse.ArgumentParser()
 for k in ('db','index','normal','fast','bus','fan','report'):p.add_argument('--'+k,type=Path,required=True)
 a=p.parse_args();e=Search(a.db);idx=FullIndex(a.index,hash_file(a.db));normal=load(a.normal,'normal');fast=dict(load(a.fast,'fast'))
 # 96 labels stratified by frequency order, alternate modes fixed before observing outcomes.
 selected=[(l,p if i%2==0 else fast[l], 'normal' if i%2==0 else 'fast1.5') for i,(l,p) in enumerate([normal[i] for i in np.linspace(0,len(normal)-1,96,dtype=int)])]
 data={'bus':read(a.bus),'fan':read(a.fan)}
 report={'method':'96 frequency-rank stratified labels, alternating normal/fast (48 each). Existing audio mixed at target-active +10/0/-5dB, separate first1s target-free calibration (ambient bus may contain other talk), test noise offsets >=3s, fixed deterministic label offsets, shared gain to avoid clipping. Fixed median noise power under-subtraction0.8 and magnitude floor0.35, Hann400 hop160 FFT512. Full11172 compact token Hamming tie-inclusive32 plus fixed acoustic rerank. No training or selection on holdout; review-only; no human or mobile claim.', 'source_db_sha256':hash_file(a.db),'source_index_sha256':hash_file(a.index),'noise_decoded_sha256':{k:hash_file(getattr(a,k)) for k in data},'selection':[(l,m) for l,_,m in selected]}
 with tempfile.TemporaryDirectory() as td:
  raw=Path(td)/'raw.wav';adapt=Path(td)/'adaptive.wav';rows=[]
  for l,p,m in selected:
   r=query(e,idx,p,l);rows.append({'label':l,'mode':m,'result':r})
  report['clean_rows']=rows
  for source,n in data.items():
   for snr in (10,0,-5):
    rows=[]
    for l,p,m in selected:
     s=read(p);offset=48000+(ord(l)*7919)%(len(n)-48000-len(s))
     x,cal,measured=mix(s,n,offset,snr)
     write(raw,x);t=time.perf_counter_ns();y=denoise(x,cal);dt=(time.perf_counter_ns()-t)/1000;write(adapt,y)
     rows.append({'label':l,'mode':m,'snr_db':round(measured,6),'offset_samples':offset,'denoise_us':dt,'raw':query(e,idx,raw,l),'adaptive':query(e,idx,adapt,l)})
    key=f'{source}_{snr}dB';report[key]={'summary':summary(rows),'rows':rows};print(key,report[key]['summary'],flush=True)
   controls=[]
   for i,length in enumerate((4000,8000,12000,16000)):
    offset=48000+i*18000;x=n[offset:offset+length];cal=n[:16000]
    write(raw,x);write(adapt,denoise(x,cal))
    controls.append({'samples':length,'offset_samples':offset,'raw':query(e,idx,raw),'adaptive':query(e,idx,adapt)})
   report[source+'_noise_only']=controls
 report['clean_summary']={'supported':sum(r['result']['status']=='REVIEW_ONLY' for r in report['clean_rows']),'top1_rerank_guaranteed':sum(r['result'].get('rerank_rank') is not None and r['result']['rerank_rank'][1]<=1 for r in report['clean_rows']),'top5_rerank_guaranteed':sum(r['result'].get('rerank_rank') is not None and r['result']['rerank_rank'][1]<=5 for r in report['clean_rows'])}
 a.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':main()
