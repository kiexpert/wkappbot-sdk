"""Anonymous within-session A/B/A continuity, disjoint public source holdout.
No persistent IDs or features, no waveform deletion/recognition commit.
"""
import argparse,hashlib,importlib.util,json,sys,time
from pathlib import Path
import numpy as np

def temporal(inputs,domain,kind):
    mu,sd,model=domain;p,cent,rad=model;groups=np.unique(p)
    previous=-1;previous_feature=None;previous_end=None;out=[]
    pending=-1
    for f,start,end in inputs:
        if previous_end is None or start-previous_end>4800:
            previous=-1;previous_feature=None;pending=-1
        if f is None:
            out.append(-1);previous=-1;pending=-1;previous_feature=None;previous_end=end;continue
        z=(f-mu)/sd;dist=np.linalg.norm(cent-z,axis=1);i,j=np.argsort(dist)[:2];candidate=int(groups[i])
        within=rad[i]>0 and dist[i]<=rad[i]
        direct=candidate if within and dist[i]<=.75*dist[j] else -1
        if kind=='direct':label=direct
        else:
            # No propagation through gap or arbitrary missing feature. Only same nearest group
            # within calibrated reference radius may receive a fixed adjacent-continuity relaxation.
            adjacent=previous_feature is not None and np.sqrt(np.mean((z-previous_feature)**2))<=.75
            relaxed=(kind=='continuity' and previous==candidate and within and adjacent and dist[i]<=.90*dist[j])
            proposed=direct if direct!=-1 else candidate if relaxed else -1
            if proposed==-1:label=-1;pending=-1
            elif proposed==previous:label=proposed;pending=-1
            elif proposed==pending:label=proposed;pending=-1
            else:label=-1;pending=proposed
        out.append(label)
        previous=label;previous_feature=z if label!=-1 else None;previous_end=end
    return np.array(out)
def score(pred,truth,target,mapping):
    accepted=pred!=-1;a=truth==0;b=truth==1
    keep=(pred==target) if target!=-1 else np.zeros(len(pred),bool)
    v=pred[accepted];t=truth[accepted]
    if len(v)>1:
        i,j=np.triu_indices(len(v),1);same=t[i]==t[j];eq=v[i]==v[j]
        same_n=int(same.sum());diff_n=int((~same).sum());mer=int((~same&eq).sum());spl=int((same&~eq).sum())
    else:same_n=diff_n=mer=spl=0
    return dict(total=len(pred),accepted=int(accepted.sum()),target_cells=int(a.sum()),intruder_cells=int(b.sum()),target_retained=int((a&keep).sum()),intruder_kept=int((b&keep).sum()),
        target_abstained=int((a&~accepted).sum()),intruder_abstained=int((b&~accepted).sum()),target_other=int((a&accepted&~keep).sum()),intruder_other=int((b&accepted&~keep).sum()),
        same_pairs=same_n,different_pairs=diff_n,false_merge=mer,false_split=spl,correct_group=int(sum(mapping.get(int(v),-999)==int(q) for v,q in zip(pred,truth) if v!=-1)))
