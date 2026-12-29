"""Acoustic source fingerprint repeatability under synthetic pitch shift. Not instrument ID/class accuracy."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python instrument_fingerprint.py --folder DIR [--folder DIR ...] --out FILE")
    raise SystemExit(0)
import argparse, pathlib,json, numpy as np
from karaoke_stress import ff,pcm,sha
from instrument_rank import load_music
FS=16000; N=2048; HOP=512; F=np.fft.rfftfreq(N,1/FS)
# 24 bins/octave: log frequency moves linearly with transposition.
CENT=80*2**(np.arange(145)/24)
B=np.array([np.maximum(0,1-np.abs(np.log2(np.maximum(F,1)/c)*24)) for c in CENT]); B/=np.maximum(1e-12,B.sum(1,keepdims=True))
def features(x):
 z=np.lib.stride_tricks.sliding_window_view(np.pad(x,(N,0)),N)[::HOP]
 p=abs(np.fft.rfft(z*np.hanning(N)))**2
 a=p@B.T+1e-12; floor=np.max(a,axis=1,keepdims=True)*1e-5; a=10*np.log10(np.maximum(a,floor))
 # Relative shape normalized per frame, excludes absolute amplitude.
 a-=a.mean(1,keepdims=True)
 env=np.median(a,axis=0);env-=env.mean()
 # Shift-invariant centered autocorrelation over interval steps.
 u=a[:,12:-12].copy();u-=u.mean(1,keepdims=True)
 ac=np.array([np.mean(u[:,:-k]*u[:,k:])/max(1e-9,np.mean(u*u)) for k in range(1,49)])
 # Relative spectral motion independent of absolute pitch (not mathematically exact at edges).
 flux=np.sqrt(np.mean(np.diff(a,axis=0)**2,axis=1)); shape=np.sqrt(np.mean(a*a,axis=1))
 texture=np.r_[np.percentile(flux,[10,50,90]),np.percentile(shape,[10,50,90])]
 return env,ac,texture
def pitch(x,semitones):
 if not semitones:return x
 ratio=2**(semitones/12)
 # Resample changes pitch and duration; atempo restores approximate original duration.
 filt=f'asetrate={round(FS*ratio)},aresample={FS},atempo={1/ratio:.12f}'
 return np.frombuffer(ff(pcm(x),['-f','s16le','-ar',str(FS),'-ac','1','-i','pipe:0','-af',filt,'-f','s16le','pipe:1']),'<i2').astype(float)/32768
def cos(a,b):
 return float(np.dot(a,b)/max(1e-12,np.linalg.norm(a)*np.linalg.norm(b)))
def shift_score(a,b):
 # Fixed 24 bins/oct; compare matching common band interior up to 7 semitones.
 return max(cos(a[16:-16],b[16+d:len(b)-16+d]) for d in range(-14,15))
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--folder',type=pathlib.Path,action='append',required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 src={}
 for folder in a.folder:src.update(load_music(folder))
 src={k:v for k,v in src.items() if k in ('piano','trio','reitz','band','tango')}
 assert len(src)==5
 train={};tests=[];duration=4*FS
 # Five disjoint template windows near first half, five test windows ≥60s. No PCM or features saved.
 for k,x in src.items():
  train[k]=[features(x[t*FS:t*FS+duration]) for t in (10,20,30,40,50)]
  for t in (65,75,85,95,105):
   clip=x[t*FS:t*FS+duration];assert len(clip)==duration
   for n in (0,-7,-4,4,7):tests.append((k,t,n,features(pitch(clip,n))))
 templates={k:[np.mean([v[i] for v in vs],axis=0) for i in range(3)] for k,vs in train.items()}
 std=np.std([x[2] for v in train.values() for x in v],axis=0);std=np.maximum(std,.2)
 out=[]
 for k,t,n,v in tests:
  modes={
  'absolute':{j:cos(v[0],q[0]) for j,q in templates.items()},
  'shift_aligned':{j:shift_score(v[0],q[0]) for j,q in templates.items()},
  'interval_autocorr':{j:cos(v[1],q[1]) for j,q in templates.items()},
  'hybrid':{j:.6*shift_score(v[0],q[0])+.3*cos(v[1],q[1])-.1*np.mean(((v[2]-q[2])/std)**2) for j,q in templates.items()}}
  row=dict(id=k,start=t,semitones=n)
  for m,scores in modes.items():
   row[m]=max(scores,key=scores.get);row[m+'_margin']=scores[k]-max(z for j,z in scores.items() if j!=k)
  out.append(row)
 for n in (0,-7,-4,4,7):
  rows=[v for v in out if v['semitones']==n]; print(n,[(m,sum(v[m]==v['id'] for v in rows),len(rows)) for m in ('absolute','shift_aligned','interval_autocorr','hybrid')],flush=True)
 # Do not record source templates or audio.
 a.out.write_text(json.dumps(dict(rows=out,scope='Disjoint windows within five fixed public-domain recordings. Synthetic global pitch shift; not actual instrument-class identification, no speaker biometrics. No audio or templates saved.'),indent=2))
if __name__=='__main__':main()
