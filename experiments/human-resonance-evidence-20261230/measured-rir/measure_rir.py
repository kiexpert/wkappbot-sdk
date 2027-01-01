"""Controlled measured-IR replay of one exact human utterance. Review only.

No args: usage. Explicit --run makes a single pinned CC0 audio request, with
audio held only in memory; measured AIR impulse responses were acquired
separately. This is constructed reverberation, not a physically recorded
paired utterance. The bit flag marks only a known constructed late-only
component, never a verified production non-T0 classifier.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import urllib.request

H=lambda b:hashlib.sha256(b).hexdigest()
ROOMS={
 'office':('air_binaural_office_0_0_1.mat','6c68964439e90316f6144df836e2fabd02e9380758192a2482f3de5b60d222e1'),
 'lecture':('air_binaural_lecture_0_0_1.mat','c8d158cecf6398bfeab039adb3d5e2e6c38d73244da13dceb978ef7a0c926bd9'),
}
BINARY_SHA='db58ed94da8375696404a145aad221c2502934beb85ba058878cfdfb00420f30'
RANK_BLOB='a4ea4ad21627554416d493d0aeb4e0330c14fe61'

def check(ok,why):
    if not ok:raise ValueError(why)

def sha_file(p):
    return H(p.read_bytes())

def frames(core,pcm,np):
    x=np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768
    n=(len(x)-core.N)//core.HOP+1
    stride=(n+core.MAX_CODES-1)//core.MAX_CODES
    idx=[f*core.HOP for f in range(0,n,stride)
         if np.dot(x[f*core.HOP:f*core.HOP+core.N],x[f*core.HOP:f*core.HOP+core.N])>=core.POWER_FLOOR]
    codes=core.sketch(pcm)
    check(len(idx)==len(codes) and core.valid_sequence(codes),'rank15 alignment')
    return idx,codes

def events(binary,pcm):
    out=subprocess.run([str(binary.resolve()),'--shorthand','--jsonl','--phase0','--fingerprints','--stdin','--fast'],input=pcm,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
    a=[json.loads(line) for line in out.stdout.splitlines()]
    check(a and a[-1]['status']=='ended' and [e['seq'] for e in a]==list(range(len(a))),'native stream')
    keep=('seq','ts_ms','kind','status','track_id','echo_suppressed','echo_parent','t0_ms','ipc','mixed_guard','aligned_residual')
    return [{k:e[k] for k in keep if k in e} for e in a]

def run(root,receipt,output):
    # Explicit execution only; all dependencies lazy for CI no-argument tests.
    import numpy as np
    from scipy.io import loadmat
    from scipy.signal import resample_poly,fftconvolve
    core_path=root/'rank15_core.py';b=core_path.read_bytes()
    check(hashlib.sha1(b'blob '+str(len(b)).encode()+b'\0'+b).hexdigest()==RANK_BLOB,'extractor pin')
    binary=root/'wkhush';check(sha_file(binary)==BINARY_SHA,'native binary pin')
    sys.path.insert(0,str(root.resolve()))
    import rank15_core as core
    rec=json.loads(receipt.read_text());s=rec['source'];ref=rec['base']
    check(s['license']=='CC0-1.0' and s['source_sha']=='7f7984d9d719400d78c1761eb1784009a830faa598a80531788712bb333ac16c','source pin')
    q=urllib.request.Request(s['audio_url'],headers={'User-Agent':'WkHush-research/1.0 (bounded licensed audio validation)'})
    with urllib.request.urlopen(q,timeout=25) as f:raw=f.read(s['bytes']+1)
    check(len(raw)==s['bytes'] and H(raw)==s['source_sha'] and hashlib.sha1(raw).hexdigest()==s['source_sha1'],'original media pin')
    pcm=subprocess.run(['ffmpeg','-hide_banner','-loglevel','error','-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1'],input=raw,stdout=subprocess.PIPE,check=True).stdout
    del raw
    check(H(pcm)==ref['pcm_sha'] and H(core.pack_codes(core.sketch(pcm)))==ref['rank_sha'],'original PCM/rank pin')
    signal=np.frombuffer(pcm,dtype='<i2').astype(np.float64)/32768
    res=dict(source=dict(source_url=s['source_url'],source_sha256=s['source_sha'],license=s['license'],attribution=s['attribution'],original_pcm_sha256=H(pcm),original_low15_sha256=ref['rank_sha'],source_samples=len(signal)),native_binary_sha256=BINARY_SHA,extractor_git_blob=RANK_BLOB,original_events=events(binary,pcm),source_recordings=1,simulation='actual measured RIR convolution of actual human speech; not a field-recorded mixed speech sample',semantic_version='controlled-rir-tail-review-v1',cut_relative_to_measured_peak_ms=20,observations=[],product_qualified=False,verified_hits=0)
    for room,(name,pin) in ROOMS.items():
        f=receipt.parent/'ir'/name;check(sha_file(f)==pin,'measured RIR pin')
        mat=loadmat(f,squeeze_me=True,struct_as_record=False);info=mat['air_info'];orig=np.asarray(mat['h_air'],dtype=np.float64)
        check(int(info.fs)==48000 and orig.ndim==1 and np.isfinite(orig).all(),'IR metadata')
        h=resample_poly(orig,1,3)
        peak=int(np.argmax(abs(h)));h=h[peak:]
        cutoff=320 # one 20 ms window relative to measured peak
        front=h.copy();front[cutoff:]=0
        tail=h.copy();tail[:cutoff]=0
        early=fftconvolve(signal,front);late=fftconvolve(signal,tail)
        full=early+late
        gain=min(1.,.9/max(np.abs(full).max(),1e-12))
        mixed=np.rint(full*gain*32768).clip(-32768,32767).astype('<i2').tobytes()
        starts,codes=frames(core,mixed,np)
        raw_words=[];validity=[];details=[];dominant=0
        for t,c in zip(starts,codes,strict=True):
            e=float(np.dot(early[t:t+512],early[t:t+512]))*gain*gain
            l=float(np.dot(late[t:t+512],late[t:t+512]))*gain*gain
            # Known causal support: source + first20ms modeled component ends.
            # Count only post-support tail; do not classify concurrent glottal,
            # articulatory, direct onset, or naturally occurring reflections.
            known_tail=(t>=len(signal)+cutoff-1 and l>=core.POWER_FLOOR and e<1e-12)
            flagged=int(c)|(0x8000 if known_tail else 0)
            raw_words.append(flagged);validity.append(int(known_tail));dominant+=known_tail
            details.append(dict(start_sample=t,early_power=e,late_power=l,classification='CONTROLLED_POST_SUPPORT_TAIL' if known_tail else 'UNKNOWN'))
        can=core.pack_codes(codes);flagged=core.pack_codes(raw_words)
        check(core.pack_codes([x&0x7fff for x in raw_words])==can,'masked identity')
        res['observations'].append(dict(room=room,room_IR_sha256=pin,room_IR_peak_sample_16k=peak,source_early_window_samples=cutoff,mixed_samples=len(mixed)//2,mixed_pcm_sha256=H(mixed),common_gain=gain,canonical_low15_words=codes,raw_flagged_words=raw_words,known_flag_mask=validity,canonical_low15_sha256=H(can),raw_flagged_sha256=H(flagged),selected_frames=len(codes),known_constructed_tail=dominant,unknown=len(codes)-dominant,frame_evidence=details,native_events=events(binary,mixed),confirmed_hits=0,product_qualified=False))
    check(not output.exists(),'new output only')
    output.write_text(json.dumps(res,ensure_ascii=False,sort_keys=True,indent=2)+'\n')
    print(json.dumps({'source_recordings':1,'native_events':len(res['original_events']),'rooms':[dict(room=o['room'],frames=o['selected_frames'],controlled_tail=o['known_constructed_tail'],unknown=o['unknown'],native_rows=len(o['native_events'])) for o in res['observations']],'verified_hits':0},indent=2))

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true')
    p.add_argument('--source-root',type=Path);p.add_argument('--receipt',type=Path);p.add_argument('--output',type=Path)
    a=p.parse_args()
    if not a.run:p.print_help()
    elif not all((a.source_root,a.receipt,a.output)):p.error('explicit paths required')
    else:run(a.source_root,a.receipt,a.output)
