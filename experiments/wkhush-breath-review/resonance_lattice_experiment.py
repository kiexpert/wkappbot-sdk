"""Inject all candidate timestamps into the existing lattice in a disposable source copy."""
import argparse, hashlib, json, pathlib, shutil, subprocess
import numpy as np
from resonance_transition_stress import scores, select, load_breath, formant, switch, augment, FS
HERE=pathlib.Path(__file__).resolve().parent
def build(src,dest):
    pinned={'lattice_runner.hpp':'822bf10d85128d561cbfc3534889edbfbbcd0a7e37ee19e7af88272dd2d202dd','theta_pll_bezier.hpp':'f89356e984dbe6ec6dbd9e185f6505d3a3d83cdb65b1ca166fd76cf21cc53621'}
    for name,h in pinned.items():
        if hashlib.sha256((src/name).read_bytes()).hexdigest()!=h:raise ValueError('source pin mismatch: '+name)
    dest.mkdir(parents=True,exist_ok=False)
    for name in ('lattice_runner.hpp','theta_pll_bezier.hpp'):
        shutil.copyfile(src/name,dest/name)
    p=dest/'lattice_runner.hpp';original=p.read_text();s=original
    for old,new in (
        ('    void reset() {\n        det_.reset();','    void reset() {\n        external_candidate_ = false;\n        det_.reset();'),
        ('    void set_lang(int32_t lang) { lang_ = lang; }','    void set_lang(int32_t lang) { lang_ = lang; }\n    void set_external_candidate(bool v) { external_candidate_ = v; }\n    void set_provisional_only(bool v) { provisional_only_ = v; }'),
        ('            if (o.boundary) {','            if (o.boundary || external_candidate_) {'),
        ('                        if (accept) {\n                            ++m_.accepted;', '                        if (provisional_only_ && external_candidate_ && !o.boundary) { accept = false; bootstrap = false; }\n                        if (accept) {\n                            ++m_.accepted;'),
        ('    LatticeConfig cfg_;','    bool external_candidate_ = false;\n    bool provisional_only_ = false;\n    LatticeConfig cfg_;')):
        assert s.count(old)==1,old;s=s.replace(old,new)
    p.write_text(s);shutil.copyfile(HERE/'resonance_lattice_experiment.cpp',dest/'main.cpp')
    exe=dest/'runner';subprocess.run(['g++','-O3','-std=c++20','-ffp-contract=off','-I'+str(dest),str(dest/'main.cpp'),'-o',str(exe)],check=True)
    return exe,hashlib.sha256(original.encode()).hexdigest()
def run(exe,x,candidates,provisional=False):
    # Mark candidate at the hop whose end equals the causal decision time.
    # The existing 20 ms lattice consumes an OR over the two preceding 10 ms hops.
    n=len(x)//160;v=np.zeros((n,161),dtype='<i2')
    v[:,:160]=np.clip(np.rint(x[:n*160]*32768),-32768,32767).astype('<i2').reshape(n,160)
    for t in candidates:
        i=t//10-1
        if 0<=i<n:v[i,160]=1
    r=subprocess.run([str(exe)]+(['provisional'] if provisional else []),input=v.tobytes(),capture_output=True,check=True,timeout=10)
    o=json.loads(r.stdout);assert o['raw']==o['accepted']+o['rejected']+o['echo_suppressed']
    assert o['peak_tracks']<=1024 and o['peak_echoes']<=1024
    return o
def cases(a):
    fs=[(300,2250,3000),(750,1250,2600),(450,950,2450),(500,1850,2800)]
    for i in range(32):
        rng=np.random.default_rng(93001+i);z=rng.normal(size=FS*2)
        x=formant(z,fs[i%4]);y=formant(z,fs[(i+1+i//4%3)%4])
        v,t=switch(x,y,45)
        for c in ('clean','echo','snr_0'):
            yield f'{i}/{c}','synthetic_transition',augment(v,c,rng),t
        yield str(i),'stationary',x,None
    for m,x in select(a.data):
        if m['mode']=='whisper':
            yield m['id'],'natural_whisper',x,None
    for name,x in load_breath(a.breath,a.manifest):
        yield name,'breath',x,None
def main():
    p=argparse.ArgumentParser();p.add_argument('--src',type=pathlib.Path,required=True);p.add_argument('--build',type=pathlib.Path,required=True);p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--breath',type=pathlib.Path,required=True);p.add_argument('--manifest',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
    assert not a.out.exists(); exe,source=build(a.src,a.build);rows=[]
    for id,group,x,t in cases(a):
        s=scores(x);all_times=sorted(set(s['rise']+s['flux']+s['shape']+s['shape_strict']))
        modes={'baseline':[],'strict':s['shape_strict'],'all':all_times,'all_provisional':all_times}
        arms={k:run(exe,x,v,k=='all_provisional') for k,v in modes.items()}
        for k,o in arms.items():
            # Actual source stamps frame start (20ms earlier than processing completion).
            o['raw_hit120']=bool(t is not None and any(t<=z+20<=t+120 for z in o['raw_ms']))
            o['accept_hit120']=bool(t is not None and any(t<=z+20<=t+120 for z in o['accepted_ms']))
        rows.append(dict(id=id,group=group,seconds=len(x)/FS,arms=arms))
    summary={}
    for g in sorted(set(r['group'] for r in rows)):
        rr=[r for r in rows if r['group']==g];summary[g]={}
        for k in rr[0]['arms']:
            z=[r['arms'][k] for r in rr];summary[g][k]=dict(n=len(z),seconds=sum(r['seconds'] for r in rr),
             **{a:sum(o[a] for o in z) for a in ('raw','accepted','rejected','echo_suppressed','cap_hits','raw_hit120','accept_hit120')},
             peak_tracks=max(o['peak_tracks'] for o in z),peak_echoes=max(o['peak_echoes'] for o in z),
             p95_real_time_factor=float(np.percentile([o['ms']/(r['seconds']*1000) for o,r in zip(z,rr)],95)))
        print(g,summary[g],flush=True)
    a.out.write_text(json.dumps(dict(source_sha256=source,scope='Scratch patched actual existing C++ lattice, 1024 cap each, flags injected at causal timestamp, host elapsed excludes Python candidate stage; no production, no lexical score.',summary=summary,rows=rows),indent=2))
if __name__=='__main__':main()
