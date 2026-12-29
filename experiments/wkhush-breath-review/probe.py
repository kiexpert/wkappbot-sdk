import argparse,hashlib
import numpy as np,pathlib,subprocess,json,wave
from scipy.signal import butter,sosfilt
parser=argparse.ArgumentParser(description="Research-only causal contrast-gain probe; no production edit or database writes.")
parser.add_argument("--cli",type=pathlib.Path,required=True)
parser.add_argument("--input-dir",type=pathlib.Path,required=True)
parser.add_argument("--output",type=pathlib.Path,required=True)
parser.add_argument("--dynamics",action="store_true")
parser.add_argument("--stress",action="store_true")
args=parser.parse_args()
D=args.input_dir.resolve(strict=True);B=args.cli.resolve(strict=True);
if args.output.exists():raise SystemExit("refuse overwrite output")
if hashlib.sha256(B.read_bytes()).hexdigest()!="a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b":raise SystemExit("unexpected CLI binary; use pinned build")
fs=16000;nfft=512;hop=160;f=np.fft.rfftfreq(nfft,1/fs);win=np.hanning(nfft);edges=np.arange(300,3700,200);bins=np.array([(f>=a)&(f<a+200) for a in edges]);m=np.c_[np.ones(len(edges)),np.log(edges+100)];P=np.eye(len(edges))-m@np.linalg.pinv(m)
def selective(x,attenuate=False):
 # Offline causal feature calculation: uses only complete preceding frames.
 a=np.pad(x,(nfft,0));frames=np.lib.stride_tricks.sliding_window_view(a,nfft)[::hop];pw=abs(np.fft.rfft(frames*win))**2;band=pw@bins.T
 avg=np.array([band[max(0,k-4):k+1].mean(0) for k in range(len(band))]);res=10*np.log10(avg+1e-13)@P; contrast=np.sqrt((res**2).mean(1)); dynamics=np.r_[np.zeros(10),np.sqrt(((res[10:]-res[:-10])**2).mean(1))] if len(res)>=10 else np.zeros(len(res));level=np.sqrt((frames*frames).mean(1)); low=np.clip((-20*np.log10(np.maximum(level,1e-9))-42)/12,0,1); gate=np.clip((contrast-2.)/1.,0,1); gate=gate*np.clip((dynamics-2.8)/1.2,0,1) if args.dynamics else gate; g=1+low*(10**(.6)-1)*gate
 if attenuate:g-=low*.75*(1-gate)
 # Sample-and-hold on prior window; 160 sample ramp avoids discontinuity.
 output=x.copy();prev=1.
 for i in range((len(x)+hop-1)//hop):
  sl=slice(i*hop,min((i+1)*hop,len(x)));count=sl.stop-sl.start;output[sl]*=np.linspace(prev,g[i],count,endpoint=False);prev=g[i]
 return output
def run(x,cfg='lattice5_echo_on'):
 raw=np.clip(np.rint(x*32768),-32768,32767).astype('<i2').tobytes(); p=subprocess.run([str(B),'--shorthand','--jsonl','--phase0','--stdin','--fast','--tempo-adapt','--config',cfg],input=raw,capture_output=True,check=True,timeout=5);e=[json.loads(a) for a in p.stdout.splitlines()];return {'active':sum(a['kind']=='syllable' and a['status']=='active' for a in e),'rejected':sum(a['kind']=='rejected' for a in e),'clipped':int(np.count_nonzero(abs(x)>=1))}
def arms(x):return {'original':x,'gain12':x*10**.6,'contrast_gain':selective(x),'contrast_gain_cut':selective(x,True)}

if args.stress:
    rng=np.random.default_rng(90601229);n=fs*3;t=np.arange(n)/fs;rows=[]
    for i in range(30):
     w=rng.normal(size=n); z=np.zeros(n)
     for freq,q in [(500+i*29,8),(1400+i*11,12),(2400+i*9,14)]:
      bw=freq/q; z+=sosfilt(butter(2,[freq-bw/2,freq+bw/2],btype='bandpass',fs=fs,output='sos'),w)
     env=.2+.8*np.maximum(0,np.sin(2*np.pi*(2+i%5)*t));wind=sosfilt(butter(2,250,fs=fs,output='sos'),w)
     for kind,x in [('resonant_steady',z),('resonant_pulsed',z*env),('wind_pulsed',wind*env),('harmonic_buzz',np.sin(2*np.pi*(100+i*3)*t)*env)]:
      x=x/(np.sqrt(np.mean(x*x))+1e-12)*10**((-67+i%5*3)/20)
      for arm,y in arms(x).items():rows.append(dict(i=i,kind=kind,arm=arm,**run(y)))
    for kind in sorted({r['kind'] for r in rows}):
     print(kind,[(a,sum(r['active']>0 for r in rows if r['arm']==a and r['kind']==kind)) for a in ['original','gain12','contrast_gain','contrast_gain_cut']])
    args.output.write_text(json.dumps(rows,indent=2))
else:
    rows=[]
    files=sorted(D.glob('*.wav'))
    expected={f'{i}-{m}.wav' for i in ['S0075','S0128','S0140','S0218'] for m in ['normal','whisper']}
    if {p.name for p in files}!=expected:raise SystemExit('expected 8 dedicated demo WAVs')
    manifest=json.loads((pathlib.Path(__file__).resolve().parent/'inputs.json').read_text())
    for p in files:
        if hashlib.sha256(p.read_bytes()).hexdigest()!=manifest['wav_sha256'][p.name]:raise SystemExit('demo WAV hash mismatch: '+p.name)
    for p in files:
     with wave.open(str(p)) as w:
       if (w.getnchannels(),w.getsampwidth(),w.getframerate())!=(1,2,16000):raise SystemExit('expected mono PCM16/16k')
       x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(float)/32768
     for arm,y in arms(x).items():
      for cfg in ['lattice5_echo_on','baseline_echo_on']:rows.append(dict(id=p.stem,mode=p.stem.split('-')[1],arm=arm,config=cfg,**run(y,cfg)))
    rng=np.random.default_rng(20261229);n=fs*3;t=np.arange(n)/fs;sos=butter(3,[300,5000],btype='bandpass',fs=fs,output='sos');noise=[]
    for i in range(20):
     w=rng.normal(size=n);air=sosfilt(sos,w);lp=sosfilt(butter(2,250,fs=fs,output='sos'),w);env=.2+.8*np.maximum(0,np.sin(2*np.pi*(2+i%5)*t))
     for kind,sig in [('white',w),('wind',lp),('band_air',air),('pulsed_air',air*env)]:
      sig=sig/np.sqrt(np.mean(sig*sig))*10**((-67+i%5*3)/20)
      for arm,y in arms(sig).items():noise.append(dict(id=i,kind=kind,arm=arm,**run(y)))
    for cfg in ['lattice5_echo_on','baseline_echo_on']:
     for mode in ['normal','whisper']:
      for a in ['original','gain12','contrast_gain','contrast_gain_cut']:
       r=[x for x in rows if (x['config'],x['mode'],x['arm'])==(cfg,mode,a)];print(cfg,mode,a,sum(x['active'] for x in r),[x['active'] for x in r])
    for kind in ['white','wind','band_air','pulsed_air']:
     for a in ['original','gain12','contrast_gain','contrast_gain_cut']:
      r=[x for x in noise if (x['kind'],x['arm'])==(kind,a)];print(kind,a,sum(x['active']>0 for x in r),sum(x['active'] for x in r))
    args.output.write_text(json.dumps(dict(rows=rows,noise=noise),indent=2))
