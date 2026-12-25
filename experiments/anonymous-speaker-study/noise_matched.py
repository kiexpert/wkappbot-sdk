#!/usr/bin/env python3
"""Research-only ephemeral clean/noise-matched anonymous grouping; no IDs or embeddings output."""
import argparse,json,pathlib,subprocess,time
import numpy as np
import pyarrow.parquet as pq
from evaluate import digest,decode,feats,EXPECTED,REV
from unknown_count import train,predict,match_anchor,evaluate_queries,mix,NOISE_SHA

def domain_model(x,p):
    # Use fixed clean unlabeled clustering; within-session transforms of anchor
    # waveforms inherit cluster estimates, not reference IDs. No query data fit.
    mu=x.mean(0);sd=np.maximum(x.std(0),1e-7);z=(x-mu)/sd
    cent=[];rad=[]
    for label in np.unique(p):
        a=z[p==label];cent.append(a.mean(0))
        if len(a)<3:rad.append(0.)
        else:
            loo=(a.sum(0)-a)/(len(a)-1)
            rad.append(1.25*max(np.linalg.norm(a-loo,axis=1)))
    return mu,sd,(p.copy(),np.array(cent),np.array(rad))
def consensus(x,domains):
    # Same fixed radius/margin rules as baseline. No SNR oracle. A domain
    # rejects or votes for one group; conflicting accepted groups force abstention.
    choices={predict(x,mu,sd,m) for mu,sd,m in domains}
    choices.discard(-1)
    if len(choices)==1:return choices.pop()
    return -1
