"""Actual live WkHush candidate-bank C ABI, whisper-first controlled clip-entry stress."""
import argparse, concurrent.futures, hashlib, json, pathlib, subprocess
import sys
if __name__=='__main__' and (len(sys.argv)==1 or sys.argv[1]=='--self-test'):
    data=json.loads((pathlib.Path(__file__).resolve().parent/'live-stress-summary.json').read_text())
    assert data['totals']['rows']==1507 and data['totals']['existing_rows']==16106
    assert data['totals']['cap']==0 and sum(v['n'] for v in data['summary'].values())==1507
    assert data['summary']['whisper/quiet65']['arms']['all']['hit']==59
    assert len(data['breath'])==9 and len(data['numeric_evidence_sha256'])==64
    print('PASS recorded aggregate integrity; explicit dataset arguments run full live C ABI stress.')
    raise SystemExit(0)
import numpy as np
from whisper_phase_stress import select,load_breath,fixture
CONDITIONS=('clean','quiet12','tempo1.5','tempo3','breath10','breath0','echo','tempo3_breath0_echo','quiet50','quiet65','quiet65_echo')
ARMS={'rise':1,'flux':2,'shape':4,'strict':8,'rhythm':16,'all':31}
def scan(exe,x):
    raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes()
    p=subprocess.run([str(exe)],input=raw,capture_output=True,timeout=15,check=True)
    d=json.loads(p.stdout);assert d['cap']==0 and d['peak']<=1024
    assert all(0<=r[0]<=d['hops']*10 and 0<r[1]<=31 for r in d['candidates'])
    return d
def run(task):
    exe,m,x,name,b=task;key=int(m['pcm_sha'][:12],16);out=[]
    for c in CONDITIONS:
        src='clean' if c in ('quiet50','quiet65') else 'echo' if c=='quiet65_echo' else c
        y,ctrl,t0,rate=fixture(x,b,src,key)
        if c.startswith('quiet') and c!='quiet12':
            db=-50 if c=='quiet50' else -65
            y=y/np.sqrt(np.mean(y*y))*10**(db/20)
        a=scan(exe,y);bg=scan(exe,ctrl) if np.any(ctrl) else None
        d=dict(id=m['id'],mode=m['mode'],condition=c,seconds=len(y)/16000,enabled_ms=a['enabled_ms'],disabled_ms=a['disabled_ms'],old_event_rows=a['old_event_rows'],peak=a['peak'],cap=a['cap'],arms={})
        for k,v in ARMS.items():
            ca=[z[0] for z in a['candidates'] if z[1]&v]
            bc=[z[0] for z in bg['candidates'] if z[1]&v] if bg else []
            hit=[z for z in ca if t0<=z<=t0+120]; unique=[z for z in hit if all(abs(z-w)>30 for w in bc)]
            d['arms'][k]=dict(count=len(ca),pre=sum(z<t0 for z in ca),hit=bool(hit),unique=bool(unique),delay=min(hit)-t0 if hit else None)
        d['confirmed_hit120']=any(t0<=z<=t0+120 for z in a['accepted'])
        d['confirmed_count']=len(a['accepted'])
        out.append(d)
    return out
def main():
    p=argparse.ArgumentParser();p.add_argument('--scanner',required=True,type=pathlib.Path);p.add_argument('--data',required=True,type=pathlib.Path);p.add_argument('--breath',required=True,type=pathlib.Path);p.add_argument('--manifest',required=True,type=pathlib.Path);p.add_argument('--out',required=True,type=pathlib.Path);a=p.parse_args();assert not a.out.exists()
    data=select(a.data);breath=load_breath(a.breath,a.manifest);pool=[(n,x) for n,x in breath if 'InhaleToExhale' not in n]
    tasks=[]
    for m,x in data:
        n,b=pool[int(m['pcm_sha'][:12],16)%len(pool)];tasks.append((a.scanner,m,x,n,b))
    rows=[]
    with concurrent.futures.ProcessPoolExecutor(max_workers=4) as ex:
        for i,o in enumerate(ex.map(run,tasks),1):
            rows+=o
            if i%16==0:print(i,'/',len(tasks),flush=True)
    summary={}
    for k in sorted({(r['mode'],r['condition']) for r in rows}):
        rr=[r for r in rows if (r['mode'],r['condition'])==k];key='/'.join(k)
        s=dict(n=len(rr),seconds=sum(r['seconds'] for r in rr),confirmed_hit120=sum(r['confirmed_hit120'] for r in rr),confirmed_count=sum(r['confirmed_count'] for r in rr),old_event_rows=sum(r['old_event_rows'] for r in rr),peak=max(r['peak'] for r in rr),cap=sum(r['cap'] for r in rr),arms={})
        for name in ARMS:
            z=[r['arms'][name] for r in rr];dt=[r['delay'] for r in z if r['delay'] is not None]
            s['arms'][name]=dict(**{v:sum(r[v] for r in z) for v in ('count','pre','hit','unique')},p95=float(np.percentile(dt,95)) if dt else None)
        summary[key]=s
        print(key,len(rr),[(k,v['hit'],v['unique']) for k,v in s['arms'].items()],s['confirmed_hit120'],flush=True)
    neg=[]
    for n,b in breath:
        x=scan(a.scanner,b);neg.append(dict(id=n,seconds=len(b)/16000,candidates=len(x['candidates']),strict=sum(bool(r[1]&8)for r in x['candidates']),rhythm=sum(bool(r[1]&16)for r in x['candidates']),confirmed=len(x['accepted']),peak=x['peak']))
    out=dict(scope='Actual live candidate C ABI enabled vs disabled exact existing events for all fixtures, real previously-used dev utterances and breath controls. Digital clip-entry only, not true speech-onset, word accuracy or device speed. NC research only.',
        scanner_sha=hashlib.sha256(a.scanner.read_bytes()).hexdigest(),source='Expresso dev exact sha verified by loader; HFA exact PCM hashes verified.',summary=summary,rows=rows,breath=neg,
        totals=dict(rows=len(rows),seconds=sum(r['seconds'] for r in rows),existing_rows=sum(r['old_event_rows'] for r in rows),peak=max(r['peak'] for r in rows),cap=sum(r['cap'] for r in rows),enabled_rtf_p95=float(np.percentile([r['enabled_ms']/r['seconds']/1000 for r in rows],95)),disabled_rtf_p95=float(np.percentile([r['disabled_ms']/r['seconds']/1000 for r in rows],95))))
    a.out.write_text(json.dumps(out,indent=2));print(out['totals'],flush=True)
if __name__=='__main__':main()
