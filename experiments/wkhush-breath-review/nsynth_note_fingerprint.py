"""Test pitch-disjoint instrument patch retrieval on single isolated NSynth notes (CC BY 4.0)."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python nsynth_note_fingerprint.py --data FILE --out FILE")
    raise SystemExit(0)
import argparse, pathlib, hashlib, json, collections, time
import numpy as np, pyarrow.parquet as pq
from scipy.signal import find_peaks
from instrument_fingerprint import features,cos,shift_score
FS=16000
def pitch_estimate(x):
 # No use of pitch annotation in this estimator. Max-energy 200 ms, FFT autocorrelation.
 n=3200; j=max(range(0,len(x)-n+1,1600),key=lambda j:np.mean(x[j:j+n]**2));z=x[j:j+n];z=z-z.mean();q=np.fft.rfft(z,n=8192);ac=np.fft.irfft(abs(q)**2)[:600];ac/=max(ac[0],1e-12)
 peaks=find_peaks(ac[15:400])[0]+15
 if len(peaks)==0:return 0.
 good=peaks[ac[peaks]>=max(.35,.88*np.max(ac[peaks]))]
 if len(good)==0:return 0.
 i=int(good[0]);d=ac[i-1]-2*ac[i]+ac[i+1];delta=.5*(ac[i-1]-ac[i+1])/d if d else 0
 return FS/(i+np.clip(delta,-.5,.5))
def harmonic_features(x,f0):
 # Fixed relative harmonic number, not absolute frequency. Normalize each spectral envelope.
 if f0<=0:return np.zeros(24)
 n=2048;frames=np.stack([x[j:j+n] for j in range(0,len(x)-n+1,1024)]);energy=np.mean(frames**2,axis=1)
 p=abs(np.fft.rfft(frames*np.hanning(n),n=4096))**2;good=energy>=np.max(energy)*.05
 p=np.mean(p[good],axis=0);f=np.fft.rfftfreq(4096,1/FS)
 bands=[]
 for k in range(1,25):
  hz=k*f0
  if hz>7000:bands.append(0.);continue
  w=max(6.,f0*.10)
  bands.append(np.sum(p[np.abs(f-hz)<=w]))
 q=np.array(bands);return np.log1p(1000*q/max(1e-12,q.sum()))
def envelope(x):
 z=np.reshape(x[:(len(x)//160)*160],(-1,160));r=np.sqrt(np.mean(z*z,axis=1));r/=max(np.max(r),1e-12)
 # Attack/decay timing independent of absolute note or amplitude.
 spans=[(0,2),(2,5),(5,10),(10,20),(20,40),(40,80),(80,160),(160,240),(240,300),(300,400)]
 return np.array([np.mean(r[a:b]) for a,b in spans]+[float(np.argmax(r))/len(r),float(np.mean(r>.1))])
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--data',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
 if a.out.exists():raise SystemExit('refuse overwrite')
 assert sha(a.data)=='68ad599a7f64541843e55d6f304ab03c0ac1cfa70107718e28d44eda4b0650e5'
 q=pq.ParquetFile(a.data);meta=q.read(columns=['instrument_str','instrument_family_str','instrument_source_str','pitch','velocity','note_str']).to_pylist()
 g=collections.defaultdict(dict)
 for i,m in enumerate(meta):
  if m['instrument_source_str']!='acoustic' or m['instrument_family_str']=='vocal' or not 36<=m['pitch']<=83 or m['velocity'] not in (75,100):continue
  k=m['instrument_str'];pitch=m['pitch'];old=g[k].get(pitch)
  if old is None or m['velocity']==75 and meta[old]['velocity']!=75:g[k][pitch]=i
 g={k:v for k,v in g.items() if sum(n<60 for n in v)>=3 and sum(n>=60 for n in v)>=5}
 wanted={i for v in g.values() for i in v.values()};print('eligible instruments',len(g),'notes',len(wanted),flush=True)
 items=[];idx=0
 for batch in q.iter_batches(batch_size=16,columns=['audio']):
  for j in range(len(batch)):
   i=idx+j
   if i not in wanted:continue
   a0=batch.column(0)[j].as_py();x=np.array(a0['array'],dtype=float)
   assert len(x)==64000 and a0['sampling_rate']==FS
   m=meta[i];f0=pitch_estimate(x);true=440*2**((m['pitch']-69)/12)
   v=features(x);h=harmonic_features(x,f0);oracle=harmonic_features(x,true);env=envelope(x)
   items.append(dict(id=m['instrument_str'],family=m['instrument_family_str'],pitch=m['pitch'],velocity=m['velocity'],note=m['note_str'],f0=f0,pitch_error_semitones=12*np.log2(f0/true) if f0>0 else None,v=v,h=h,oracle=oracle,env=env))
  idx+=len(batch)
 train=[r for r in items if r['pitch']<60];test=[r for r in items if r['pitch']>=60];assert not {r['note'] for r in train}&{r['note'] for r in test}
 def scale(k):return np.maximum(np.std([r[k] for r in train],axis=0),.1)
 se=scale('env');sh=scale('h');so=scale('oracle')
 out=[]
 for r in test:
  modes={m:{} for m in ['absolute','shift_aligned','harmonic','envelope','hybrid','oracle_hybrid']}
  for t in train:
   va,vt=r['v'],t['v'];a1=cos(va[0],vt[0]);s=shift_score(va[0],vt[0]);h=-np.mean(((r['h']-t['h'])/sh)**2);env=-np.mean(((r['env']-t['env'])/se)**2);o=-np.mean(((r['oracle']-t['oracle'])/so)**2)
   scores=[a1,s,h,env,.35*s+.4*h+.25*env,.35*s+.4*o+.25*env]
   for mode,score in zip(modes,scores):modes[mode][t['id']]=max(modes[mode].get(t['id'],-1e10),float(score))
  row={k:r[k] for k in ['id','family','pitch','velocity','note','f0','pitch_error_semitones']}
  for m,s in modes.items():row[m]=max(s,key=s.get);row[m+'_rank']=1+sum(z>s[r['id']] for z in s.values())
  out.append(row)
 keys=list(modes)
 for k in keys:print(k,sum(r[k]==r['id'] for r in out),len(out),'top3',sum(r[k+'_rank']<=3 for r in out),flush=True)
 print('F0 within semitone',sum(r['pitch_error_semitones'] is not None and abs(r['pitch_error_semitones'])<=1 for r in out),len(out))
 a.out.write_text(json.dumps(dict(source='jg583/NSynth test parquet 5ba57c8114d9d4d7cf076c4cb3c8f508f105fca8; Google Magenta CC BY 4.0',enrollment=len(train),query=len(test),instruments=len(g),rows=out,scope='Instrument sample patch retrieval, enrollment pitches36–59 and query60–83. Metadata pitch used only to partition/evaluate and oracle diagnostic; main harmonic arm estimates F0. Do not claim physical instrument serial number recognition. No music sequences, audio, or templates exported.'),indent=2))
if __name__=='__main__':main()