def main():
 import pyarrow.parquet as pq
 p=argparse.ArgumentParser();p.add_argument('--study',type=Path,required=True);p.add_argument('--parquet',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
 # Exact locally reviewed source modules; execute verified bytes without arbitrary sys.path injection.
 pins={'evaluate': '70be2916b9944700612b563bee80985e0e5c1a5245727e8e0461fd8f01a911cb', 'unknown_count': '38535c600855d4eef7a9a76320e72c21fc68a78c29a3190228741371ff372f63', 'noise_matched': 'eb10dadab92665baf5f672240fe430b7c9b4ce8d0e69927519e52866e4b28444', 'speaker_switch': '397b11249c18b69a4b73176e993894380e4190e3d9d10e48da2e8e4b8b389cc7'}
 for name,digest in pins.items():
    source=(a.study/(name+'.py')).resolve();data=source.read_bytes()
    if hashlib.sha256(data).hexdigest()!=digest or name in sys.modules:raise ValueError('unapproved study dependency')
    spec=importlib.util.spec_from_file_location(name,source);mod=importlib.util.module_from_spec(spec);sys.modules[name]=mod;exec(compile(data,str(source),'exec'),mod.__dict__)
 from evaluate import decode,digest,EXPECTED,REV,feats
 from unknown_count import train,match_anchor
 from speaker_switch import short_feature,short_anchors,center
 from noise_matched import domain_model
 assert digest(a.parquet)==EXPECTED
 table=pq.read_table(a.parquet,columns=['speaker_id','audio']);labels=np.asarray(table.column('speaker_id').to_pylist());groups=np.unique(labels)
 rng=np.random.default_rng(731);rng.shuffle(groups);out={};sessions=[];unsupported=0;timings=[]
 # Exclude all 12 rows/person used by existing study; deterministic fresh 5 anchors + 5 heldout.
 for si in (0,1):
    prev=np.random.default_rng(982+si);fresh=np.random.default_rng(47020+si)
    anchors=[];anchor_labels=[];queries=[];query_labels=[];chosen_previous=[];chosen_new=[]
    for ix,lab in enumerate(groups[si*5:si*5+5]):
        allrows=np.flatnonzero(labels==lab);used=prev.choice(allrows,12,replace=False);rest=np.setdiff1d(allrows,used)
        chosen=fresh.choice(rest,10,replace=False);assert not set(chosen)&set(used)
        chosen_previous.extend(used.tolist());chosen_new.extend(chosen.tolist())
        for k,row in enumerate(chosen):
            x=decode(table.column('audio')[int(row)].as_py()['bytes'],1)
            if k<5:anchors.append(x);anchor_labels.append(ix)
            else:queries.append(x);query_labels.append(ix)
    assert not set(chosen_previous)&set(chosen_new)
    at=np.array(anchor_labels);qt=np.array(query_labels);f=np.array([feats(x)[1] for x in anchors])
    mu,sd,m,k,sil=train(f)
    if m is None:raise ValueError('no stable anonymous session clustering')
    mapping=match_anchor(at,m[0]);inverse={v:k for k,v in mapping.items()}
    domain=short_anchors(anchors,m[0],12800);sessions.append({'estimated_K':k,'anchors':len(anchors),'heldout':len(queries),'excluded_prior':len(chosen_previous)})
    for i,x in enumerate(queries):
        j=(i+5)%len(queries); assert qt[i]!=qt[j]
        if len(x)<51200 or len(queries[j])<25600:unsupported+=1;continue
        # A two adjacent windows, B two, A two from same original 3.2s crop.
        xa=center(x,51200);xb=center(queries[j],25600);parts=[xa[:12800],xa[12800:25600],xb[:12800],xb[12800:],xa[25600:38400],xa[38400:]]
        truth=np.array([0,0,1,1,0,0]);actual_labels=[int(qt[i]) if q==0 else int(qt[j]) for q in truth]
        target=inverse.get(int(qt[i]),-1)
        for gap in (0,6400): # 0 or 400ms between turns, metadata only; do not add generated samples.
            inputs=[];clock=0
            for idx,part in enumerate(parts):
                if idx in (2,4):clock+=gap
                try:t=time.perf_counter_ns();vf=short_feature(part);timings.append((time.perf_counter_ns()-t)/1e6)
                except ValueError:vf=None
                inputs.append((vf,clock,clock+len(part)));clock+=len(part)
            key=f'gap_{gap/16:g}ms';res=out.setdefault(key,{m:[] for m in ('direct','hysteresis','continuity')})
            for kind in res:
                pred=temporal(inputs,domain,kind);q=score(pred,truth,target,mapping)
                q['correct_group']=sum(mapping.get(int(v),-999)==lab for v,lab in zip(pred,actual_labels) if v!=-1)
                # A return retention after B separately; error boundary positions reported only aggregate.
                q['A_return_retained']=int(np.sum(pred[4:]==target)) if target!=-1 else 0;q['A_return_cells']=2
                res[kind].append(q)
    # Clear ephemeral arrays; do not write features, speaker IDs, row indexes, or cluster assignments.
    for x in anchors+queries:x.fill(0)
    for x in (f,at,qt,mu,sd,*m):x.fill(0)
    for x in (domain[0],domain[1],*domain[2]):x.fill(0)
    print('session done',si+1,'estimated groups',k,flush=True)
 result={}
 for key,methods in out.items():
    result[key]={kind:{'turns':len(rows),**{q:sum(r[q] for r in rows) for q in rows[0]}} for kind,rows in methods.items()}
 report={'method':'Pinned public Zeroth Korean CC BY4.0, previous 12/person excluded. New 5 anchor+5 independent query rows/person, two anonymous sessions. Unknown K anchor clustering, duration-matched 0.8s anchor crops. A two windows, B two, A two; no overlap or generated audio. Gap metadata0/400ms; reset after >300ms. Direct radius+0.75 margin vs two-vote hysteresis vs fixed continuity: same nearest previous accepted only, within radius, adjacent RMS standardized feature delta<=0.75, relaxed margin0.90; otherwise same hysteresis. No propagation through unknown/gap. Target scoring condition mapped from anchor ground truth only, not prediction input; no persistent identity, raw audio or hard deletion.', 'source_revision':REV,'source_sha256':EXPECTED,'sessions':sessions,'unsupported_turns':unsupported,'feature_ms_median':float(np.median(timings)),'results':result}
 a.output.write_text(json.dumps(report,indent=2)+'\n')
 print(json.dumps(result,indent=2))
if __name__=='__main__':main()
