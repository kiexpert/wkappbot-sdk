"""Frozen multi-source whisper stress: event timing only, not CER/true boundaries."""
import argparse, collections, concurrent.futures, hashlib, json, pathlib, subprocess
import numpy as np
from tzero_candidate_probe import candidates, existing

def load_pcm(path,expected):
    raw=path.read_bytes()
    if hashlib.sha256(raw).hexdigest()!=expected:raise SystemExit('hash mismatch '+str(path))
    return np.frombuffer(raw,dtype='<i2').astype(float)/32768.

def speed(x,rate):
    if rate==1:return x
    raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes();flt='atempo=1.5' if rate==1.5 else 'atempo=1.5,atempo=2'
    p=subprocess.run(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,capture_output=True,check=True,timeout=30)
    return np.frombuffer(p.stdout,dtype='<i2').astype(float)/32768.

def add_breath(x,b,snr,key):
    # Cycled actual nonlexical breath with seam taper. RMS SNR over full clip, not active-speech SNR.
    b=b.copy();k=min(160,len(b)//3);r=np.linspace(0,1,k);b[:k]*=r;b[-k:]*=r[::-1]
    offset=key%len(b);n=np.resize(np.r_[b[offset:],b[:offset]],len(x));n*=np.sqrt(np.mean(x*x))/max(1e-12,np.sqrt(np.mean(n*n)))*10**(-snr/20)
    y=x+n;peak=np.max(abs(y));return y/max(1.,peak/.99)

def match(a,b,tol=75.):
    # Fixed sorted one-to-one greedy matching, not phonetic truth.
    i=j=n=0
    while i<len(a) and j<len(b):
        d=a[i]-b[j]
        if abs(d)<=tol:n+=1;i+=1;j+=1
        elif d<0:i+=1
        else:j+=1
    return n

def analyze(exe,x):
    es=existing(exe,x);cs=candidates(x,True)
    ts=[e['ts_ms'] for e in es];strong=[e['candidate_ms'] for e in cs if e['state']=='shape_evidence'];raw=[e['candidate_ms'] for e in cs]
    delay=[e['strong_ms']-e['candidate_ms'] for e in cs if e['strong_ms'] is not None]
    return ts,raw,strong,delay

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,action='append',required=True);p.add_argument('--breath-dir',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);p.add_argument('--workers',type=int,default=4);a=p.parse_args()
    if hashlib.sha256(a.cli.read_bytes()).hexdigest()!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned CLI required')
    if a.output.exists():raise SystemExit('refuse overwrite')
    d=pathlib.Path(__file__).resolve().parent;bm=json.loads((d/'respiration-inputs.json').read_text());breath=[load_pcm(a.breath_dir/(pathlib.Path(r['path']).stem+'.pcm'),r['pcm_sha256']) for r in bm if r['airflow_type'] in ['pulmonic_ingressive','pulmonic_egressive','pulmonic_bidirectional']]
    sources=[]
    for path in a.manifest:
        m=json.loads(path.read_text());sources.extend((m['repo'],path.parent,r) for r in m['inputs'])
    def one(item):
        src,folder,r=item;x=load_pcm(folder/r['file'],r['pcm_sha256']);seed=int(r['pcm_sha256'][:16],16);b=breath[seed%len(breath)]
        ref=analyze(a.cli,x);rows=[]
        conditions=[('clean1',1,None,None),('clean1.5',1.5,None,None),('clean3',3,None,None),('quiet12',1,-12,None),('breath10dB',1,None,10),('breath0dB',1,None,0),('breath0dB@3',3,None,0)]
        for name,rate,gain,snr in conditions:
            y=x
            if gain is not None:y=x*10**(gain/20)
            if snr is not None:y=add_breath(x,b,snr,seed)
            y=speed(y,rate);v=ref if name=='clean1' else analyze(a.cli,y)
            row={'source':src,'id':r.get('id',r['file']),'speaker':r.get('speaker','single-source'),'mode':r['mode'],'condition':name,'n_samples':len(y),'duration':len(y)/16000,'source_duration':len(x)/16000,'word_count':r.get('word_count'),'delay_count':len(v[3]),'delay_p95_ms':float(np.percentile(v[3],95)) if v[3] else None}
            for i,key in enumerate(['existing','raw','shape']):
                row[key+'_ref']=len(ref[i]);row[key+'_count']=len(v[i]);row[key+'_match']=match(ref[i],[t*rate for t in v[i]])
            for i,key in enumerate(['existing','raw','shape']):row[key+'_common_ref_match']=match(ref[0],[t*rate for t in v[i]])
            row['unknown_count']=len(v[1])-len(v[2]);rows.append(row)
        return rows
    out=[]
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1,min(a.workers,8))) as ex:
        for i,r in enumerate(ex.map(one,sources),1):
            out.extend(r)
            if i%10==0 or i==len(sources):print('clips complete',i,'/',len(sources),flush=True)
    for src,mode in sorted({(r['source'],r['mode']) for r in out}):
        for cond in ['clean1','clean1.5','clean3','quiet12','breath10dB','breath0dB','breath0dB@3']:
            rows=[r for r in out if (r['source'],r['mode'],r['condition'])==(src,mode,cond)];counts=[]
            for key in ['existing','raw','shape']:
                rr=sum(r[key+'_ref'] for r in rows);nn=sum(r[key+'_count'] for r in rows);mm=sum(r[key+'_match'] for r in rows);counts.append((key,nn,round(200*mm/max(1,rr+nn),2)))
            print(src,mode,cond,len(rows),counts,'unknown',sum(r['unknown_count'] for r in rows),flush=True)
    a.output.write_text(json.dumps(out,indent=2))
if __name__=='__main__':main()
