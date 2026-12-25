#!/usr/bin/env python3
"""Anonymous, within-session A/B/A speech-edit controls with short-window matching."""
import argparse,json,pathlib,subprocess,time
import numpy as np
from scipy.fft import dct
import pyarrow.parquet as pq
from evaluate import decode,digest,EXPECTED,REV,feats
from unknown_count import train,predict,match_anchor,mix,NOISE_SHA
from noise_matched import domain_model

FS=16000;HOP=3200
def short_feature(x):
 # Same MFCC c1..12 mean/std + quantiles as previous pilot, allow short windows
 # but require >=15 actual active 25ms frames (at least 150ms frame hops).
 if len(x)<6400:raise ValueError('short window')
 frames=np.lib.stride_tricks.sliding_window_view(x,400)[::160]
 power=np.mean(frames**2,axis=1);a=power>max(1e-7,np.max(power)*.005)
 if sum(a)<15:raise ValueError('too little active')
 frames=frames[a];sf=np.abs(np.fft.rfft(frames*np.hanning(400),512))**2
 mel=lambda hz:2595*np.log10(1+hz/700)
 hz=lambda m:700*(10**(m/2595)-1)
 f=np.arange(257)*FS/512;e=hz(np.linspace(mel(50),mel(7600),28))
 fb=np.maximum(0,np.minimum((f[None,:]-e[:-2,None])/(e[1:-1]-e[:-2])[:,None],(e[2:,None]-f[None,:])/(e[2:]-e[1:-1])[:,None]))
 m=dct(np.log(np.maximum(sf@fb.T,1e-12)),type=2,norm='ortho',axis=1)[:,1:13]
 return np.concatenate([m.mean(0),m.std(0),np.quantile(m,[.1,.5,.9],axis=0).ravel()])
def center(x,n):
 if len(x)<n:raise ValueError('short source')
 # Deterministic center crop; no label-based content selection.
 start=(len(x)-n)//2;return x[start:start+n]
def short_anchors(roots,p,win):
 # Three deterministic crops per anchor (can overlap within anchor); independent query utterances.
 x=[];labels=[]
 for a,label in zip(roots,p):
    positions=np.linspace(0,len(a)-win,3,dtype=int)
    for st in positions:
      try:x.append(short_feature(a[st:st+win]));labels.append(label)
      except ValueError:pass
 return domain_model(np.array(x),np.array(labels))
def safe_predict(f,domain):
 try:return predict(f,*domain)
 except ValueError:return -1
def hysteresis(pred):
 # No backfill. First or changed group needs two consecutive accepted windows;
 # unknown windows do not inherit last identity. This is causal once window closes.
 out=[];previous=-1
 for label in pred:
  out.append(label if label!=-1 and label==previous else -1)
  previous=label
 return np.array(out)
def metrics(pred,truth,target,refmap,centers,onset,dur,window):
 # target retention and exclusion scored only on designated source intervals;
 # mixed label/transition bins are excluded earlier. Both abstention and other
 # group exclude intruder, reported separately. Labels compared to anchor mapping only.
 a=truth==0;b=truth==1;keep=pred==target if target!=-1 else np.zeros(len(pred),bool)
 # Missing initial target abstains the entire turn; reference labels are
 # never used to choose whether to emit candidate decisions.
 if target==-1:pred=np.full(len(pred),-1)
 mer=int(np.sum(b&keep));ret=int(np.sum(a&keep))
 accepted=pred!=-1
 # first confirmed non-target after B begins, actual timestamp at window close.
 ii=np.flatnonzero(b&(pred!=-1)&~keep)
 delay=None if len(ii)==0 else (centers[ii[0]]+window/2-onset)/FS
 return dict(target_cells=int(a.sum()),intruder_cells=int(b.sum()),target_retained=ret,
             intruder_kept=mer,intruder_excluded=int(b.sum())-mer,
             intruder_explicit_other=int(np.sum(b&accepted&~keep)),intruder_abstain=int(np.sum(b&~accepted)),
             target_explicit_other=int(np.sum(a&accepted&~keep)),target_abstain=int(np.sum(a&~accepted)),
             accepted_cells=int(accepted.sum()),total_cells=len(pred),handoff_s=delay)
