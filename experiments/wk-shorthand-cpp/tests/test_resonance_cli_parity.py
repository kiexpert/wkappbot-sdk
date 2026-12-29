"""Differential test against exact pre-change native wkhush; no external audio."""
import argparse, hashlib, json, re, subprocess, time
import numpy as np
def main():
    p=argparse.ArgumentParser();p.add_argument('--before',required=True);p.add_argument('--after',required=True);p.add_argument('--out',required=True);a=p.parse_args()
    rows=[]
    for i in range(24):
        rng=np.random.default_rng(97100+i);t=np.arange(48000)/16000
        # Non-musical probe: burst noise with speech-like envelope and steady formant bank.
        tones=np.sin(2*np.pi*(350+20*i)*t)+.6*np.sin(2*np.pi*1600*t)
        noise=rng.normal(size=len(t));env=np.maximum(0,np.sin(2*np.pi*(2+i%7)*t))
        x=(tones*.04+noise*.015)*env
        if i%4==1:x[16000:32000]+=rng.normal(size=16000)*.02
        if i%4==2:x[640:]+=.4*x[:-640]
        if i%4==3:x=np.r_[np.zeros(32000),x,np.zeros(16000)]
        raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes()
        for flags in ([],['--phase0'],['--phase0','--tempo-adapt']):
            args=['--shorthand','--jsonl','--stdin','--fast']+flags
            start=time.monotonic();old=subprocess.run([a.before]+args,input=raw,capture_output=True,check=True);mid=time.monotonic()
            new=subprocess.run([a.after]+args,input=raw,capture_output=True,check=True);end=time.monotonic()
            assert old.stdout==new.stdout,(i,flags)
            m=re.search(rb'wkhush-resonance: candidates=(\d+) rise=(\d+) flux=(\d+) shape=(\d+) strict=(\d+) rhythm=(\d+) peak=(\d+) cap=(\d+)',new.stderr)
            assert m and int(m[8])==0 and int(m[7])<=1024
            rows.append(dict(id=i,flags=flags,seconds=len(raw)/32000,ndjson_rows=len(new.stdout.splitlines()),sha256=hashlib.sha256(new.stdout).hexdigest(),candidate_metrics=list(map(int,m.groups())),old_ms=(mid-start)*1000,new_ms=(end-mid)*1000))
    json.dump(rows,open(a.out,'w'),indent=2)
    print('PASS',len(rows),'exact NDJSON',sum(x['ndjson_rows'] for x in rows),'rows; candidates',sum(x['candidate_metrics'][0] for x in rows),'peak',max(x['candidate_metrics'][6] for x in rows))
    print('p95 wall ms',np.percentile([x['old_ms'] for x in rows],95),np.percentile([x['new_ms'] for x in rows],95))
if __name__=='__main__':main()
