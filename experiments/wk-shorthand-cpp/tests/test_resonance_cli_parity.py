"""Portable CLI self-test and optional pre/post differential; standard library only."""
import argparse
import array
import hashlib
import json
import math
from pathlib import Path
import random
import re
import shutil
import tempfile
import subprocess
import sys
import time

METRICS = re.compile(rb'wkhush-resonance: candidates=(\d+) rise=(\d+) flux=(\d+) shape=(\d+) strict=(\d+) rhythm=(\d+) peak=(\d+) cap=(\d+)')
def render(i):
    rng=random.Random(97100+i);x=[]
    for n in range(48000):
        t=n/16000
        tones=math.sin(2*math.pi*(350+20*i)*t)+.6*math.sin(2*math.pi*1600*t)
        env=max(0,math.sin(2*math.pi*(2+i%7)*t))
        value=(tones*.04+rng.gauss(0,.015))*env
        if i%4==1 and 16000<=n<32000:value+=rng.gauss(0,.02)
        x.append(value)
    if i%4==2:
        original=x[:]
        for j in range(640,len(x)):x[j]+=.4*original[j-640]
    if i%4==3:x=[0]*32000+x+[0]*16000
    samples=array.array('h',(min(32767,max(-32768,round(v*32768))) for v in x))
    if sys.byteorder!='little':samples.byteswap()
    return samples.tobytes()
def validate(result):
    m=METRICS.search(result.stderr)
    assert m, result.stderr.decode(errors='replace')
    counts=list(map(int,m.groups()))
    assert counts[7]==0 and counts[6]<=1024
    rows=[json.loads(s) for s in result.stdout.splitlines()]
    for i,r in enumerate(rows):
        assert r['seq']==i and 'kind' in r and 'status' in r
    return counts,rows
def main():
    p=argparse.ArgumentParser()
    p.add_argument('--before');p.add_argument('--after');p.add_argument('--out')
    p.add_argument('--self-test',action='store_true')
    a=p.parse_args()
    root=Path(__file__).resolve().parent.parent
    exe=root/('wkhush.exe' if (root/'wkhush.exe').is_file() else 'wkhush')
    after=a.after or str(exe)
    if not a.before:
        # The script self-test may execute alone on a clean checkout. Build the
        # real CLI in a temporary directory rather than relying on another test.
        with tempfile.TemporaryDirectory(prefix='wkhush-resonance-') as tmp:
            if not a.after and not exe.is_file():
                compiler=shutil.which('g++') or shutil.which('clang++')
                if not compiler:raise RuntimeError('C++20 compiler required for CLI self-test')
                after=str(Path(tmp)/('wkhush.exe' if sys.platform=='win32' else 'wkhush'))
                subprocess.run([compiler,'-O3','-std=c++20','-pthread','-ffp-contract=off','-I.',
                                '-o',after,'tools/wkhush_cli.cpp','wk_shorthand_capi.cpp','wk_shorthand_pipe.cpp'],
                               cwd=root,check=True,timeout=180)
            r=subprocess.run([after,'--shorthand','--jsonl','--phase0','--synth','train_clean','--fast'],capture_output=True,check=True)
            counts,rows=validate(r)
            assert len(rows)==25 and sum(r['kind']=='syllable' and r['status']=='active' for r in rows)==24
            assert counts[0]>0 and counts[5]>0
        print('PASS live candidate CLI contract',len(rows),'rows',counts[0],'candidates')
        return
    if not a.out:p.error('--before requires --out')
    rows=[]
    for i in range(24):
        raw=render(i)
        for flags in ([],['--phase0'],['--phase0','--tempo-adapt']):
            args=['--shorthand','--jsonl','--stdin','--fast']+flags
            start=time.monotonic();old=subprocess.run([a.before]+args,input=raw,capture_output=True,check=True);mid=time.monotonic()
            new=subprocess.run([after]+args,input=raw,capture_output=True,check=True);end=time.monotonic()
            assert old.stdout==new.stdout,(i,flags)
            counts,_=validate(new)
            rows.append(dict(id=i,flags=flags,seconds=len(raw)/32000,ndjson_rows=len(new.stdout.splitlines()),sha256=hashlib.sha256(new.stdout).hexdigest(),candidate_metrics=counts,old_ms=(mid-start)*1000,new_ms=(end-mid)*1000))
    Path(a.out).write_text(json.dumps(rows,indent=2))
    print('PASS',len(rows),'exact NDJSON',sum(x['ndjson_rows'] for x in rows),'rows; candidates',sum(x['candidate_metrics'][0] for x in rows),'peak',max(x['candidate_metrics'][6] for x in rows))
if __name__=='__main__':main()
