#!/usr/bin/env python3
"""Post-hoc no-label-forcing diagnostics on existing CC0 25 recordings. No network or writes to banks."""
import argparse,hashlib,json,pathlib,sqlite3,subprocess,sys
from collections import Counter
from statistics import median
P=pathlib.Path(__file__).resolve().parent
ROOT=P.parent
def sha(x):return hashlib.sha256(x).hexdigest()
def compact(result):
    out={k:v for k,v in result.items() if k not in ('results','query_details')}
    out['rank_medians_covered']={}
    out['rate_counts']={}
    for key in result['counts']:
        matches=[x for x in result['results'] if '/'.join([x['bank'],x['arm'],x['condition']])==key]
        r=[x['result'] for x in matches if x['result']['covered']]
        out['rank_medians_covered'][key]={'n':len(r),'coarse_true':median(x['coarse_true_rank'] for x in r),
            'exhaustive_true':median(x['exhaustive_true_rank'] for x in r),
            'distance_gap_in_arm_units':median(x['true_distance']-x['best_distance'] for x in r)}
        for rate in ('1','1.5','3'):
            rs=[x['result'] for x in matches if x['rate']==rate]
            if rs:
                out['rate_counts'][key+'/'+rate]={'n':len(rs),'covered':sum(x['covered'] for x in rs),
                    'coarse_included':sum(x.get('coarse_included',False) for x in rs),
                    'overflow40':sum(x['overflow40'] for x in rs),'overflow96':sum(x['overflow96'] for x in rs),
                    **{a:{k:sum(x[a][k] for x in rs) for k in ('top1','tied','top5')} for a in ('bounded40','bounded96','exhaustive')}}
    (P/'aggregate.json').write_text(json.dumps(out,ensure_ascii=False,indent=2,sort_keys=True)+'\n')
