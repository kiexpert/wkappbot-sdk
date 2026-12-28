import sys as _sys
from pathlib import Path as _Path
if __name__ == '__main__':
    if len(_sys.argv) != 2 or _sys.argv[1] != '--run':
        print('Usage: python SCRIPT --run (isolated scratch copy; public fixtures only)')
        raise SystemExit(0 if len(_sys.argv) == 1 or _sys.argv[1] in ('-h', '--help') else 2)
    if any((parent / '.git').is_file() or (parent / '.git' / 'HEAD').is_file()
           for parent in _Path(__file__).resolve().parents):
        print('Refusing to run in a Git checkout; copy the experiment to scratch first.')
        raise SystemExit(2)

import numpy as np, subprocess, pathlib, json
from scipy.signal import stft,istft
P=pathlib.Path(__file__).resolve().parent
def mono(f,at=0,t=14):
 b=subprocess.check_output(['ffmpeg','-v','error','-ss',str(at),'-i',str(P/f),'-t',str(t),'-ac','1','-ar','16000','-f','s16le','-'])
 x=np.frombuffer(b,'<i2').astype(float)/32768.;return x/(np.mean(x*x)**.5+1e-12)
def shift(x,lag):
 t=np.arange(len(x));return np.interp(t-lag,t,x,left=0,right=0)
def sd(a,b):
 a=a.astype(float);b=b.astype(float);a-=a.mean();b-=b.mean();s=b*np.dot(a,b)/(np.dot(b,b)+1e-12)
 return 10*np.log10((np.dot(s,s)+1e-12)/(np.dot(a-s,a-s)+1e-12))
def sep(x,target_lag,mode):
 # STFT phase difference; candidate directions are local TDOAs, not physical location.
 f,t,L=stft(x[:,0],fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
 _,_,R=stft(x[:,1],fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
 cross=L*np.conj(R);mag=abs(cross);phat=cross/(mag+1e-12)
 lags=np.arange(-7,8,.5)
 # Right channel delayed => L*conj(R) has positive phase.
 phases=np.exp(-2j*np.pi*f[:,None]*lags[None,:]/16000)
 weight=((f>=300)&(f<=6000)).astype(float)
 score=np.real((phat*weight[:,None]).T@phases)/(weight.sum()+1e-9)
 # Track two anonymous competing peaks with temporal continuity; avoid treating all spatial peaks as sources.
 track=[];prev=None;association=[]
 for i,tt in enumerate(t):
  tar=target_lag[min(int(tt*16000),len(target_lag)-1)]
  row=score[i].copy(); eligible=np.abs(lags-tar)>1.5
  # causal smooth scores
  if i:row=.65*row+.35*score[i-1]
  primary=int(np.argmax(np.where(eligible,row,-1e9)));
  other=eligible & (abs(lags-lags[primary])>=2)
  second=int(np.argmax(np.where(other,row,-1e9)))
  raw=np.array([lags[primary],lags[second]])
  if prev is None: prev=np.sort(raw)
  else:
   direct=np.sum(abs(raw-prev));flip=np.sum(abs(raw[::-1]-prev));raw=raw if direct<=flip else raw[::-1]
   # conservative motion rate clipping to avoid hopping between lobes
   prev=prev+np.clip(raw-prev,-.45,.45)
  track.append(prev.copy())
 tracks=np.array(track)
 p=np.angle(cross);phase=2*np.pi*f[:,None]/16000
 tar=np.interp(t,np.arange(len(target_lag))/16000,target_lag)
 target=np.abs(np.angle(np.exp(1j*(p-phase*tar[None,:]))))
 # Low freqs weakly informative, skip; high freqs ambiguous when phase wraps.
 tau=(f>=550)&(f<=4000)
 if mode=='fixed':
  g=.25+.75*np.exp(-.5*(target/.85)**2)
 else:
  d1=np.abs(np.angle(np.exp(1j*(p-phase*tracks[:,0][None,:]))))
  d2=np.abs(np.angle(np.exp(1j*(p-phase*tracks[:,1][None,:]))))
  # Only attenuate bins better explained by a non-target TDOA; avoid hard cancellation.
  dn=np.minimum(d1,d2)
  margin=target-dn
  g=1-.70*np.clip(margin/.9,0,1)*np.clip((target-.20)/.5,0,1)
 g[~tau,:]=1
 # align right to target direction before the soft mask, inverse phase rotation
 aligned=(L+R*np.exp(1j*phase*tar[None,:]))*.5
 _,y=istft(aligned*g,fs=16000,nperseg=512,noverlap=352,boundary=True)
 return y[:len(x)],tracks,t
rows=[]
for si,sf in enumerate(['whisper93.wav','ko1.wav']):
 s=mono(sf);n=len(s);u=np.arange(n)/16000
 for scenario in ['separate','crossing','coincident']:
  for seed in range(2):
   a=mono('road3.mp3',at=12+seed*20,t=14)[:n];b=mono('road2.ogg',at=40+seed*30,t=14)[:n]
   # exact hypothetical near target and vehicle angular lags (15 cm baseline max ~7 samples)
   target=.8*np.sin(.9*u)
   if scenario=='separate':na=-4.5-1.3*np.sin(u*.7);nb=4.8+1.2*np.sin(u*.9+.2)
   elif scenario=='crossing':na=6*np.sin(u*.5-.8);nb=-6*np.sin(u*.4+.2)
   else:na=target+.2*np.sin(u);nb=4.2+np.sin(u*.6)
   a=a*(.7+.3*np.sin(u*.6+.5));b=b*(.7+.3*np.cos(u*.7-.1))
   # target at center, noises at moving directions, preserve real source waveforms
   s2=np.stack([s,shift(s,target)],1)
   n2=np.stack([a+b,shift(a,na)+shift(b,nb)],1)
   for snr in [-5,0,5]:
    z=n2*(np.mean(s2*s2)**.5/np.mean(n2*n2)**.5)*10**(-snr/20);x=s2+z
    base=x.mean(1);truth=s2.mean(1)
    fixed,_,_=sep(x,target,'fixed');dyn,tr,tt=sep(x,target,'dynamic')
    n1=np.interp(tt,u,na);n2l=np.interp(tt,u,nb)
    actual=np.stack([n1,n2l],1)
    mae=np.minimum(np.sum(abs(tr-actual),axis=1),np.sum(abs(tr-actual[:,::-1]),axis=1))/2
    rows.append(dict(speech=sf,scenario=scenario,seed=seed,snr=snr,raw=sd(base,truth),fixed=sd(fixed,truth),tracked=sd(dyn,truth),lag_mae=float(np.mean(mae))))
(P/'track_aggregate.json').write_text(json.dumps(rows,indent=2))
for name in ['separate','crossing','coincident']:
 r=[x for x in rows if x['scenario']==name];print(name,len(r),'lag mae',round(float(np.median([x['lag_mae'] for x in r])),2), 'fixed gain',round(float(np.median([x['fixed']-x['raw'] for x in r])),2),'tracked gain',round(float(np.median([x['tracked']-x['raw'] for x in r])),2),'tracked positive',sum(x['tracked']>x['raw'] for x in r))
