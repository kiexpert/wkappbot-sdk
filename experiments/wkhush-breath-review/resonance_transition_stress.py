"""Constant-power articulatory-state proxy, no lexical or actual syllable ground truth."""
import argparse, hashlib, json, pathlib, time
import numpy as np
from scipy.signal import sosfilt, butter
from phase_onset import signals, detect, FS, HOP
from whisper_phase_stress import select, load_breath

N=512; F=np.fft.rfftfreq(N,1/FS); WIN=np.hanning(N)
EDGES=np.geomspace(200,7800,25)
MASK=np.array([(F>=a)&(F<b) for a,b in zip(EDGES[:-1],EDGES[1:])])
# Fixed rule: Hellinger distance between relative band-energy distributions.
# Trailing 30ms vs older 60ms, two successive frames; no future input.
def resonance(x, thr=.24, persist=2):
    w=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
    p=(np.abs(np.fft.rfft(w*WIN))**2)@MASK.T
    db=10*np.log10(np.mean(w*w,axis=1)+1e-14)
    cs=np.vstack([np.zeros(p.shape[1]),np.cumsum(p,axis=0)])
    events=[];streak=0;last=-100;prev=False
    for i in range(10,len(w)):
        recent=cs[i+1]-cs[i-2]; old=cs[i-2]-cs[i-8]
        # Require measurable acoustic energy at both ends, not vocal-cord periodicity.
        floor=max(-75.,np.max(db[max(0,i-24):i+1])-28.)
        good=min(db[i],np.median(db[i-8:i-2]))>=floor
        a=np.sqrt(np.maximum(recent,0)/(max(recent.sum(),1e-12)))
        b=np.sqrt(np.maximum(old,0)/(max(old.sum(),1e-12)))
        d=np.linalg.norm(a-b)/np.sqrt(2)
        streak=streak+1 if good and d>=thr else 0
        hit=streak>=persist
        if hit and not prev and i-last>=7:
            events.append(i*10);last=i
        prev=hit
    return events

