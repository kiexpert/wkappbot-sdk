"""Five public, isolated real Korean labels against fixed synthetic candidates.
No holdout adaptation. Scores measure retrieval only, not ASR.
"""
import argparse, base64, hashlib, json, pathlib, statistics, tempfile
import numpy as np
from build_fast import features, transcode, wav
from normal_tts import inspect

def hash_file(p):return hashlib.sha256(p.read_bytes()).hexdigest()

def vector(p):
    sr,x=wav(p); assert sr==16000
    f,_=features(x)
    f=np.array(json.loads(f),dtype=float)[:,1:]  # discard energy coefficient
    # Uniform resampling of full, outer-silence-trimmed token to 24 positions.
    q=np.linspace(0,len(f)-1,24); z=np.arange(len(f))
    return np.stack([np.interp(q,z,col) for col in f.T],axis=1)

def token(p):
    _,s,_=inspect(p)
    return base64.urlsafe_b64decode(s+'='*((4-len(s)%4)%4))

def edit(a,b):
    row=range(len(b)+1)
    for i,x in enumerate(a,1):
        new=[i]
        for j,y in enumerate(b,1):new.append(min(row[j]+1,new[-1]+1,row[j-1]+(x!=y)))
        row=new
    return row[-1]/max(len(a),len(b),1)

def rank(labels, scores, expected):
    order=sorted(range(len(labels)),key=lambda i:(scores[i],labels[i]))
    if expected not in labels:
        return {'oov':True,'top5':[labels[i] for i in order[:5]]}
    score=scores[labels.index(expected)]
    lo=1+sum(s<score-1e-10 for s in scores)
    hi=sum(s<=score+1e-10 for s in scores)
    return {'rank_interval':[lo,hi],'ties':hi-lo+1,
            'top1_guaranteed':hi<=1,'top5_guaranteed':hi<=5,
            'top1_possible':lo<=1,'top5_possible':lo<=5,
            'top5':[labels[i] for i in order[:5]]}

def evaluate(ref_dir, mode, manifest):
    rows=[json.loads(l) for l in (ref_dir/('normal.jsonl' if mode=='normal' else 'fast.jsonl')).read_text().splitlines()]
    labels=[r['text'] for r in rows]
    paths=[ref_dir/r['wav'] for r in rows]
    assert len(labels)==399 and len(set(labels))==399
    assert all(r['provenance']=='SYNTHETIC_ONLY' for r in rows)
    assert all(hash_file(p)==r['wav_sha256'] for r,p in zip(rows,paths))
    ref=np.array([vector(p) for p in paths]); ts=[token(p) for p in paths]
    # Only reference distribution determines normalization, fixed before seeing any holdout.
    mu=ref.mean(axis=(0,1)); scale=np.maximum(ref.std(axis=(0,1)),1e-5)
    ref=(ref-mu)/scale
    results=[]
    with tempfile.TemporaryDirectory() as td:
        for row in json.loads(manifest.read_text()):
            src=manifest.parent/row['file']; p=pathlib.Path(td)/'query.wav'
            transcode(src,p,1.0 if mode=='normal' else 1.5)
            v=(vector(p)-mu)/scale; t=token(p)
            mf=np.mean((ref-v)**2,axis=(1,2)); coarse=[edit(t,s) for s in ts]
            results.append({'label':row['text'],'source':row['source_url'],'source_sha256':hash_file(src),
                            'query_sha256':hash_file(p),'mfcc':rank(labels,mf.tolist(),row['text']),
                            'coarse':rank(labels,coarse,row['text']),
                            'coarse_exact_match_count':sum(s==t for s in ts)})
    summary={}
    for method in ('mfcc','coarse'):
        known=[r[method] for r in results if not r[method].get('oov',False)]
        summary[method]={'in_vocab':len(known),'oov':len(results)-len(known),
            **{k:sum(r[k] for r in known) for k in ('top1_guaranteed','top5_guaranteed','top1_possible','top5_possible')},
            'median_ties':statistics.median(r['ties'] for r in known)}
    return {'references':len(labels),'mode':mode,'reference_distinct_coarse_tokens':len(set(ts)),'summary':summary,'queries':results}

def main():
    p=argparse.ArgumentParser();p.add_argument('--normal',type=pathlib.Path,required=True);p.add_argument('--fast',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
    report={'method':'fixed 24-position time-normalized MFCC c1..12, reference-only scaling, mean squared distance; coarse byte-token normalized Levenshtein; tie rank intervals; no holdout training or tuning',
            'normal':evaluate(a.normal,'normal',a.manifest),
            'fast':evaluate(a.fast,'fast1.5_pitch_preserved',a.manifest)}
    a.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps({k:v['summary'] for k,v in report.items() if k!='method'},ensure_ascii=False))
if __name__=='__main__':main()
