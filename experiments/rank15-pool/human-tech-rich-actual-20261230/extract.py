"""Recover exact source/segment/word/rate PCM and extract shape in RAM. No raw saved."""
from pathlib import Path
import json,hashlib,subprocess
import numpy as np
import rank15_core as r
D=Path(__file__).resolve().parent;R=D.parent/'held-recovery';H=lambda b:hashlib.sha256(b).hexdigest()
PINS={'prior.json':'544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7','new.json':'bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1'}
for p,h in PINS.items():assert H((R/p).read_bytes())==h
prior=json.loads((R/'prior.json').read_text());new=json.loads((R/'new.json').read_text())
h=[x for x in prior['hints'] if x['split']=='TRAIN']+[x for x in new['hints'] if x['split']=='TRAIN_HINT']
sources=[x for x in prior['sources']+new['sources'] if x['split'] in ('TRAIN','TRAIN_HINT')]
assert len(h)==201 and set(x['source']for x in sources)=={'fex','xous','asahi','zen','build','manufacture'}
def shape(pcm):
 x=np.frombuffer(pcm,dtype='<i2').astype(float)/32768
 frames=np.array([x[o:o+320]for o in range(0,len(x)-320+1,160)])
 if not len(frames):raise ValueError('short waveform')
 power=np.abs(np.fft.rfft(frames*np.hanning(320),n=512,axis=1))**2;f=np.fft.rfftfreq(512,1/16000);edges=np.geomspace(180,7900,17)
 bs=np.stack([power[:,(f>=a)&(f<b)].sum(axis=1)for a,b in zip(edges[:-1],edges[1:])],axis=1)
 db=10*np.log10(np.maximum(bs,1e-12));centered=np.clip(db-db.mean(axis=1,keepdims=True),-24,24)
 at=np.linspace(0,len(centered)-1,24)
 return np.rint(np.stack([np.interp(at,np.arange(len(centered)),centered[:,j])for j in range(16)],axis=1)*2).astype(np.int8)
def ff(*args,input=None):return subprocess.run(['ffmpeg','-nostdin','-v','error',*args],input=input,capture_output=True,check=True,timeout=60).stdout
features={};rows=[]
for s in sources:
 n=s['source'];audio=D/(n+'.mp3');assert H(audio.read_bytes())==s['audio_sha']
 off=s.get('segment_offset',180);seconds=s['excerpt_samples']/16000
 pcm=ff('-ss',str(off),'-i',str(audio),'-t',str(int(seconds)),'-ac','1','-ar','16000','-f','s16le','pipe:1')
 assert len(pcm)==s['excerpt_samples']*2 and H(pcm)==s['excerpt_pcm_sha'],(n,off,H(pcm),s['excerpt_pcm_sha'])
 group=[x for x in h if x['source']==n and x['start_ms']>=1000*off and x['end_ms']<=1000*(off+seconds)]
 for x in group:
  start=round((x['start_ms']-1000*off)*16);end=round((x['end_ms']-1000*off)*16);clip=pcm[start*2:end*2]
  for o in x['observations']:
   rate=o['rate'];q=clip if rate==1 else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1',input=clip)
   assert len(q)//2==o['samples'] and H(q)==o['pcm_sha'],(n,off,rate,H(q),o['pcm_sha'])
   codes=r.sketch(q) if len(q)>=1024 else []
   assert codes==o['codes'] and H(r.pack_codes(codes))==o['rank_sha']
   assert o['pcm_sha'] not in features
   f=shape(q);features[o['pcm_sha']]=f
   rows.append(dict(source_group=n,rate=rate,pcm_sha=o['pcm_sha'],feature_sha=H(f.tobytes()),feature_count=f.size))
 print('segment verified',n,off,len(group),flush=True)
assert len(features)==603 and len(rows)==603
# Retain a private temporary numeric feature cache for scoring, not included in public proof.
np.savez_compressed(D/'private-shape.npz',**features)
proof=dict(actual_features=603,source_groups=6,original_intervals=201,all_source_segment_pcm_rank_verified=True,shape_format='24x16 int8 ×2 dB, no raw',cache_sha=H((D/'private-shape.npz').read_bytes()),counts={n:sum(x['source_group']==n for x in rows)for n in sorted(set(x['source_group']for x in rows))})
(D/'feature-proof.json').write_text(json.dumps(proof,indent=2)+'\n');print(proof)
