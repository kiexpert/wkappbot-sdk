#!/usr/bin/env python3
"""Anonymous, ephemeral within-session voice clustering research only.
Never identifies persons or emits IDs/embeddings; output aggregate metrics.
"""
import argparse,hashlib,io,json,math,subprocess,time,pathlib,wave
import numpy as np
from scipy.fft import dct
from scipy.cluster.hierarchy import linkage,fcluster
from scipy.optimize import linear_sum_assignment
import pyarrow.parquet as pq

REV='1fe937899f828af822293d05e086200946088bdf'
EXPECTED='2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502'
def digest(p):
 h=hashlib.sha256()
 with p.open('rb') as f:
  while b:=f.read(1024*1024):h.update(b)
 return h.hexdigest()

def decode(encoded,rate):
 cmd=['ffmpeg','-v','error','-nostdin','-i','pipe:0','-map','0:a:0']
 if rate!=1:cmd+=['-af',f'atempo={rate}']
 cmd+=['-ar','16000','-ac','1','-f','s16le','pipe:1']
 p=subprocess.run(cmd,input=encoded,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=30)
 return np.frombuffer(p.stdout,dtype='<i2').astype(np.float64)/32768

def feats(samples):
 # Header-free, recording-level spectral summaries; ephemeral only.
 if len(samples)<16000:raise ValueError('short utterance')
 frames=np.lib.stride_tricks.sliding_window_view(samples,400)[::160]
 power=np.mean(frames**2,axis=1);active=power>max(1e-7,np.max(power)*.005)
 if sum(active)<30:raise ValueError('insufficient active frames')
 frames=frames[active]
 sf=np.abs(np.fft.rfft(frames*np.hanning(400),512))**2
 mel=lambda hz:2595*np.log10(1+hz/700)
 hz=lambda m:700*(10**(m/2595)-1)
 f=np.arange(257)*16000/512;e=hz(np.linspace(mel(50),mel(7600),28))
 fb=np.maximum(0,np.minimum((f[None,:]-e[:-2,None])/(e[1:-1]-e[:-2])[:,None],(e[2:,None]-f[None,:])/(e[2:]-e[1:-1])[:,None]))
 m=dct(np.log(np.maximum(sf@fb.T,1e-12)),type=2,norm='ortho',axis=1)[:,1:13]
 return np.concatenate([m.mean(0),m.std(0)]), np.concatenate([m.mean(0),m.std(0),np.quantile(m,[.1,.5,.9],axis=0).ravel()])

def cluster(x,k):
 # Unsupervised per-session feature scaling. Number of participants is known
 # from experimental construction, not discovered by the method.
 std=np.maximum(x.std(0),1e-7);z=(x-x.mean(0))/std
 return fcluster(linkage(z,method='average',metric='euclidean'),t=k,criterion='maxclust')

def scores(truth,pred):
 n=len(truth);actual=np.unique(truth);guessed=np.unique(pred)
 mat=np.zeros((len(actual),len(guessed)),dtype=int)
 for i,a in enumerate(actual):
  for j,b in enumerate(guessed):mat[i,j]=np.sum((truth==a)&(pred==b))
 r,c=linear_sum_assignment(-mat)
 t=truth[:,None]==truth[None,:];p=pred[:,None]==pred[None,:]
 iu=np.triu_indices(n,1);t=t[iu];p=p[iu]
 return dict(utterances=n,correct_after_permutation=int(mat[r,c].sum()),same_pairs=int(t.sum()),different_pairs=int((~t).sum()),false_split=int((t&~p).sum()),false_merge=int((~t&p).sum()),predicted_clusters=len(guessed))

def main():
 a=argparse.ArgumentParser();a.add_argument('--parquet',type=pathlib.Path,required=True);a.add_argument('--output',type=pathlib.Path,required=True);q=a.parse_args()
 assert digest(q.parquet)==EXPECTED,'unexpected source hash'
 table=pq.read_table(q.parquet,columns=['speaker_id','audio'])
 rng=np.random.default_rng(731);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels)
 assert len(groups)==10 and len(labels)==457
 rng.shuffle(groups);result={}
 # Two disjoint groups of five are separate mock conversation sessions.
 for condition in ['normal','mixed_1_1.5','fast_1.5']:
  totals={}
  for si in [0,1]:
   # Select different actual utterances, never duplicated in a given session.
   # Reproducible pairing of underlying sets across tested conditions.
   ss=np.random.default_rng(982+si);selected=[];truth=[]
   for ix,lab in enumerate(groups[si*5:si*5+5]):
    indices=np.flatnonzero(labels==lab);chosen=ss.choice(indices,12,replace=False)
    selected.extend(chosen);truth.extend([ix]*12)
   order=ss.permutation(len(selected));selected=np.array(selected)[order];truth=np.array(truth)[order]
   feature_sets=[[],[]];feature_time=[];decode_time=[]
   for i,row in enumerate(selected):
    rate=1 if condition=='normal' else 1.5 if condition=='fast_1.5' else (1.5 if i%2 else 1)
    encoded=table.column('audio')[int(row)].as_py()['bytes']
    t0=time.perf_counter_ns();x=decode(encoded,rate);t1=time.perf_counter_ns()
    f=feats(x);t2=time.perf_counter_ns()
    decode_time.append((t1-t0)/1e6);feature_time.append((t2-t1)/1e6)
    for ff,v in zip(feature_sets,f):ff.append(v)
    del x,encoded
   for name,lst in zip(['mean_std','mean_std_quantiles'],feature_sets):
    x=np.array(lst);t0=time.perf_counter_ns();pred=cluster(x,5);t1=time.perf_counter_ns()
    s=scores(truth,pred);s['cluster_ms']=(t1-t0)/1e6;s['feature_ms_median']=float(np.median(feature_time));s['decode_ms_median']=float(np.median(decode_time))
    totals.setdefault(name,[]).append(s)
    x.fill(0);pred.fill(0)
   for l in feature_sets:
    for v in l:v.fill(0)
   truth.fill(0);selected.fill(0)
  result[condition]={}
  for name,r in totals.items():
   sums={k:sum(s[k] for s in r) for k in ('utterances','correct_after_permutation','same_pairs','different_pairs','false_split','false_merge')}
   result[condition][name]={**sums,'permutation_accuracy':sums['correct_after_permutation']/sums['utterances'],'false_merge_rate':sums['false_merge']/sums['different_pairs'],'false_split_rate':sums['false_split']/sums['same_pairs'],'cluster_ms_median':float(np.median([x['cluster_ms'] for x in r])),'feature_ms_median':float(np.median([x['feature_ms_median'] for x in r])),'decode_ms_median':float(np.median([x['decode_ms_median'] for x in r])),'cluster_counts':[x['predicted_clusters'] for x in r]}
  print(condition,json.dumps(result[condition],ensure_ascii=False),flush=True)
 out={'source':'Zeroth-Korean (Lucas Jo and Wonkyum Lee), CC BY 4.0, OpenSLR SLR40','dataset_revision':REV,'source_archive_sha256':EXPECTED,'data_url':'https://huggingface.co/datasets/kresnik/zeroth_korean','method':'Two disjoint mock sessions, five participants each via corpus labels mapped only in RAM to session-local ordinal labels; 12 different utterances per participant, 60/session. Known K=5 agglomerative average linkage. No speech overlap. No cross-session templates, no participant identifiers, no raw audio or persistent embeddings. Tempo-only derivatives, not natural faster speech. Aggregate experiment metrics only.','results':result}
 q.output.write_text(json.dumps(out,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':main()