def main(pool):
    from contextlib import closing
    import numpy as np
    rank_dir=ROOT.parent/'rank15-expansion'
    sys.path.insert(0,str(rank_dir));import rank15_core as c
    sys.path.insert(0,str(ROOT));import band0_index as b
    from bench_band0_index import _load_tokens
    src=ROOT/'human-ko'
    inputs={'band0_index.py':ROOT/'band0_index.py','bench_band0_index.py':ROOT/'bench_band0_index.py',
            'main_pool.sqlite':pool,'human-ko/bank.bin':src/'bank.bin',
            'human-ko/human-observations.json':src/'human-observations.json',
            'human-ko/sources.json':src/'sources.json','rank15-expansion/rank15_core.py':rank_dir/'rank15_core.py'}
    expected={'band0_index.py':'8505527142f2e8d2e3546cc4ceff050e80c4b2e9b8e871f5b4c722c78b9556e2',
              'bench_band0_index.py':'3622a8ed3db1e368ddece804eeb1f07fad92015d6925c59b76e2c3ae9d258b18',
              'main_pool.sqlite':'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc',
              'human-ko/bank.bin':'ab14ad0673471860cfe3d8a05a308ab31f76e8392677b2038e47f69fd7c0a1ff',
              'human-ko/human-observations.json':'cf6044ca99b2f99f4a9a4d119fac50b829e51c2e70af6cc376cf6cdfb533a9fe',
              'human-ko/sources.json':'beaff531845f17e2cef1a3041d77c0f1820046461e3d78305e717772e54e1746',
              'rank15-expansion/rank15_core.py':'b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'}
    pins={k:sha(path.read_bytes()) for k,path in inputs.items()}
    if pins!=expected:raise ValueError('pinned input mismatch')
    def decode(path,chain):
        return subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(path),'-af',chain,'-ar','16000','-ac','1','-f','s16le','pipe:1'],timeout=15)
    def trim(raw):
        x=np.frombuffer(raw,dtype='<i2').astype(np.float64);hop=160
        rms=np.array([np.sqrt(np.mean(x[i:i+320]**2)) for i in range(0,len(x)-319,hop)])
        active=np.flatnonzero(rms>=rms.max()*0.1)
        if not len(active):raise ValueError('no active samples')
        lo=max(0,int(active[0])*hop-320);hi=min(len(x),int(active[-1])*hop+320+320)
        return raw[lo*2:hi*2],(lo,len(x)-hi)
    rates={'1':'anull','1.5':'atempo=1.5','3':'atempo=1.5,atempo=2'}
    originals={(r['pageid'],r['rate']):r for r in json.loads((src/'human-observations.json').read_text())}
    samples=[];waves={}
    for x in json.loads((src/'sources.json').read_text()):
        path=src/x['path']
        if sha(path.read_bytes())!=x['sha256']:raise ValueError('source mismatch')
        for rate,chain in rates.items():
            raw=decode(path,chain);old=originals[x['pageid'],rate]
            codes=c.sketch(raw)
            if sha(raw)!=old['pcm_sha256'] or codes!=old['codes']:raise ValueError('original replay mismatch')
            trimmed,removed=trim(raw);tc=c.sketch(trimmed)
            if not c.valid_sequence(tc):raise ValueError('trim invalid')
            if rate=='1' and x['label']=='강':waves[x['pageid']]=np.frombuffer(raw,dtype='<i2').astype(np.float64)
            samples.append(dict(pageid=x['pageid'],rate=rate,label=x['label'],source_sha=x['sha256'],pcm_sha=sha(raw),
                raw=codes,trim=tc,trim_samples=removed,raw_n=len(raw)//2,
                trim_pcm_sha=sha(trimmed),trim_rank_sha=sha(c.pack_codes(tc))))
    qsrc='lang=\'ko\' AND noise=\'clean\' AND length(label)=1 AND unicode(label) BETWEEN 44032 AND 55223'
    with closing(sqlite3.connect(pool.resolve().as_uri()+'?immutable=1&mode=ro',uri=True)) as db:
        official=_load_tokens(db,qsrc+" AND mode='normal' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        synth_whisper=_load_tokens(db,qsrc+" AND mode='whisper' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
        synth_fast=_load_tokens(db,qsrc+" AND mode='normal' AND speed='wpm200' AND origin='R8_F3SCALE'")
    apk=c.parse_can2((src/'bank.bin').read_bytes())
    banks={'official':list(official.items()),'apk':[(r['spelling'],r['codes']) for r in apk]}
    rank=np.array(b.DROP7_RANKPACK,dtype=np.uint32);pop=np.array(b._POPCOUNT,dtype=np.uint8)
    def frame(q,r,drop):
        x=q^r
        if drop:
            x=(x|(x>>1)|(x>>2)|(x>>3))&0x1111111
            return sum(((x>>i)&1) for i in range(0,28,4)).astype(np.int32)
        return pop[x].astype(np.int32)
    def make_bank(obs,drop):
        labels=sorted({a for a,_ in obs});idx={a:i for i,a in enumerate(labels)}
        li=np.array([idx[a] for a,_ in obs],dtype=np.int32)
        r8=np.array([b.sampled(x,8) for a,x in obs],dtype=np.uint32)
        r24=np.array([b.sampled(x,24) for a,x in obs],dtype=np.uint32)
        return labels,li,rank[r8] if drop else r8,rank[r24] if drop else r24
    def vector(q,bank,drop):
        labels,li,r8,r24=bank
        a8=np.array(b.sampled(q,8),dtype=np.uint32);a24=np.array(b.sampled(q,24),dtype=np.uint32)
        if drop:a8=rank[a8];a24=rank[a24]
        coarse=np.full(len(labels),30000,dtype=np.int32)
        np.minimum.at(coarse,li,frame(a8,r8,drop).sum(axis=1))
        prev=np.full((len(li),25),30000,dtype=np.int32);prev[:,0]=0
        for i in range(1,25):
            cur=np.full_like(prev,30000)
            for j in range(max(1,i-4),min(24,i+4)+1):
                d=frame(a24[i-1],r24[:,j-1],drop)
                cur[:,j]=2*d if i==j==1 else np.minimum(np.minimum(prev[:,j-1]+2*d,prev[:,j]+d),cur[:,j-1]+d)
            prev=cur
        fine=np.full(len(labels),30000,dtype=np.int32);np.minimum.at(fine,li,prev[:,24])
        return coarse,fine
    def summary(coarse,fine,labels,answer,allowed=None):
        if allowed is None:allowed=np.arange(len(labels))
        selected=allowed[coarse[allowed]<=sorted(coarse[allowed])[min(23,len(allowed)-1)]]
        def ranking(inds):
            ords=sorted(inds,key=lambda i:(fine[i],labels[i]))
            return dict(top1=labels[ords[0]]==answer,tied=any(labels[i]==answer and fine[i]==fine[ords[0]] for i in ords),
                top5=any(labels[i]==answer and fine[i]<=fine[ords[min(4,len(ords)-1)]] for i in ords))
        r={'covered':answer in labels,'shortlist_n':len(selected),'overflow40':len(selected)>40,'overflow96':len(selected)>96}
        if answer in labels:
            ai=labels.index(answer)
            r.update(coarse_included=bool(ai in selected),coarse_true_rank=1+int(np.sum(coarse[allowed]<coarse[ai])),
                     exhaustive_true_rank=1+int(np.sum(fine[allowed]<fine[ai])),true_distance=int(fine[ai]),best_distance=int(np.min(fine[allowed])))
        for name,ind in [('exhaustive',allowed),('bounded40',selected),('bounded96',selected)]:
            r[name]={'top1':False,'tied':False,'top5':False} if name!='exhaustive' and len(selected)>int(name[7:]) else ranking(ind)
        return r
    out=[];checks=0
    for bankname,obs in banks.items():
      for drop in (False,True):
        arm='B2' if drop else 'full8';bank=make_bank(obs,drop);labels=bank[0]
        fixed=b.Rank15Band0Search(obs)
        restrict=np.array([i for i,l in enumerate(labels) if l in {x['label'] for x in samples}])
        for x in samples:
          for cond in ('raw','trim'):
            q=x[cond];co,fi=vector(q,bank,drop)
            y=summary(co,fi,labels,x['label'])
            if cond=='raw':
                actual=fixed.query(q,drop_band0=drop);a=y['bounded40']
                actual_simple=dict(top1=bool(actual['candidates'] and actual['candidates'][0]['label']==x['label']),tied=x['label'] in actual.get('top1_labels',[]),top5=x['label'] in [z['label'] for z in actual['candidates']])
                if actual_simple!=a or (actual['status']=='SHORTLIST_OVERFLOW')!=y['overflow40']:raise ValueError('exact bounded parity failure')
                checks+=1
            small=summary(co,fi,labels,x['label'],restrict) if x['label'] in labels else None
            out.append(dict(pageid=x['pageid'],rate=x['rate'],label=x['label'],bank=bankname,arm=arm,condition=cond,result=y,restricted_known_labels=small))
        if bankname=='official':
          for condition,source in [('synthetic_whisper',synth_whisper),('synthetic_fast',synth_fast)]:
            for answer in sorted({x['label'] for x in samples}&set(official)&set(source)):
                co,fi=vector(source[answer],bank,drop);out.append(dict(pageid=None,rate=None,label=answer,bank=bankname,arm=arm,condition=condition,result=summary(co,fi,labels,answer)))
    # Two same spelling recordings are two PCM files, but same contributor; check near duplicate via bounded lag.
    w=list(waves.values());cc=[]
    for lag in range(-160,161):
      a=w[0][max(0,lag):min(len(w[0]),len(w[1])+lag)];v=w[1][max(0,-lag):min(len(w[1]),len(w[0])-lag)]
      if len(a):cc.append((float(np.dot(a,v)/(np.linalg.norm(a)*np.linalg.norm(v))),lag))
    repeated=[(x,y) for x in samples if x['label']=='강' for y in samples if y['label']=='강' and y['rate']=='1' and y['pageid']!=x['pageid']]
    repeat=[]
    for x,y in repeated:
      refs=[(z['pageid'],z['raw']) for z in samples if z['rate']=='1' and z['pageid']!=x['pageid']]
      for drop in (False,True):
        z=b.Rank15Band0Search(refs).query(x['raw'],drop_band0=drop)
        repeat.append(dict(query=x['pageid'],rate=x['rate'],target=y['pageid'],arm='B2' if drop else 'full8',matching_recording_top1=y['pageid'] in z.get('top1_labels',[]),matching_recording_top5=y['pageid'] in [i['label'] for i in z['candidates']]))
    def aggregate(g):
      rr=[x['result'] for x in g]
      return dict(n=len(rr),covered=sum(x['covered'] for x in rr),coarse_included=sum(x.get('coarse_included',False) for x in rr),
        overflow40=sum(x['overflow40'] for x in rr),overflow96=sum(x['overflow96'] for x in rr),
        **{a:{k:sum(x[a][k] for x in rr) for k in ('top1','tied','top5')} for a in ('bounded40','bounded96','exhaustive')},
        restricted_exhaustive_top1=sum(bool((x.get('restricted_known_labels') or {}).get('exhaustive',{}).get('top1')) for x in g),
        restricted_exhaustive_top5=sum(bool((x.get('restricted_known_labels') or {}).get('exhaustive',{}).get('top5')) for x in g))
    ag={}
    for x in out:
      key='/'.join([x['bank'],x['arm'],x['condition']]);ag.setdefault(key,[]).append(x)
    result=dict(scope='post-hoc actual CC0 source-label diagnostic, not independently adjudicated nor human whisper, no tuning or promotion',
       pins=pins,raw_replay=len(samples),bounded_exact_parity=checks,trimmed_nonzero=sum(sum(x['trim_samples'])>0 for x in samples),
       removed_sample_median=float(np.median([sum(x['trim_samples']) for x in samples])),
       counts={k:aggregate(v) for k,v in ag.items()},repeat_same_label_same_contributor=dict(max_corr_and_lag=max(cc),rows=repeat),
       query_details=[{k:v for k,v in x.items() if k not in ('raw','trim')} for x in samples],results=out,
       production=False,verified_hits=0,autoaccept=False)
    (P/'diagnostic.json').write_text(json.dumps(result,ensure_ascii=False,indent=2,sort_keys=True)+'\n')
    compact(result)
    print(json.dumps({k:v for k,v in result.items() if k not in ('results','query_details')},ensure_ascii=False))
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--pool',type=pathlib.Path)
    args=p.parse_args()
    if args.pool:main(args.pool)
    else:p.print_help()
