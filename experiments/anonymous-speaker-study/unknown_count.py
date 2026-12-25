#!/usr/bin/env python3
"""Ephemeral unknown-K grouping and ambiguity rejection; aggregate-only research."""
import argparse,json,pathlib,subprocess,time
import numpy as np
from scipy.cluster.hierarchy import linkage,fcluster
from scipy.spatial.distance import cdist
from scipy.optimize import linear_sum_assignment
import pyarrow.parquet as pq
from evaluate import decode,feats,digest,EXPECTED,REV

NOISE_SHA='755b7a65ba5ec5cdcd2ca629a239ff6ea681fcb46c46dc5ef203a6ecbf71a094'
# Fixed design, not optimized on evaluation: k=2..8 silhouette; require >=.2,
# group support>=3, distance <=1.25x max leave-one-out anchor radius, and
# nearest distance <=.75 second-nearest. Unknown-K does not mean arbitrary K.
def silhouette(z,p):
 d=cdist(z,z);vals=[]
 for i,q in enumerate(p):
  same=np.flatnonzero(p==q)
  if len(same)==1:vals.append(0.);continue
  a=d[i,same].sum()/(len(same)-1)
  b=min(d[i,p==k].mean() for k in np.unique(p) if k!=q)
  vals.append((b-a)/max(a,b,1e-12))
 return float(np.mean(vals))
def estimate(z):
 tree=linkage(z,method='average',metric='euclidean');candidates=[]
 for k in range(2,min(8,len(z)-1)+1):
  p=fcluster(tree,k,criterion='maxclust')
  if len(np.unique(p))==k:candidates.append((silhouette(z,p),k,p))
 if not candidates:return None,0,0.
 val,k,p=max(candidates,key=lambda t:(t[0],-t[1]))
 return (p if val>=.2 else None),k,val
def train(x):
 mu=x.mean(0);sd=np.maximum(x.std(0),1e-7);z=(x-mu)/sd
 p,k,sil=estimate(z)
 if p is None:return mu,sd,None,k,sil
 cent=[];rad=[]
 for label in np.unique(p):
  a=z[p==label]
  cent.append(a.mean(0))
  if len(a)<3:rad.append(0.)
  else:
   loo=(a.sum(0)-a)/(len(a)-1)
   rad.append(1.25*max(np.linalg.norm(a-loo,axis=1)))
 return mu,sd,(p,np.array(cent),np.array(rad)),k,sil
def predict(x,mu,sd,model):
 if model is None:return -1
 p,cent,rad=model
 d=np.linalg.norm(cent-(x-mu)/sd,axis=1);o=np.argsort(d);i,j=o[:2]
 return int(np.unique(p)[i]) if rad[i]>0 and d[i]<=rad[i] and d[i]<=.75*d[j] else -1
def match_anchor(truth,pred):
 a=np.unique(truth);b=np.unique(pred);m=np.array([[np.sum((truth==i)&(pred==j)) for j in b] for i in a]);r,c=linear_sum_assignment(-m)
 return {int(b[j]):int(a[i]) for i,j in zip(r,c)}
def mix(a,b,snr):
 n=min(len(a),len(b));a=a[:n];b=b[:n]
 scale=np.sqrt(np.mean(a*a)/max(np.mean(b*b),1e-12))*10**(-snr/20)
 y=a+scale*b
 # common gain, no clipping; underlying labels remain distinct.
 return y/max(1.,float(np.max(np.abs(y)))*1.001)
def evaluate_queries(qtruth,pred,mapping):
 mask=pred!=-1;n=len(pred);accepted=int(mask.sum());correct=sum(mapping.get(int(x),-999)==int(y) for x,y in zip(pred[mask],qtruth[mask]))
 a=qtruth[mask];p=pred[mask];t=a[:,None]==a[None,:];v=p[:,None]==p[None,:];i=np.triu_indices(len(a),1);t=t[i];v=v[i]
 return dict(n=n,accepted=accepted,correct=int(correct),incorrect=accepted-int(correct),abstained=n-accepted,same_pairs=int(t.sum()),different_pairs=int((~t).sum()),false_merge=int((~t&v).sum()),false_split=int((t&~v).sum()))