def normalize(x):
    # Fixture only: make 20ms RMS exactly constant; smooth gain across centers.
    m=320; y=x[:len(x)//m*m].copy()
    rms=np.sqrt((y.reshape(-1,m)**2).mean(axis=1))
    env=np.interp(np.arange(len(y)),np.arange(len(rms))*m+m/2,np.maximum(rms,1e-5))
    return y/env*.035

def scores(x):
    s,g=signals(x);rise=detect(s,g,'rise',0);flux=detect(s,g,'flux',.4)
    shape=resonance(x); strict=resonance(x,.32,3)
    # Proposals remain independently tagged; do not suppress an existing energy event.
    union=sorted(set(rise+shape))
    return dict(rise=rise,flux=flux,shape=shape,shape_strict=strict,union=union)

def formant(noise, freqs):
    y=np.zeros(len(noise))
    for f,b,a in zip(freqs,(140,190,260),(1,.7,.5)):
        y+=a*sosfilt(butter(2,[f-b/2,f+b/2],fs=FS,btype='bandpass',output='sos'),noise)
    return normalize(y)

def switch(a,b,ms=30):
    n=min(len(a),len(b));a=a[:n];b=b[:n];k=n//2;r=int(ms*16)
    alpha=np.clip((np.arange(n)-k)/max(1,r),0,1)
    return normalize(a*(1-alpha)+b*alpha),k//16

def augment(x,kind,rng):
    if kind=='clean':return x
    if kind=='quiet':return x*.25
    if kind=='gain_only':return x*2 # control shape invariance also assessed by stationary step
    if kind=='echo':
        y=x.copy()
        for m,g in ((13,.35),(37,-.23),(82,.18)):
            d=m*16;y[d:]+=g*x[:-d]
        return y
    z=rng.standard_normal(len(x));z=sosfilt(butter(1,1800,fs=FS,output='sos'),z)
    z*=np.sqrt(np.mean(x*x)/np.mean(z*z))*10**(-float(kind[4:])/20)
    return x+z

def row(id,group,condition,x,t0):
    arms=scores(x)
    # 120ms causal detection window; exclude startup from off-target count.
    return dict(id=id,group=group,condition=condition,t0=t0,seconds=len(x)/FS,
        arms={k:dict(hit=bool(t0 is not None and any(t0<=v<=t0+120 for v in a)),
                     delay=min((v-t0 for v in a if t0 is not None and t0<=v<=t0+120),default=None),
                     other=sum(v>=200 and (t0 is None or not t0<=v<=t0+120) for v in a),
                     events=len(a)) for k,a in arms.items()})

def main():
    p=argparse.ArgumentParser();p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--breath',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
    assert not a.out.exists()
    rows=[];t=time.monotonic()
    fs=[(300,2250,3000),(750,1250,2600),(450,950,2450),(500,1850,2800)]
    for i in range(32):
        rng=np.random.default_rng(92001+i);z=rng.normal(size=FS*2)
        x=formant(z,fs[i%4]);y=formant(z,fs[(i+1+i//4%3)%4])
        for speed in (15,45,100):
            v,t0=switch(x,y,speed)
            for c in ('clean','quiet','echo','snr_10','snr_0'):
                rows.append(row(f'{i}-{speed}','synthetic_transition',c,augment(v,c,rng),t0))
        # Stationary same-filter and gain-step controls.
        for c in ('clean','quiet','echo','snr_10','snr_0'):
            rows.append(row(str(i),'stationary_control',c,augment(x,c,rng),None))
        g=x.copy();g[len(g)//2:]*=2
        rows.append(row(str(i),'gain_step_control','clean',g,None))
    print('synthetic',len(rows),flush=True)
    for meta,x in select(a.data):
        # Actual unvoiced-style speech: fixed position source pairs, no selection by detector.
        if meta['mode']!='whisper':continue
        m=6400
        if len(x)<2*m:continue
        q=normalize(x[:m]);r=normalize(x[-m:]);v=np.r_[q,r]
        # 20ms crossfade at deliberately constructed boundary, normalize the whole fixture.
        u=q[-320:]*np.linspace(1,0,320)+r[:320]*np.linspace(0,1,320)
        v=normalize(np.r_[q[:-320],u,r[320:]])
        t0=(m-320)//16; rng=np.random.default_rng(int(meta['pcm_sha'][:12],16))
        for c in ('clean','quiet','echo','snr_10','snr_0'):
            rows.append(row(meta['id'],'real_whisper_splice',c,augment(v,c,rng),t0))
        rows.append(row(meta['id'],'natural_whisper_load','clean',x,None))
    for name,b in load_breath(a.breath,a.manifest):
        rows.append(row(name,'real_breath_load','clean',b,None))
    summaries={}
    for key in sorted(set((r['group'],r['condition']) for r in rows)):
        rr=[r for r in rows if (r['group'],r['condition'])==key]
        arms={}
        for k in rr[0]['arms']:
            xx=[r['arms'][k] for r in rr];d=[r['delay'] for r in xx if r['delay'] is not None]
            arms[k]=dict(hits=sum(r['hit'] for r in xx),other=sum(r['other'] for r in xx),
                events=sum(r['events'] for r in xx),p95_ms=float(np.percentile(d,95)) if d else None)
        summaries['/'.join(key)]=dict(n=len(rr),seconds=sum(r['seconds'] for r in rr),arms=arms)
        print(key,len(rr),[(k,v['hits'],v['other']) for k,v in arms.items()],flush=True)
    a.out.write_text(json.dumps(dict(scope='Synthetic acoustic state switches and controlled real speech splices, not natural syllable ground truth; natural whisper/breath event load is not false-positive count.',summaries=summaries,rows=rows),indent=2))
    print('elapsed',time.monotonic()-t,flush=True)
if __name__=='__main__':main()
