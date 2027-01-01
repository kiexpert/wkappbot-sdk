"""Versioned review-only frame context for two pinned human whisper previews."""
from pathlib import Path
import argparse,hashlib,json,math,subprocess,urllib.request
D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
P='d2dd2b9c341800673e57baf9f52e443788c2b90b5cf5d20e5c43681e9dd63614'
C='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'
# Frozen descriptive rules only. Not an event detector or classification.
RISE_DB=6.;FLUX=.15;SUSTAIN_DB=2.;SUSTAIN_FLUX=.08
R={1:None,1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
def check(ok,msg):
    if not ok:raise ValueError(msg)
def get(url,sha):
    check(url.startswith('https://cdn.freesound.org/previews/'),'pinned preview provider only')
    with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':'Mozilla/5.0'}),timeout=25) as f:
        check(f.status==200,'public response only');b=f.read(1024*1024+1)
    check(len(b)<=1024*1024 and H(b)==sha,'source bytes differ')
    return b
def convert(b,tempo=None):
    cmd=['ffmpeg','-nostdin','-v','error']
    if tempo:cmd+=['-f','s16le','-ar','16000','-ac','1']
    cmd+=['-i','pipe:0']
    if tempo:cmd+=['-af',tempo]
    return subprocess.run(cmd+['-ac','1','-ar','16000','-f','s16le','pipe:1'],input=b,capture_output=True,timeout=20,check=True).stdout
def describe(pcm,expected):
    import numpy as np
    import rank15_core as c
    x=np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768
    frames=(len(x)-c.N)//c.HOP+1;step=(frames+c.MAX_CODES-1)//c.MAX_CODES
    desc=[];prev_power=None;prev_shape=None;last_rise=None;stable=0;low=[]
    all_rises=all_stables=0
    for f in range(frames):
        seg=x[f*c.HOP:f*c.HOP+c.N]
        p=float(np.dot(seg,seg));rms_db=10*math.log10(max(p/c.N,1e-16))
        spec=np.fft.rfft(seg*c.HANN);energy=spec.real*spec.real+spec.imag*spec.imag
        bands=np.array([float(energy[idx].sum()) for idx in c.BAND_BINS])
        shape=bands/max(1e-20,float(bands.sum()))
        delta=None if prev_power is None else 10*math.log10(max(p,1e-16)/max(prev_power,1e-16))
        flux=None if prev_shape is None else float(np.maximum(shape-prev_shape,0).sum())
        sufficient=p>=c.POWER_FLOOR
        advisory='UNKNOWN'
        if sufficient and delta is not None and flux is not None and delta>=RISE_DB and flux>=FLUX:
            advisory='CAUSAL_RISE_SHAPE_HINT';last_rise=f;stable=0;all_rises+=1
        elif sufficient and delta is not None and flux is not None and abs(delta)<=SUSTAIN_DB and flux<=SUSTAIN_FLUX:
            stable+=1
            if stable>=3:advisory='CONTINUITY_SHAPE_HINT';all_stables+=1
        else:stable=0
        if f%step==0 and sufficient:
            order=sorted(range(8),key=lambda b:(-bands[b],b))[:5]
            code=0
            for b in order:code=code<<3|b
            low.append(code)
            zcr=float(np.count_nonzero(np.signbit(seg[1:])!=np.signbit(seg[:-1]))/(c.N-1))
            desc.append(dict(start_sample=f*c.HOP,end_sample_exclusive=f*c.HOP+c.N,legacy_low15=code,
               versioned_word=code,highbit=0,state='UNKNOWN_NO_PER_WORD_CLASSIFIER',
               advisory=advisory,rms_dbfs=round(rms_db,3),causal_energy_delta_db=None if delta is None else round(delta,3),
               spectral_flux=None if flux is None else round(flux,5),band_fraction_ppm=[int(round(a*1e6)) for a in shape],
               zcr=round(zcr,5),hops_since_rise_hint=None if last_rise is None else f-last_rise))
        prev_power=p;prev_shape=shape
    check(low==expected['codes'] and low==c.sketch(pcm),'exact low15 mismatch')
    packed=c.pack_codes(low);raw=c.pack_codes([r['versioned_word'] for r in desc])
    check(H(packed)==expected['rank_sha'] and all(r['highbit']==0 for r in desc),'rank or unsupported flag')
    check(c.pack_codes([r['versioned_word']&0x7fff for r in desc])==packed,'projection mismatch')
    return dict(total_local_frames=frames,decimation_step=step,all_causal_rise_hints=all_rises,all_continuity_hints=all_stables,
        low15_sha256=H(packed),versioned_words_sha256=H(raw),actual_highbit_set=0,frame_contexts=desc)
def main():
    b=(D/'prior.json').read_bytes();check(H(b)==P and H((D/'rank15_core.py').read_bytes())==C,'input changed')
    prior=json.loads(b);observations=[];errors=[]
    for s in prior['sources']:
        try:
            raw=get(s['preview_url'],s['source_sha']);pcm=convert(raw)
            check(len(pcm)//2==s['source_samples'] and H(pcm)==s['source_pcm_sha'],'source PCM changed')
            for q in [r for r in prior['candidates'] if r['source_id']==s['id']]:
                x=convert(pcm,R[q['rate']]) if q['rate']!=1 else pcm
                check(H(x)==q['pcm_sha'] and len(x)//2==q['samples'],'dependent PCM changed')
                observation=describe(x,q)
                observations.append(dict(source_id=s['id'],source_sha=s['source_sha'],source_page_sha=s['page_sha'],preview_url=s['preview_url'],
                    source_page=s['site'],attribution=s['creator'],license=s['license'],license_url=s['license_url'],
                    dependent_rate=q['rate'],pcm_sha=q['pcm_sha'],sample_count=q['samples'],sample_rate=16000,**observation))
        except Exception as e:
            errors.append(dict(source_id=s['id'],error=str(e)))
            if getattr(e,'code',None)==429:break
    h=[f for o in observations for f in o['frame_contexts']]
    result=dict(codec='rank15-resonance-review-v1',source_receipt_sha=P,rank15_extractor_sha=C,source_count=len(set(o['source_id'] for o in observations)),
      valid_variants=len(observations),selected_context_frames=len(h),unknown_highbit_zero=len(h),highbit_set=0,errors=errors,
      advisory_counts={k:sum(f['advisory']==k for f in h) for k in ('UNKNOWN','CAUSAL_RISE_SHAPE_HINT','CONTINUITY_SHAPE_HINT')},
      frozen_thresholds=dict(rise_db=RISE_DB,rise_flux=FLUX,sustain_abs_delta_db=SUSTAIN_DB,sustain_flux=SUSTAIN_FLUX,sustain_hops=3),
      truth_scope='UNKNOWN_NO_PER_WORD_CLASSIFIER; causal acoustic context only, not T0/echo/phoneme labels',
      raw_audio_retained=False,training=False,standard=False,hits=0,autoaccept=False,observations=observations)
    (D/'measurement.json').write_text(json.dumps(result,ensure_ascii=False,indent=2,sort_keys=True)+'\n')
    print({k:v for k,v in result.items() if k!='observations'})
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:main()
    else:p.print_help()
