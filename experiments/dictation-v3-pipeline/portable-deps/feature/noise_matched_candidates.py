"""Domain-blind noise-matched templates; disjoint source-noise intervals, same synthetic speakers."""
import argparse,collections,json,statistics,tempfile,time
from pathlib import Path
import numpy as np
from noise_robust_token import read,write,mix,rank
from build_fast import wav
from pattern_search import Search
from tempo_invariance import load,rep
from evaluate_holdout import hash_file
from compact_token_v2 import CompactSearch,pack,encode,PROJECTION,POPCOUNT
def tokens(v,l):
 a=np.clip(v,-6,6).reshape(-1,288)/np.sqrt(288);b=np.clip(l,-6,6).reshape(-1,96)/np.sqrt(96)
 return np.packbits(np.ascontiguousarray(np.concatenate([a,b],axis=1),dtype=np.float32)@PROJECTION>=0,axis=1)
class Bank:
 def __init__(self,e,features):
  self.e=e
  self.ref=[np.stack([e.ref[j],*[(q[j]-e.stats[j][0])/e.stats[j][1] for q in features]],axis=1).astype(np.float32) for j in (0,1)]
  self.bits=tokens(self.ref[0].reshape(-1,24,12),self.ref[1].reshape(-1,8,12)).reshape(len(e.labels),5,32)
 def query(self,q,token):
  d=POPCOUNT[np.bitwise_xor(self.bits,token)].sum(axis=2,dtype=np.int32).min(axis=1)
  edge=np.partition(d,31)[31];ids=np.flatnonzero(d<=edge)
  # Same reference scaling and original per-label clean uncertainty weights across all domains.
  scores=np.zeros((len(ids),5),dtype=np.float64)
  for i,factor in enumerate((.65,.35)):
   z=self.ref[i][ids]-q[i]
   scores+=factor*np.sum(z*z*self.e.w[i][ids,None,:,:],axis=(2,3))
  return d,ids,scores.min(axis=1)
def query(e,base,bank,p,expected=None):
 try:
  t=time.perf_counter_ns();q=e.prepare(p);packed=pack(q);encoded=encode(packed);prep=(time.perf_counter_ns()-t)/1000
 except ValueError as ex:return {'status':'UNSUPPORTED','recognized':False,'reason':str(ex)}
 out={}
 for k in ('clean','matched'):
  t=time.perf_counter_ns()
  if k=='clean':
   d=base.hamming(encoded);ids,scores=base.rerank(q,encoded)
  else:d,ids,scores=bank.query(q,packed)
  elapsed=(time.perf_counter_ns()-t)/1000
  r={'status':'REVIEW_ONLY','recognized':False,'prep_us':prep,'search_us':elapsed,'shortlist_size':len(ids),'best_hamming':int(d.min())}
  if expected is not None:
   target=e.labels.index(expected);found=np.flatnonzero(ids==target)
   r['hamming_rank']=rank(d,target);r['rerank_rank']=rank(scores,found[0]) if len(found) else None
  out[k]=r
 return out
def summary(rows):
 out={}
 for mode in ('clean','matched'):
  good=[x[mode] for x in rows if mode in x and x[mode]['status']=='REVIEW_ONLY']
  q={'n':len(rows),'supported':len(good),'coverage':sum(r['rerank_rank'] is not None for r in good)}
  for m in ('hamming_rank','rerank_rank'):
   q[m]={f'top{n}_{name}':sum(r[m] is not None and r[m][i]<=n for r in good) for n in (1,5) for i,name in enumerate(('possible','guaranteed'))}
  q['median_search_us']=round(statistics.median(r['search_us'] for r in good),2)
  out[mode]=q
 return out
def main():
 p=argparse.ArgumentParser()
 for k in ('db','normal','fast','bus','fan','report'):p.add_argument('--'+k,type=Path,required=True)
 a=p.parse_args();e=Search(a.db);base=CompactSearch(e)
 normal=load(a.normal,'normal');fast=dict(load(a.fast,'fast'));norm=dict(normal)
 noise={'bus':read(a.bus),'fan':read(a.fan)}
 report={'method':'399 same-label local synthetic normal reference waveforms. Clean six-tempo normalized feature median + four noisy normal templates (bus/fan +10/0 dB), all reference noise restricted first3s. Query 96 frequency-stratified labels alternate normal/fast; noise offsets>=4s, disjoint. Query SNRs +10/0/-5, no SNR oracle: minimum Hamming across all 5 templates per label, tie-inclusive shortlist32, minimum fixed weighted full feature distance across templates. Clean-only same 399 index uses identical scaling/weights and shortlist. No holdout tuning or human claim. Noise-only output review-only, not a VAD demonstration.', 'db_sha256':hash_file(a.db)}
 with tempfile.TemporaryDirectory() as td:
  path=Path(td)/'x.wav'
  features=[];train_rows=[]
  for source in ('bus','fan'):
   n=noise[source]
   for snr in (10,0):
    reps=[]
    for lab in e.labels:
     s=read(norm[lab]);offset=16000+(ord(lab)*7919)%(48000-16000-len(s))
     x,cal,actual=mix(s,n,offset,snr);assert offset+len(s)<=48000
     write(path,x);reps.append(rep(path)[:2])
    features.append([np.stack([r[i] for r in reps]) for i in (0,1)])
    train_rows.append({'source':source,'snr':snr,'count':len(reps)})
    print('train',source,snr,len(reps),flush=True)
  bank=Bank(e,features);report['train_rows']=train_rows
  report['reference_feature_bytes']=sum(r.nbytes for r in bank.ref)
  report['token_bytes']=bank.bits.nbytes
  sel=[(l,p if i%2==0 else fast[l], 'normal' if i%2==0 else 'fast1.5') for i,(l,p) in enumerate([normal[i] for i in np.linspace(0,len(normal)-1,96,dtype=int)])]
  rows=[dict(label=l,mode=m,**query(e,base,bank,p,l)) for l,p,m in sel]
  report['clean_control']={'summary':summary(rows),'rows':rows};print('clean',report['clean_control']['summary'],flush=True)
  for source,n in noise.items():
   for snr in (10,0,-5):
    rows=[]
    for l,p,m in sel:
     s=read(p);offset=64000+(ord(l)*7919)%(len(n)-64000-len(s))
     x,cal,actual=mix(s,n,offset,snr);write(path,x)
     rows.append(dict(label=l,mode=m,snr=round(actual,6),offset_samples=offset,**query(e,base,bank,path,l)))
    key=f'{source}_{snr}dB';report[key]={'summary':summary(rows),'rows':rows};print(key,report[key]['summary'],flush=True)
   ctrl=[]
   for i,length in enumerate((4000,8000,12000,16000)):
    offset=64000+i*18000;x=n[offset:offset+length];write(path,x);ctrl.append(dict(offset_samples=offset,samples=length,**query(e,base,bank,path)))
   report[source+'_noise_only']=ctrl
 a.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':main()
