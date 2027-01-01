"""Copyright-free archival karaoke acoustic benchmark; no transcribed content or audio output."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python karaoke_stress.py --cli PATH --input DIR --out FILE")
    raise SystemExit(0)
import argparse, hashlib, json, pathlib, subprocess, time, collections, sys
import numpy as np
def sha(b): return hashlib.sha256(b).hexdigest()
def ff(b,args):
    return subprocess.run(['ffmpeg','-v','error',*args],input=b,capture_output=True,check=True,timeout=60).stdout
def pcm(x): return np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes()
def speed(x,r):
    if r==1: return x
    filt='atempo=1.5' if r==1.5 else 'atempo=1.5,atempo=2'
    return np.frombuffer(ff(pcm(x),['-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',filt,'-f','s16le','pipe:1']),'<i2').astype(float)/32768
def mix(x,b,db):
    # An independent piano recording is tiled with 10ms seam ramps. Whole-file RMS SNR.
    b=b.copy(); ramp=np.linspace(0,1,160); b[:160]*=ramp;b[-160:]*=ramp[::-1]
    b=np.resize(b,len(x));b*=np.sqrt(np.mean(x*x))/max(1e-12,np.sqrt(np.mean(b*b)))*10**(-db/20)
    y=x+b;return y/max(1,np.max(np.abs(y))/.99)
def match(a,b,tol=75):
    i=j=n=0
    while i<len(a) and j<len(b):
        d=a[i]-b[j]
        if abs(d)<=tol:i+=1;j+=1;n+=1
        elif d<0:i+=1
        else:j+=1
    return n
def run(exe,x,adaptive):
    args=[str(exe),'--shorthand','--jsonl','--fingerprints','--phase0','--stdin','--fast']
    if adaptive:args+=['--tempo-adapt']
    raw=pcm(x);t=time.perf_counter();r=subprocess.run(args,input=raw,capture_output=True,check=True,timeout=30);dt=time.perf_counter()-t
    e=[json.loads(l) for l in r.stdout.splitlines()]
    active=[v for v in e if v.get('kind')=='syllable' and v.get('status')=='active']
    times=sorted(v['ts_ms'] for v in active)
    lexical=[v for v in e if any(isinstance(v.get(k),str) and v[k].strip() for k in ['text','word','transcript','label','decoded_text'])]
    assert sum(v.get('status')=='ended' for v in e)==1
    assert all(v['seq']==i for i,v in enumerate(e))
    assert all(a['ts_ms']<=b['ts_ms'] for a,b in zip(e,e[1:]))
    return dict(input_sha256=sha(raw),output_sha256=sha(r.stdout),seconds=len(x)/16000,wall_s=dt,active=len(active),lexical_rows=len(lexical),keys=sorted({k for v in e for k in v}),kinds=dict(collections.Counter(v.get('kind') for v in e)),times=times)
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--input',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
    digest=sha(a.cli.read_bytes())
    if digest!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned binary required')
    if a.out.exists():raise SystemExit('refuse overwrite')
    m=json.loads((a.input/'inputs.json').read_text());xs={}
    for row in m:
        b=(a.input/(row['id']+'.ogg')).read_bytes();assert sha(b)==row['sha256']
        decoded=ff(b,['-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1'])
        row['decoded_sha256']=sha(decoded);row['decoded_seconds']=len(decoded)/32000
        xs[row['id']]=np.frombuffer(decoded,'<i2').astype(float)/32768
    out=[]
    for key,x in xs.items():
        for adapt in [False,True]:
            ref=run(a.cli,x,adapt)
            combos=[(1,None),(1.5,None),(3,None)]
            if key!='piano':combos += [(r,db) for r in (1,1.5,3) for db in (10,0,-5)]
            for r,db in combos:
                y=speed(x if db is None else mix(x,xs['piano'],db),r);v=ref if r==1 and db is None else run(a.cli,y,adapt)
                n=match(ref['times'],[v*r for v in v['times']]);row=dict(id=key,adaptive=adapt,rate=r,piano_snr_db=db,ref_events=ref['active'],matched=n,anchor_f1=200*n/max(1,ref['active']+v['active']),**{k:z for k,z in v.items() if k!='times'})
                out.append(row);print(key,adapt,r,db,'events',row['active'],'F1',round(row['anchor_f1'],1),'text',row['lexical_rows'],'wall',round(v['wall_s'],4),flush=True)
    a.out.write_text(json.dumps(dict(binary_sha256=digest,source=m,rows=out,scope='No ground-truth phoneme/lyric boundaries, no lexical decoder output or isolated vocal estimate. Anchor F1 is repeatability only. Piano-only acoustic triggers are false lyric candidates, not decoded text.'),indent=2))
if __name__=='__main__':main()