def main():
 p=argparse.ArgumentParser();p.add_argument('--parquet',required=True,type=pathlib.Path);p.add_argument('--noise',required=True,type=pathlib.Path);p.add_argument('--output',required=True,type=pathlib.Path);q=p.parse_args()
 assert digest(q.parquet)==EXPECTED and digest(q.noise)==NOISE_SHA
 bus=subprocess.check_output(['ffmpeg','-v','error','-nostdin','-i',str(q.noise),'-t','60','-ar','16000','-ac','1','-f','s16le','pipe:1'])
 bus=np.frombuffer(bus,dtype='<i2').astype(float)/32768;assert len(bus)==960000
 table=pq.read_table(q.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels);assert len(groups)==10 and len(labels)==457
 rng=np.random.default_rng(731);rng.shuffle(groups);sessions=[]
 for si in [0,1]:
  ss=np.random.default_rng(982+si);anchors=[];queries=[];atruth=[];qtruth=[];a_time=[]
  for ix,lab in enumerate(groups[si*5:si*5+5]):
   indices=np.flatnonzero(labels==lab);chosen=ss.choice(indices,12,replace=False)
   for k,row in enumerate(chosen):
    raw=table.column('audio')[int(row)].as_py()['bytes']
    plain=decode(raw,1)
    if k<6:
     t0=time.perf_counter_ns();f=feats(plain)[1];a_time.append((time.perf_counter_ns()-t0)/1e6);anchors.append(f);atruth.append(ix)
    else:
     fast=decode(raw,1.5);queries.append((plain,fast));qtruth.append(ix)
  atruth=np.array(atruth);qtruth=np.array(qtruth);anchors=np.array(anchors);t0=time.perf_counter_ns();mu,sd,model,k,sil=train(anchors);fit_ms=(time.perf_counter_ns()-t0)/1e6
  mapping=match_anchor(atruth,model[0]) if model is not None else {}
  result={'estimated_k':k,'anchor_silhouette':sil,'fit_ms':fit_ms,'anchor_feature_median_ms':float(np.median(a_time)),'stable_cluster':model is not None,'conditions':{}}
  for name in ['clean','mixed_1_1.5','fast_1.5','bus_10db','bus_0db','overlap_equal_power']:
   pred=[];feature_times=[];pred_times=[]
   for i,(plain,fast) in enumerate(queries):
    if name=='clean':x=plain
    elif name=='mixed_1_1.5':x=fast if i%2 else plain
    elif name=='fast_1.5':x=fast
    elif name.startswith('bus'):
     # Public bus ambience contains background conversation; additive stress only.
     start=int(ss.integers(0,len(bus)-len(plain)+1));x=mix(plain,bus[start:start+len(plain)],10 if name=='bus_10db' else 0)
    else:
     # Distinct anonymous speakers within same mock session, equal-power overlay.
     j=(i+6)%len(queries);assert qtruth[i]!=qtruth[j];x=mix(plain,queries[j][0],0)
    try:
     t0=time.perf_counter_ns();f=feats(x)[1];t1=time.perf_counter_ns();pr=predict(f,mu,sd,model);t2=time.perf_counter_ns()
     feature_times.append((t1-t0)/1e6);pred_times.append((t2-t1)/1e6)
    except ValueError:pr=-1
    pred.append(pr)
   pred=np.array(pred)
   if name=='overlap_equal_power':
    acc=int((pred!=-1).sum());r={'n':len(pred),'accepted_single_label_on_overlap':acc,'abstained':len(pred)-acc}
   else:r=evaluate_queries(qtruth,pred,mapping)
   r.update(feature_ms_median=float(np.median(feature_times)),prediction_ms_median=float(np.median(pred_times)))
   result['conditions'][name]=r
  sessions.append(result)
  # Explicitly destroy temporary features; no persisted embeddings or participant metadata.
  anchors.fill(0);atruth.fill(0);qtruth.fill(0);mu.fill(0);sd.fill(0)
  if model is not None:
   for arr in model:arr.fill(0)
  for arrs in queries:
   for arr in arrs:arr.fill(0)
  print('session completed',si+1,'estimated count',k,flush=True)
 results={}
 for name in sessions[0]['conditions']:
  cond=[s['conditions'][name] for s in sessions]
  keys=[k for k in cond[0] if k not in ('feature_ms_median','prediction_ms_median')]
  r={k:sum(c[k] for c in cond) for k in keys}
  if 'accepted' in r:
   r['coverage']=r['accepted']/r['n'];r['selective_accuracy']=r['correct']/r['accepted'] if r['accepted'] else None;r['false_merge_rate']=r['false_merge']/r['different_pairs'] if r['different_pairs'] else None;r['false_split_rate']=r['false_split']/r['same_pairs'] if r['same_pairs'] else None
  else:r['unsafe_single_label_rate']=r['accepted_single_label_on_overlap']/r['n']
  for k in ['feature_ms_median','prediction_ms_median']:r[k]=float(np.median([x[k] for x in cond]))
  results[name]=r
 out={'source':'Zeroth Korean CC BY4','source_sha256':EXPECTED,'dataset_revision':REV,'noise_source':'MariaDelCastillo Bus interior CC0; first verified 60s of partial official preview','noise_sha256':NOISE_SHA,'method':'Two disjoint mock sessions; 30 unlabeled anchor utterances and 30 different query utterances per session. K chosen by fixed silhouette across 2..8, min .2; no oracle K supplied. Same underlying query sets across variants, no cross-session models. Fixed radius/margin abstention. Cluster-to-reference permutation on separate anchor labels only. Overlay and background stress derived from existing public audio; no identity, raw audio or feature vectors saved.','sessions':[{'estimated_k':x['estimated_k'],'anchor_silhouette':x['anchor_silhouette'],'fit_ms':x['fit_ms'],'anchor_feature_median_ms':x['anchor_feature_median_ms'],'stable_cluster':x['stable_cluster']} for x in sessions],'results':results}
 q.output.write_text(json.dumps(out,indent=2)+'\n');print(json.dumps(results,indent=2))
if __name__=='__main__':main()
