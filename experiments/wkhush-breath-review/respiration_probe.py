import argparse
import numpy as np,pathlib,subprocess,json,wave,csv,hashlib
from scipy.signal import butter,sosfilt
parser=argparse.ArgumentParser(description="Research only: real breath negative control in pinned WkHush CLI")
parser.add_argument('--cli',type=pathlib.Path,required=True);parser.add_argument('--input-dir',type=pathlib.Path,required=True);parser.add_argument('--output',type=pathlib.Path,required=True);args=parser.parse_args()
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

manifest=json.loads((pathlib.Path(__file__).resolve().parent/'respiration-inputs.json').read_text());files={pathlib.Path(r['path']).stem+'.pcm':r for r in manifest}; labels=files
if len(files)!=9:raise SystemExit('expect nine breath controls')
results=[]
for fn in sorted(files):
 p=D/fn; raw=p.read_bytes(); 
 if hashlib.sha256(raw).hexdigest()!=files[fn]['pcm_sha256']:raise SystemExit('bad PCM hash '+fn)
 x=np.frombuffer(raw,dtype='<i2').astype(float)/32768
 y=np.lib.stride_tricks.sliding_window_view(x,512)[::160];pow=abs(np.fft.rfft(y*win))**2;power=(y*y).mean(1);a=power>np.max(power)*.01;band=pow@bins.T;avg=np.array([band[max(0,k-4):k+1].mean(0) for k in range(len(band))]);z=10*np.log10(avg+1e-13)@P;contrast=np.sqrt((z*z).mean(1));dynamic=np.r_[np.zeros(10),np.sqrt(((z[10:]-z[:-10])**2).mean(1))];valid=a & np.r_[np.zeros(10,dtype=bool),a[:-10]];ratio=10*np.log10((pow[:,(f>=312)&(f<=3375)].sum(1)+1e-13)/(pow[:,f>3375].sum(1)+1e-13));centroid=(pow*f).sum(1)/np.maximum(1e-13,pow.sum(1));zcr=(np.diff(np.signbit(y),axis=1)).mean(1);res=dict(filename=p.name,dir=labels[fn]['airflow_type'],content=labels[fn]['content'],duration=len(x)/16000,rms_db=20*np.log10(np.sqrt(np.mean(x*x))),mid_high_db=float(np.median(ratio[a])),contrast=float(np.median(contrast[a])),shape_change=float(np.median(dynamic[valid])) if np.any(valid) else None,centroid_hz=float(np.median(centroid[a])),zcr=float(np.median(zcr[a])),arms={arm:run(w) for arm,w in arms(x).items()});results.append(res); print(p.stem.split('Physiological_')[-1].split('Airstreams_')[-1],res['dir'],*[round(res[k],2) for k in ['duration','rms_db','mid_high_db','contrast','centroid_hz','zcr']],res['shape_change'],[v['active'] for v in res['arms'].values()])
args.output.write_text(json.dumps(results,indent=2))