def summarize(rows):
 keys=[k for k in rows[0] if k!='handoff_s'];v={k:sum(r[k] for r in rows) for k in keys}
 v.update(target_retention=v['target_retained']/v['target_cells'] if v['target_cells'] else None,
          intruder_exclusion=v['intruder_excluded']/v['intruder_cells'] if v['intruder_cells'] else None,
          coverage=v['accepted_cells']/v['total_cells'] if v['total_cells'] else None,
          handoffs_detected=sum(r['handoff_s'] is not None for r in rows),
          handoff_median_s=float(np.median([r['handoff_s'] for r in rows if r['handoff_s'] is not None])) if any(r['handoff_s'] is not None for r in rows) else None)
 return v
def main():
 p=argparse.ArgumentParser();p.add_argument('--parquet',type=pathlib.Path,required=True);p.add_argument('--noise',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
 assert digest(a.parquet)==EXPECTED and digest(a.noise)==NOISE_SHA
 noise=subprocess.check_output(['ffmpeg','-v','error','-nostdin','-i',str(a.noise),'-t','60','-ar','16000','-ac','1','-f','s16le','pipe:1'])
 bus=np.frombuffer(noise,dtype='<i2').astype(float)/32768;assert len(bus)==960000
 table=pq.read_table(a.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels);assert len(groups)==10 and len(labels)==457
 rng=np.random.default_rng(731);rng.shuffle(groups);all_results={};unsupported=0;target_inits={};timings=[];session_K=[]
 for si in [0,1]:
  ss=np.random.default_rng(982+si);noise_rng=np.random.default_rng(487+si);roots=[];anchors=[];queries=[];at=[];qt=[]
  for ix,lab in enumerate(groups[si*5:si*5+5]):
   chosen=ss.choice(np.flatnonzero(labels==lab),12,replace=False)
   for k,row in enumerate(chosen):
    x=decode(table.column('audio')[int(row)].as_py()['bytes'],1)
    if k<6:roots.append(x);anchors.append(feats(x)[1]);at.append(ix)
    else:queries.append(x);qt.append(ix)
  anchors=np.array(anchors);at=np.array(at);qt=np.array(qt)
  mu,sd,model,k,sil=train(anchors);session_K.append(k);assert model is not None
  mapping=match_anchor(at,model[0]);domains={win:short_anchors(roots,model[0],win) for win in [12800,19200]}
  for i,x in enumerate(queries):
   j=(i+6)%len(queries);assert qt[i]!=qt[j]
   try:fore=center(x,64000)
   except ValueError:unsupported+=1;continue
   # Initial target group acquired from first 2s only; scoring mapping is
   # learned from separate anchor reference labels, never feeds prediction.
   target=predict(feats(fore[:32000])[1],mu,sd,model)
   valid=target!=-1 and mapping.get(target)==qt[i]
   for dur in [6400,12800,19200]:
    intr=center(queries[j],dur);z=np.concatenate([fore[:32000],intr,fore[32000:]])
    for cond in ['clean','bus_10db']:
     if cond=='clean':y=z
     else:
      st=int(noise_rng.integers(640000,960000-len(z)+1));y=mix(z,bus[st:st+len(z)],10)
     # Whole-turn label and initial target are separate model calls.
     whole=predict(feats(y)[1],mu,sd,model)
     for win,domain in domains.items():
      centers=np.arange(HOP//2,len(z),HOP);truth=np.where((centers>=32000)&(centers<32000+dur),1,0)
      # All bins are source-of-interval labels, independent of actual word/phoneme boundaries.
      pred=[]
      for c in centers:
       # Edge windows reflect only existing in-turn samples, zero padding.
       lo=int(c-win//2);hi=lo+win;f=np.pad(y[max(0,lo):min(len(y),hi)],(max(0,-lo),max(0,hi-len(y))))
       try:
        t0=time.perf_counter_ns();g=short_feature(f);v=safe_predict(g,domain);timings.append((time.perf_counter_ns()-t0)/1e6)
       except ValueError:v=-1
       pred.append(v)
      direct=np.array(pred);hyst=hysteresis(direct)
      key=f'{cond}_{dur/FS:g}s_insert_{win/FS:g}s_window'
      out=all_results.setdefault(key,{'forced_keep':[],'whole_turn':[],'window':[],'hysteresis':[]})
      target_inits.setdefault(key,[0,0]);target_inits[key][0]+=1;target_inits[key][1]+=int(valid)
      # For forced-keep baseline assume target continued. The same invalid
      # target initialization is not mistaken for success in candidate paths.
      out['forced_keep'].append(metrics(np.full(len(centers),99),truth,99,mapping,centers,32000,dur,win))
      tt=target
      for name,values in [('whole_turn',np.full(len(centers),whole)),('window',direct),('hysteresis',hyst)]:
       out[name].append(metrics(values,truth,tt,mapping,centers,32000,dur,win))
  # control sessions with no insertion also require retention; label all center bins A.
  for i,x in enumerate(queries):
   try:y=center(x,64000)
   except ValueError:continue
   target=predict(feats(y[:32000])[1],mu,sd,model);tt=target
   whole=predict(feats(y)[1],mu,sd,model)
   for win,domain in domains.items():
    centers=np.arange(HOP//2,len(y),HOP);truth=np.zeros(len(centers),dtype=int);pred=[]
    for c in centers:
     lo=int(c-win//2);hi=lo+win;f=np.pad(y[max(0,lo):min(len(y),hi)],(max(0,-lo),max(0,hi-len(y))))
     try:v=safe_predict(short_feature(f),domain)
     except ValueError:v=-1
     pred.append(v)
    direct=np.array(pred);key=f'clean_NO_INSERT_{win/FS:g}s_window';out=all_results.setdefault(key,{'forced_keep':[],'whole_turn':[],'window':[],'hysteresis':[]})
    target_inits.setdefault(key,[0,0]);target_inits[key][0]+=1;target_inits[key][1]+=int(tt!=-1 and mapping.get(tt)==qt[i])
    out['forced_keep'].append(metrics(np.full(len(centers),99),truth,99,mapping,centers,1e10,0,win))
    for name,values in [('whole_turn',np.full(len(centers),whole)),('window',direct),('hysteresis',hysteresis(direct))]:
     out[name].append(metrics(values,truth,tt,mapping,centers,1e10,0,win))
  print('session done',si+1,'estimated K',k,flush=True)
  for arr in roots+queries:arr.fill(0)
  anchors.fill(0);at.fill(0);qt.fill(0);mu.fill(0);sd.fill(0)
  for arr in model:arr.fill(0)
  for m,s,d in domains.values():
   m.fill(0);s.fill(0)
   for arr in d:arr.fill(0)
 result={k:{'turns':target_inits[k][0],'correct_initial_group':target_inits[k][1],**{name:summarize(v) for name,v in methods.items()}} for k,methods in all_results.items()}
 out={'source_revision':REV,'source_sha256':EXPECTED,'noise_sha256':NOISE_SHA,'method':'Public Korean clean, A 4s centered contiguous utterance split 2s/2s, B 0.4/0.8/1.2s center crop from other source; sequential edit not overlapped, no word truth, speech-label intervals only; unknown K and independent anchor utterances, short anchors inherit estimated cluster. Fixed symmetric windows0.8/1.2s, 0.2s hop; first 2s establishes tentative target; onset truth not used by classifier. Two consecutive same accepted labels hysteresis, no backfill. Fully padded edges considered low energy. Initial group correctness is scoring-only; absent group means all decisions abstain. Target retention is source interval retention, not identity. Time bins include silence, ground truth source of edited interval, not words. Noise +10dB same public bus late segment; initial group still acquired from the clean prefix, no noisy acquisition or noise-aware profiles. Handoff delay includes half-window lookahead; whole turn forced label not real-time; no ASR accuracy measured. No IDs/embeddings saved.','estimated_K':session_K,'unsupported_source_turns':unsupported,'window_feature_predict_ms_median':float(np.median(timings)),'results':result}
 a.output.write_text(json.dumps(out,indent=2)+'\n');print(json.dumps({k:{'turns':v['turns'],'retention':v['window']['target_retention'],'excluded':v['window']['intruder_exclusion'],'handoffs':v['window']['handoffs_detected']} for k,v in result.items()},indent=2))
if __name__=='__main__':main()
