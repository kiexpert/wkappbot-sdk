"""Causal first-rise candidate research probe; no runtime or DB mutation."""
import argparse, hashlib, json, pathlib, subprocess, wave
import numpy as np
from scipy.signal import butter, sosfilt
FS=16000; HOP=160; NFFT=512
F=np.fft.rfftfreq(NFFT,1/FS); WIN=np.hanning(NFFT)
EDGES=np.arange(300,3700,200)
BINS=np.array([(F>=a)&(F<a+200) for a in EDGES]); M=np.c_[np.ones(len(EDGES)),np.log(EDGES+100)]
PROJECT=np.eye(len(EDGES))-M@np.linalg.pinv(M)
def observe(x, stabilized=False):
    # Frame i sees only samples < i*HOP. All comparisons are backward-looking.
    y=np.lib.stride_tricks.sliding_window_view(np.pad(x,(NFFT,0)),NFFT)[::HOP]
    p=abs(np.fft.rfft(y*WIN))**2; band=p@BINS.T; power=(y*y).mean(1)
    db=10*np.log10(power+1e-14)
    log=10*np.log10(band+1e-13)
    avg=np.array([band[max(0,i-2):i+1].mean(0) for i in range(len(band))]); shape=10*np.log10(np.maximum(avg,np.max(avg,axis=1,keepdims=True)*1e-4)+1e-13)@PROJECT if stabilized else 10*np.log10(avg+1e-13)@PROJECT
    # Observe shape motion only when both frames are above a local floor. No whole-clip peak.
    motion=np.full(len(band),np.nan)
    for i in range(4,len(band)):
        floor=max(-75.,max(db[max(0,i-24):i+1])-28.)
        if db[i]>=floor and db[i-4]>=floor:
            motion[i]=float(np.sqrt(np.mean((shape[i]-shape[i-4])**2)))
    return db,log,motion

def candidates(x, stabilized=False):
    db,log,motion=observe(x,stabilized); out=[];last=-1000;prev_rise=False
    for i in range(2,len(db)):
        delta=log[i]-log[i-2]; floor=max(-75.,max(db[max(0,i-24):i+1])-28.)
        # 20 ms positive spectral flux; 70 ms candidate refractory, no lexical rejection.
        rise=(db[i]>=floor and db[i]-db[i-2]>=2. and np.count_nonzero(delta>=3.)>=3)
        if rise and not prev_rise and i-last>=7:
            last=i;out.append({'candidate_ms':i*10,'strong_ms':None,'state':'unknown'})
        prev_rise=rise
        # Bounded 120 ms evidence; require two changes separated by ≥20 ms.
        for row in out[-3:]:
            st=row['candidate_ms']//10
            if i-st>(18 if stabilized else 12) or row['state']!='unknown':continue
            if i-st<(10 if stabilized else 2):continue
            if np.isfinite(motion[i]) and motion[i]>=3.5:
                earlier=motion[max(st+(8 if stabilized else 0),i-8):i-1]
                if np.any(np.isfinite(earlier)&(earlier>=3.5)):
                    row['state']='shape_evidence';row['strong_ms']=i*10
    return out

def existing(exe,x):
    p=subprocess.run([str(exe),'--shorthand','--jsonl','--phase0','--tempo-adapt','--stdin','--fast'],input=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes(),capture_output=True,check=True,timeout=10)
    e=[json.loads(s) for s in p.stdout.splitlines()];return [{'ts_ms':a['ts_ms'],'t0_ms':a.get('t0_ms',0)} for a in e if a['kind']=='syllable' and a['status']=='active']
def row(exe,id,mode,x,stabilized=False):
    c=candidates(x,stabilized);a=existing(exe,x);strong=[v for v in c if v['state']=='shape_evidence']
    # Acceptance-event overlap is not true onset accuracy. Count each existing accepted timestamp once.
    match=sum(any(abs(e['ts_ms']-v['candidate_ms'])<=100 for v in c) for e in a)
    return {'id':id,'mode':mode,'duration':len(x)/FS,'existing':len(a),'candidate':len(c),'strong':len(strong),'unknown':len(c)-len(strong),'existing_with_candidate':match,'candidate_rows':c,'existing_rows':a}

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--breath-dir',type=pathlib.Path,required=True);p.add_argument('--speech-dir',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);p.add_argument('--stabilized',action='store_true');a=p.parse_args()
    if hashlib.sha256(a.cli.read_bytes()).hexdigest()!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned CLI required')
    if a.output.exists():raise SystemExit('refuse overwrite')
    d=pathlib.Path(__file__).resolve().parent;breath={pathlib.Path(r['path']).stem+'.pcm':r['pcm_sha256'] for r in json.loads((d/'respiration-inputs.json').read_text())};speech=json.loads((d/'inputs.json').read_text())['wav_sha256'];rows=[]
    for kind,folder,manifest in [('breath',a.breath_dir,breath),('speech',a.speech_dir,speech)]:
        for name,sha in sorted(manifest.items()):
            path=folder/name;b=path.read_bytes()
            if hashlib.sha256(b).hexdigest()!=sha:raise SystemExit('bad source hash '+name)
            if kind=='speech':
                with wave.open(str(path)) as w:
                    if (w.getnchannels(),w.getsampwidth(),w.getframerate())!=(1,2,FS):raise SystemExit('wrong WAV format')
                    b=w.readframes(w.getnframes())
            x=np.frombuffer(b,dtype='<i2').astype(float)/32768;mode=kind if kind=='breath' else name.split('-')[1].split('.')[0];rows.append(row(a.cli,name,mode,x,a.stabilized))
    rng=np.random.default_rng(20261230);t=np.arange(FS*2)/FS
    for i in range(20):
        f0=180+17*i;ph=rng.uniform(0,2*np.pi,5);harmonics=sum(np.sin(2*np.pi*f0*k*t+ph[k-1])/k for k in range(1,6));pulse=np.zeros_like(t)
        for begin in [.2,.65,1.15]:
            dt=t-begin;mask=dt>=0;pulse[mask]+=np.exp(-dt[mask]*9)*np.sin(2*np.pi*f0*dt[mask])
        w=rng.standard_normal(len(t));pipe=sosfilt(butter(2,[f0,3*f0],btype='bandpass',fs=FS,output='sos'),w);env=.2+.8*np.maximum(0,np.sin(2*np.pi*3*t))
        for mode,x in [('steady_harmonic',harmonics),('single_pitch_pulse',pulse),('bow_like_modulated',harmonics*env),('air_resonance',pipe*env)]:
            x=x/max(1e-10,np.sqrt(np.mean(x*x)))*10**((-48+3*(i%5))/20);rows.append(row(a.cli,str(i),mode,x,a.stabilized))
    for mode in sorted({r['mode'] for r in rows}):
        r=[x for x in rows if x['mode']==mode];print(mode,'clips',len(r),'seconds',round(sum(x['duration'] for x in r),2),'existing',sum(x['existing'] for x in r),'raw',sum(x['candidate'] for x in r),'shape',sum(x['strong'] for x in r),'unknown',sum(x['unknown'] for x in r),'existing_near',sum(x['existing_with_candidate'] for x in r),'shape_clips',sum(x['strong']>0 for x in r))
    a.output.write_text(json.dumps(rows,indent=2))
if __name__=='__main__':main()
