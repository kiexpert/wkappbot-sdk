#!/usr/bin/env python3
"""Duration-matched target acquisition and established-label conditional comparison.
Reuses the earlier holdout as exploratory follow-up, not independent confirmation.
"""
import argparse,json,pathlib,time
import numpy as np
import pyarrow.parquet as pq
from evaluate import decode,digest,EXPECTED,REV,feats
from unknown_count import train,predict,match_anchor,mix
from speaker_switch import short_feature,center,short_anchors,safe_predict,hysteresis,metrics,summarize,FS,HOP

def infer_target(prefix,win,domain):
 # Never use target labels. Only windows fully contained in 2s prefix,
 # at least 2 accepted votes and strictly greater than all other groups.
 votes={}
 for start in range(0,len(prefix)-win+1,HOP):
  try: v=safe_predict(short_feature(prefix[start:start+win]),domain)
  except ValueError:v=-1
  if v!=-1:votes[v]=votes.get(v,0)+1
 ordered=sorted(votes.items(),key=lambda x:(-x[1],x[0]))
 if not ordered or ordered[0][1]<2:return -1
 if len(ordered)>1 and ordered[0][1]==ordered[1][1]:return -1
 return ordered[0][0]
def predictions(y,win,domain):
 centers=np.arange(HOP//2,len(y),HOP);pred=[]
 for c in centers:
  lo=int(c-win//2);hi=lo+win;f=np.pad(y[max(0,lo):min(len(y),hi)],(max(0,-lo),max(0,hi-len(y))))
  try:v=safe_predict(short_feature(f),domain)
  except ValueError:v=-1
  pred.append(v)
 return centers,np.array(pred)
def main():
 p=argparse.ArgumentParser();p.add_argument('--parquet',required=True,type=pathlib.Path);p.add_argument('--output',required=True,type=pathlib.Path);a=p.parse_args()
 assert digest(a.parquet)==EXPECTED
 table=pq.read_table(a.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels);assert len(groups)==10 and len(labels)==457
 rng=np.random.default_rng(731);rng.shuffle(groups);result={};init={};ks=[];unsupported=0
 for si in [0,1]:
  ss=np.random.default_rng(982+si);roots=[];anchors=[];queries=[];at=[];qt=[]
  for ix,lab in enumerate(groups[si*5:si*5+5]):
   chosen=ss.choice(np.flatnonzero(labels==lab),12,replace=False)
   for k,row in enumerate(chosen):
    x=decode(table.column('audio')[int(row)].as_py()['bytes'],1)
    if k<6:roots.append(x);anchors.append(feats(x)[1]);at.append(ix)
    else:queries.append(x);qt.append(ix)
  anchors=np.array(anchors);at=np.array(at);qt=np.array(qt);mu,sd,model,k,sil=train(anchors);assert model is not None;ks.append(k)
  mapping=match_anchor(at,model[0]);inverse={v:k for k,v in mapping.items()}
  domains={win:short_anchors(roots,model[0],win) for win in [12800,19200,25600]}
  for idx,x in enumerate(queries):
   j=(idx+6)%len(queries);assert qt[idx]!=qt[j]
   try:fore=center(x,64000)
   except ValueError:unsupported+=1;continue
   long_initial=predict(feats(fore[:32000])[1],mu,sd,model)
   established=inverse.get(int(qt[idx]),-1)  # conditional evaluation, not inferred; known session group.
   for win,d in domains.items():
    vote_initial=infer_target(fore[:32000],win,d)
    for condition,dur in [('clean',0),('sequential',6400),('sequential',12800),('sequential',19200),('overlap',12800)]:
     if condition=='clean':z=fore.copy()
     else:
      b=center(queries[j],dur)
      if condition=='sequential':z=np.concatenate([fore[:32000],b,fore[32000:]])
      else:
       z=fore.copy();z[32000:32000+dur]=mix(z[32000:32000+dur],b,0)
     centers,pred=predictions(z,win,d)
     truth=np.where((centers>=32000)&(centers<32000+dur),1,0)
     key=f'{condition}_{dur/FS:g}s_{win/FS:g}s'
     rows=result.setdefault(key,{});stats=init.setdefault(key,{n:[0,0] for n in ['full_inferred','short_vote_inferred','established_conditional']})
     for tag,target in [('full_inferred',long_initial),('short_vote_inferred',vote_initial),('established_conditional',established)]:
      stats[tag][0]+=1;stats[tag][1]+=int(target!=-1 and mapping.get(target)==qt[idx])
      for filter_name,v in [('window',pred),('hysteresis',hysteresis(pred))]:
       row=metrics(v,truth,target,mapping,centers,32000,dur,win)
       rows.setdefault(tag+'_'+filter_name,[]).append(row)
  for ar in roots+queries:ar.fill(0)
  at.fill(0);qt.fill(0);anchors.fill(0);mu.fill(0);sd.fill(0)
  for ar in model:ar.fill(0)
  for m,s,d in domains.values():
   m.fill(0);s.fill(0)
   for ar in d:ar.fill(0)
  print('session',si+1,'done',flush=True)
 out={'method':'Fixed duration-matched 0.8/1.2/1.6s windows, same 3 deterministic anchor crops, no query tuning. Initial acquisition comparison: previous 2s full template vs fixed short-window vote (min2 and unique plurality) vs established conditional anonymous cluster supplied via known anchor reference permutation; latter is not inferred or an identification claim. Same earlier holdout reused, exploratory. A/B/A sequential and paired equal-power overlay (B duration .8s over A, distinct from sequential). Intervals denote source origin only; overlap region treated as contaminated rather than labeled B-only, retention evaluated outside it. Any unresolved segment remains available for later review, never physically discarded. No raw audio/identity/embeddings saved.','source_revision':REV,'source_sha256':EXPECTED,'estimated_K':ks,'unsupported_turns':unsupported,'results':{k:{'initial_group':init[k],**{tag:summarize(v) for tag,v in rows.items()}} for k,rows in result.items()}}
 a.output.write_text(json.dumps(out,indent=2)+'\n')
 print(json.dumps({k:{'init':v['initial_group'],'established_retention':v['established_conditional_window']['target_retention'],'established_exclusion':v['established_conditional_window']['intruder_exclusion'],'short_retention':v['short_vote_inferred_window']['target_retention']} for k,v in out['results'].items()},indent=2))
if __name__=='__main__':main()
