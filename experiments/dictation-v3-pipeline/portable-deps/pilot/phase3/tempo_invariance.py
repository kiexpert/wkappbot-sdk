"""Paired tempo derivation retrieval, not independent-speaker or ASR evidence."""
import argparse, concurrent.futures, json, pathlib, statistics, tempfile
import numpy as np
from evaluate_holdout import vector,token,edit,rank,hash_file
from build_fast import features,transcode,wav

def landmark(p):
    # Time-insensitive quantiles of MFCC c1...c12 (no energy) plus
    # ordered thirds' medians retain gross temporal progression.
    _,x=wav(p); feats,_=features(x)
    f=np.array(json.loads(feats))[:,1:]
    quant=np.quantile(f,[.1,.25,.5,.75,.9],axis=0)
    chunks=np.array_split(f,3)
    return np.concatenate([quant,np.stack([np.median(c,axis=0) for c in chunks])],axis=0)
def rep(p): return vector(p),landmark(p),token(p)
def compare(labels,refs,query):
    r1=np.array([r[0] for r in refs]);r2=np.array([r[1] for r in refs])
    stats=[(r.mean(axis=(0,1)),np.maximum(r.std(axis=(0,1)),1e-5)) for r in [r1,r2]]
    ref=[(r-m)/s for r,(m,s) in zip([r1,r2],stats)]
    rt=[r[2] for r in refs]
    result=[]
    for label, q in query:
        scores=[np.mean((r-(v-m)/s)**2,axis=(1,2)).tolist() for v,r,(m,s) in zip(q[:2],ref,stats)]
        scores.append([edit(q[2],x) for x in rt])
        result.append(dict(label=label,**{k:rank(labels,x,label) for k,x in zip(('mfcc24','spectral_landmark','coarse'),scores)}))
    summary={}
    for method in ('mfcc24','spectral_landmark','coarse'):
        rows=[r[method] for r in result]
        summary[method]={'n':len(rows),**{k:sum(r[k] for r in rows) for k in ('top1_guaranteed','top5_guaranteed','top1_possible','top5_possible')},'median_correct_tie_width':statistics.median(r['ties'] for r in rows)}
    return {'summary':summary,'pairs':result}
def make_slow(items,td):
    def one(x):
        label,p=x; out=td/f'{ord(label)}.wav';transcode(p,out,.75);return label,out
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:return list(ex.map(one,items))
def load(d,mode):
    rows=[json.loads(x) for x in (d/(mode+'.jsonl')).read_text().splitlines()]
    data=[]
    for r in rows:
        p=d/r['wav']; assert r['wav_sha256']==hash_file(p); data.append((r['text'],p))
    return data
def main():
    p=argparse.ArgumentParser();p.add_argument('--normal',type=pathlib.Path,required=True);p.add_argument('--fast',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
    normal=load(a.normal,'normal');fast=load(a.fast,'fast')
    labels=[k for k,_ in fast];assert len(labels)==399 and set(labels)==set(k for k,_ in normal)
    refs=[rep(p) for _,p in fast]
    out={'method':'24-position time-normalized MFCC c1..12, spectral landmark quantile and ordered-third median MFCC, coarse byte-token normalized Levenshtein. Reference-only scale; no tuning, tie-aware ranks; same-source derivative retrieval only.'}
    out['synthetic_fast_to_normal']=compare(labels,refs,[(l,rep(p)) for l,p in normal]);print('normal',out['synthetic_fast_to_normal']['summary'],flush=True)
    with tempfile.TemporaryDirectory() as td:
        slow=make_slow(normal,pathlib.Path(td))
        out['synthetic_fast_to_slow']=compare(labels,refs,[(l,rep(p)) for l,p in slow]);print('slow',out['synthetic_fast_to_slow']['summary'],flush=True)
        out['slow_derived_hashes']={l:hash_file(p) for l,p in slow}
    with tempfile.TemporaryDirectory() as td:
        root=pathlib.Path(td); h=[]
        for row in json.loads(a.manifest.read_text()):
            l=row['text']; src=a.manifest.parent/row['file']; paths=[]
            for speed,suffix in [(1,'normal'),(1.5,'fast'),(.75,'slow')]:
                p=root/f'{ord(l)}-{suffix}.wav';transcode(src,p,speed);paths.append(p)
            h.append((l,*paths))
        refs=[rep(f) for _,n,f,s in h]; labels=[l for l,*_ in h]
        out['human_fast_to_normal']=compare(labels,refs,[(l,rep(n)) for l,n,f,s in h])
        out['human_fast_to_slow']=compare(labels,refs,[(l,rep(s)) for l,n,f,s in h])
        out['human_pair_hashes']={l:[hash_file(p) for p in (n,f,s)] for l,n,f,s in h}
        print('human',out['human_fast_to_normal']['summary'],out['human_fast_to_slow']['summary'],flush=True)
    a.output.write_text(json.dumps(out,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':main()
