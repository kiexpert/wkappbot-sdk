import argparse
import numpy as np,pathlib,subprocess,json,wave,csv,hashlib
from scipy.signal import butter,sosfilt
parser=argparse.ArgumentParser(description="Research only: real breath negative control in pinned WkHush CLI")
parser.add_argument('--cli',type=pathlib.Path,required=True);parser.add_argument('--input-dir',type=pathlib.Path,required=True);parser.add_argument('--output',type=pathlib.Path,required=True);parser.add_argument('--speech-dir',type=pathlib.Path);parser.add_argument('--instrument-proxy',action='store_true');args=parser.parse_args()
D=args.input_dir.resolve(strict=True);B=args.cli.resolve(strict=True)
if hashlib.sha256(B.read_bytes()).hexdigest()!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned CLI required')
if args.output.exists():raise SystemExit('refuse overwrite')
fs=16000;nfft=512;hop=160;f=np.fft.rfftfreq(nfft,1/fs);win=np.hanning(nfft);edges=np.arange(300,3700,200);bins=np.array([(f>=a)&(f<a+200) for a in edges]);m=np.c_[np.ones(len(edges)),np.log(edges+100)];P=np.eye(len(edges))-m@np.linalg.pinv(m)
def selective(x,attenuate=False):
 # Offline causal feature calculation: uses only complete preceding frames.
 a=np.pad(x,(nfft,0));frames=np.lib.stride_tricks.sliding_window_view(a,nfft)[::hop];pw=abs(np.fft.rfft(frames*win))**2;band=pw@bins.T
 avg=np.array([band[max(0,k-4):k+1].mean(0) for k in range(len(band))]);res=10*np.log10(avg+1e-13)@P; contrast=np.sqrt((res**2).mean(1)); dynamics=np.r_[np.zeros(10),np.sqrt(((res[10:]-res[:-10])**2).mean(1))] if len(res)>=10 else np.zeros(len(res));level=np.sqrt((frames*frames).mean(1)); low=np.clip((-20*np.log10(np.maximum(level,1e-9))-42)/12,0,1); gate=np.clip((contrast-2.)/1.,0,1)*np.clip((dynamics-2.8)/1.2,0,1); g=1+low*(10**(.6)-1)*gate
 if attenuate:g-=low*.75*(1-gate)
 # Sample-and-hold on prior window; 160 sample ramp avoids discontinuity.
 output=x.copy();prev=1.
 for i in range((len(x)+hop-1)//hop):
  sl=slice(i*hop,min((i+1)*hop,len(x)));count=sl.stop-sl.start;output[sl]*=np.linspace(prev,g[i],count,endpoint=False);prev=g[i]
 return output
def run(x,cfg='lattice5_echo_on'):
 raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes(); p=subprocess.run([str(B),'--shorthand','--jsonl','--phase0','--stdin','--fast','--tempo-adapt','--config',cfg],input=raw,capture_output=True,check=True,timeout=5);e=[json.loads(a) for a in p.stdout.splitlines()];return {'active':sum(a['kind']=='syllable' and a['status']=='active' for a in e),'rejected':sum(a['kind']=='rejected' for a in e),'clipped':int(np.count_nonzero(abs(x)>=1))}
def arms(x):return {'original':x,'gain12':x*10**.6,'contrast_gain':selective(x),'contrast_gain_cut':selective(x,True)}


if args.instrument_proxy:
 rng=np.random.default_rng(20261230);rows=[];t=np.arange(16000*2)/16000
 for i in range(20):
  f0=180+17*i; phases=rng.uniform(0,2*np.pi,5); harmonics=sum(np.sin(2*np.pi*f0*k*t+phases[k-1])/k for k in range(1,6)); burst=np.zeros_like(t);
  for begin in [.2,.65,1.15]:
   d=t-begin;mask=d>=0;burst[mask]+=np.exp(-d[mask]*9)*np.sin(2*np.pi*f0*d[mask])
  w=rng.standard_normal(len(t));pipe=sosfilt(butter(2,[f0,3*f0],btype='bandpass',fs=16000,output='sos'),w);env=(.2+.8*np.maximum(0,np.sin(2*np.pi*3*t)))
  for kind,x in [('steady_harmonic',harmonics),('single_pitch_pulse',burst),('bow_like_modulated',harmonics*env),('air_resonance',pipe*env)]:
   x=x/max(1e-10,np.sqrt(np.mean(x*x)))*10**((-48+3*(i%5))/20)
   for arm,y in [('original',x),('dynamic_cut',selective(x,True))]:rows.append(dict(id=i,kind=kind,arm=arm,**run(y)))
 for k in sorted(set(r['kind'] for r in rows)):
  print(k,[(a,sum(r['active']>0 for r in rows if r['kind']==k and r['arm']==a),sum(r['active'] for r in rows if r['kind']==k and r['arm']==a)) for a in ['original','dynamic_cut']])
 args.output.write_text(json.dumps(rows,indent=2))
else:
 def events(x):
  raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes(); p=subprocess.run([str(B),'--shorthand','--jsonl','--phase0','--stdin','--fast','--tempo-adapt','--config','lattice5_echo_on'],input=raw,capture_output=True,check=True,timeout=5);return [json.loads(l) for l in p.stdout.splitlines() if b'"status":"active"' in l and b'"kind":"syllable"' in l]
 def shape(x):
  a=np.pad(x,(512,0));frames=np.lib.stride_tricks.sliding_window_view(a,512)[::160];pw=abs(np.fft.rfft(frames*win))**2;band=pw@bins.T;avg=np.array([band[max(0,k-4):k+1].mean(0) for k in range(len(band))]);z=10*np.log10(avg+1e-13)@P; dynamics=np.r_[np.zeros(10),np.sqrt(((z[10:]-z[:-10])**2).mean(1))];power=(frames*frames).mean(1);valid=(power>power.max()*.01);valid=valid & np.r_[np.zeros(10,dtype=bool),valid[:-10]];return dynamics,valid
 rows=[]
 if args.speech_dir is None:raise SystemExit('--speech-dir is required')
 manifest=json.loads((pathlib.Path(__file__).resolve().parent/'respiration-inputs.json').read_text()); breath={pathlib.Path(r['path']).stem+'.pcm':r['pcm_sha256'] for r in manifest}; speech=json.loads((pathlib.Path(__file__).resolve().parent/'inputs.json').read_text())['wav_sha256']
 inputs=sorted(D.glob('*.pcm'))+sorted(args.speech_dir.glob('*.wav'))
 if {p.name for p in inputs}!=set(breath)|set(speech):raise SystemExit('unexpected fixture files')
 for p in inputs:
  if hashlib.sha256(p.read_bytes()).hexdigest()!=(breath if p.suffix=='.pcm' else speech)[p.name]:raise SystemExit('input hash mismatch')
  if p.suffix=='.pcm':x=np.frombuffer(p.read_bytes(),dtype='<i2').astype(float)/32768; mode='breath'
  else:
   with wave.open(str(p)) as w:x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(float)/32768
   mode=p.stem.split('-')[1]
  dyn,valid=shape(x)
  for arm,y in [('original',x),('dynamic_cut',selective(x,True))]:
   for e in events(y):
    idx=min(len(dyn)-1,int(e['ts_ms']/10));lo=max(0,idx-10);v=dyn[lo:idx+1][valid[lo:idx+1]];rows.append(dict(id=p.stem,mode=mode,arm=arm,t=e['ts_ms'],count=len(v),med=float(np.median(v)) if len(v) else None,max=float(np.max(v)) if len(v) else None))
 for arm in ['original','dynamic_cut']:
  for mode in ['normal','whisper','breath']:
   a=[r for r in rows if (r['arm'],r['mode'])==(arm,mode)]; print(arm,mode,len(a),'unknown',sum(r['med'] is None for r in a),'median>=',[(t,sum(r['med'] is not None and r['med']>=t for r in a)) for t in [2.5,3,3.5,4,4.5]],'max>=',[(t,sum(r['max'] is not None and r['max']>=t for r in a)) for t in [3,3.5,4,4.5,5]])
 args.output.write_text(json.dumps(rows,indent=2))