def main():
 p=argparse.ArgumentParser();p.add_argument('--parquet',required=True,type=pathlib.Path);p.add_argument('--noise',required=True,type=pathlib.Path);p.add_argument('--output',required=True,type=pathlib.Path);p.add_argument('--model',type=pathlib.Path);a=p.parse_args()
 gate=None
 if a.model:
    from overlap_gate import Overlap, MODEL_SHA
    gate=Overlap(a.model)
 assert digest(a.parquet)==EXPECTED and digest(a.noise)==NOISE_SHA
 noise=subprocess.check_output(['ffmpeg','-v','error','-nostdin','-i',str(a.noise),'-t','60','-ar','16000','-ac','1','-f','s16le','pipe:1'])
 bus=np.frombuffer(noise,dtype='<i2').astype(float)/32768;assert len(bus)==960000
 # Different time ranges of same public ambience for anchor augmentation
 # and query interference; source recording still shared, not independent noise domain.
 anchor_noise=bus[:320000];query_noise=bus[640000:960000]
 table=pq.read_table(a.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels);assert len(groups)==10 and len(labels)==457
 rng=np.random.default_rng(731);rng.shuffle(groups);sessions=[]
 for si in [0,1]:
    ss=np.random.default_rng(982+si);ns=np.random.default_rng(2040+si)
    anchors=[];noisy10=[];noisy0=[];queries=[];at=[];qt=[]
    for ix,lab in enumerate(groups[si*5:si*5+5]):
        chosen=ss.choice(np.flatnonzero(labels==lab),12,replace=False)
        for k,row in enumerate(chosen):
            raw=table.column('audio')[int(row)].as_py()['bytes'];x=decode(raw,1)
            # need full disjoint 20s segment availability for all utterances
            if len(x)>len(anchor_noise):raise ValueError('utterance longer than noise partition')
            if k<6:
                anchors.append(feats(x)[1]);at.append(ix)
                # One distinct chosen interference slice per anchor and SNR condition.
                for snr,out in [(10,noisy10),(0,noisy0)]:
                    offset=int(ns.integers(0,len(anchor_noise)-len(x)+1))
                    out.append(feats(mix(x,anchor_noise[offset:offset+len(x)],snr))[1])
                x.fill(0)
            else:queries.append(x);qt.append(ix)
    anchors=np.array(anchors);noisy10=np.array(noisy10);noisy0=np.array(noisy0);at=np.array(at);qt=np.array(qt)
    mu,sd,model,k,sil=train(anchors)
    mapping=match_anchor(at,model[0]) if model is not None else {}
    domains=[(mu,sd,model)]
    if model is not None:
        domains.extend([domain_model(noisy10,model[0]),domain_model(noisy0,model[0])])
    result={'estimated_k':k,'anchor_silhouette':sil,'conditions':{}}
    for name in ['clean','bus_10db','bus_0db','overlap_equal_power']:
        b=[];z=[];g=[];times=[];gt=[]
        for i,plain in enumerate(queries):
            if name=='clean':x=plain
            elif name.startswith('bus'):
                offset=int(ss.integers(0,len(query_noise)-len(plain)+1));x=mix(plain,query_noise[offset:offset+len(plain)],10 if name=='bus_10db' else 0)
            else:
                j=(i+6)%len(queries);assert qt[i]!=qt[j];x=mix(plain,queries[j],0)
            try:
                f=feats(x)[1];base=predict(f,mu,sd,model)
                t0=time.perf_counter_ns();new=consensus(f,domains);times.append((time.perf_counter_ns()-t0)/1e6)
            except ValueError:base=new=-1
            b.append(base);z.append(new)
            if gate is not None:
                t0=time.perf_counter_ns();flag=gate.query(x);gt.append((time.perf_counter_ns()-t0)/1e6);g.append(-1 if flag else new)
        if name=='overlap_equal_power':
            def score(v):
                na=int(sum(x!=-1 for x in v));return {'n':len(v),'unsafe_single_label':na,'abstained':len(v)-na}
        else:
            def score(v):return evaluate_queries(qt,np.array(v),mapping)
        result['conditions'][name]={'baseline':score(b),'noise_matched':score(z),'prediction_ms_median':float(np.median(times))}
        if gate is not None:
            result['conditions'][name].update(gated_noise_matched=score(g),gate_ms_median=float(np.median(gt)))
    sessions.append(result);print('session',si+1,'done',json.dumps(result),flush=True)
    for f in [anchors,noisy10,noisy0,at,qt]:f.fill(0)
    for m,s,d in domains:
        m.fill(0);s.fill(0)
        if d is not None:
            for t in d:t.fill(0)
    for x in queries:x.fill(0)
 result={}
 for name in sessions[0]['conditions']:
    r=[s['conditions'][name] for s in sessions];result[name]={}
    for cond in ['baseline','noise_matched']+(['gated_noise_matched'] if gate is not None else []):
        v={k:sum(s[cond][k] for s in r) for k in r[0][cond]}
        if 'accepted' in v:
            v.update(coverage=v['accepted']/v['n'],selective_accuracy=v['correct']/v['accepted'] if v['accepted'] else None,false_merge_rate=v['false_merge']/v['different_pairs'] if v['different_pairs'] else None,false_split_rate=v['false_split']/v['same_pairs'] if v['same_pairs'] else None)
        else:v['unsafe_rate']=v['unsafe_single_label']/v['n']
        result[name][cond]=v
    result[name]['prediction_ms_median_of_session_medians']=float(np.median([s['prediction_ms_median'] for s in r]))
    if gate is not None:result[name]['gate_ms_median_of_session_medians']=float(np.median([s['gate_ms_median'] for s in r]))
 out={'source_revision':REV,'source_sha256':EXPECTED,'noise_sha256':NOISE_SHA,'method':'Two mock sessions as previous. Anchor noise from first 0–20s of public CC0 bus preview, query interference from 40–60s; no shared time segments, same background recording so no independent environment. Clean anchors determine unknown K/pseudo labels without ground-truth; noisy anchor derivative domains at +10 and 0dB retain those estimates. Fixed within-domain radius/margin; any accepted domain votes, conflicting accepted groups abstain; no query SNR oracle, no tuning. Same heldout 60 utterances per condition. This is within-session group only, no person identity and no saved embeddings.','sessions':[{'estimated_k':s['estimated_k'],'anchor_silhouette':s['anchor_silhouette']} for s in sessions],'results':result}
 if gate is not None:out['gate']='Fixed previous MIT ONNX gate: '+MODEL_SHA+'; 250 ms consecutive two-active argmax, no tuning.'
 a.output.write_text(json.dumps(out,indent=2)+'\n');print(json.dumps(result,indent=2))
if __name__=='__main__':main()
