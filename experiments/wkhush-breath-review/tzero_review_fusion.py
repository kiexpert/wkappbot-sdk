"""Exploratory review-only supplement, never production syllable output."""
import argparse, hashlib, json, pathlib, concurrent.futures
import numpy as np
from heldout_whisper_stress import load_pcm, speed, add_breath, match
from tzero_candidate_probe import candidates, existing

def review(exe,x,strict=False):
    e=[v['ts_ms'] for v in existing(exe,x)];c=candidates(x,True);extra=[]
    for i,r in enumerate(c):
        if r['state']!='shape_evidence':continue
        t=r['candidate_ms'];decision=r['strong_ms']
        # Evidence may be observed at most 180ms later; do not use data after decision.
        recent=[v['candidate_ms'] for v in c[max(0,i-6):i+1] if v['candidate_ms']>=t-600]
        if len(recent)<(5 if strict else 4) or np.median(np.diff(recent))>(95 if strict else 120):continue
        # Reference overlap and current acceptance density; original events remain untouched.
        past=[v for v in e if t-500<=v<=decision]
        if any(abs(v-t)<=70 for v in past):continue
        if sum(t-500<=v<t for v in e)>1:continue
        if sum(t-500<=v['candidate_ms']<=t for v in c)<(5 if strict else 4):continue
        if extra and t-extra[-1]<(150 if strict else 120):continue
        extra.append(t)
    return sorted(e),extra,sorted(e+extra)

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,action='append',required=True);p.add_argument('--breath-dir',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=6);p.add_argument('--strict',action='store_true');a=p.parse_args()
    if hashlib.sha256(a.cli.read_bytes()).hexdigest()!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned CLI required')
    if a.output.exists():raise SystemExit('refuse overwrite')
    d=pathlib.Path(__file__).resolve().parent;bm=json.loads((d/'respiration-inputs.json').read_text());breath=[load_pcm(a.breath_dir/(pathlib.Path(r['path']).stem+'.pcm'),r['pcm_sha256']) for r in bm if r['airflow_type'] in ['pulmonic_ingressive','pulmonic_egressive','pulmonic_bidirectional']]
    sources=[]
    for path in a.manifest:
        m=json.loads(path.read_text());sources.extend((m['repo'],path.parent,r) for r in m['inputs'])
    def one(item):
        src,folder,r=item;x=load_pcm(folder/r['file'],r['pcm_sha256']);seed=int(r['pcm_sha256'][:16],16);b=breath[seed%len(breath)];ref=review(a.cli,x,a.strict);rows=[]
        for name,rate,db in [('clean1',1,None),('clean3',3,None),('breath0dB',1,0),('breath0dB@3',3,0)]:
            y=x if db is None else add_breath(x,b,db,seed);y=speed(y,rate);e,extra,u=ref if name=='clean1' else review(a.cli,y,a.strict)
            if any(t not in u for t in e):raise AssertionError('existing event dropped')
            rows.append(dict(source=src,mode=r['mode'],id=r.get('id',r['file']),speaker=r.get('speaker','single-source'),condition=name,ref=len(ref[0]),existing=len(e),added=len(extra),union=len(u),match_existing=match(ref[0],[v*rate for v in e]),match_union=match(ref[0],[v*rate for v in u])))
        return rows
    out=[]
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1,min(a.workers,8))) as ex:
        for i,r in enumerate(ex.map(one,sources),1):
            out.extend(r)
            if i%20==0 or i==len(sources):print('clips complete',i,'/',len(sources),flush=True)
    neg=[]
    for r in bm:
        x=load_pcm(a.breath_dir/(pathlib.Path(r['path']).stem+'.pcm'),r['pcm_sha256']);e,extra,u=review(a.cli,x,a.strict);neg.append(dict(path=r['path'],existing=len(e),added=len(extra),union=len(u)))
    for mode in ['normal','whisper']:
        for cond in ['clean1','clean3','breath0dB','breath0dB@3']:
            r=[x for x in out if (x['mode'],x['condition'])==(mode,cond)];ref=sum(x['ref'] for x in r);e=sum(x['existing'] for x in r);u=sum(x['union'] for x in r);old=sum(x['match_existing'] for x in r);new=sum(x['match_union'] for x in r);print(mode,cond,len(r),'counts',e,u,'F1',round(200*old/max(1,ref+e),2),round(200*new/max(1,ref+u),2),'matched',old,new,flush=True)
    print('actual breath negative events',sum(x['existing'] for x in neg),sum(x['union'] for x in neg),'extra',sum(x['added'] for x in neg));a.output.write_text(json.dumps(dict(rows=out,breath=neg),indent=2))
if __name__=='__main__':main()
