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

import ctypes as C, numpy as np, subprocess, json, pathlib, hashlib
from scipy.signal import stft, istft
P=pathlib.Path(__file__).resolve().parent
lib=C.CDLL(str(P/'whispercpp/build/bin/libwhisper.so'))
class Params(C.Structure):
    _fields_=[('n_threads',C.c_int),('use_gpu',C.c_bool),('gpu_device',C.c_int)]
lib.whisper_vad_init_from_file_with_params.argtypes=[C.c_char_p,Params]; lib.whisper_vad_init_from_file_with_params.restype=C.c_void_p
lib.whisper_vad_reset_state.argtypes=[C.c_void_p]
lib.whisper_vad_free.argtypes=[C.c_void_p]
lib.whisper_vad_detect_speech_no_reset.argtypes=[C.c_void_p,C.POINTER(C.c_float),C.c_int];lib.whisper_vad_detect_speech_no_reset.restype=C.c_bool
lib.whisper_vad_n_probs.argtypes=[C.c_void_p];lib.whisper_vad_n_probs.restype=C.c_int
lib.whisper_vad_probs.argtypes=[C.c_void_p];lib.whisper_vad_probs.restype=C.POINTER(C.c_float)
CB=C.CFUNCTYPE(None,C.c_int,C.c_char_p,C.c_void_p)
mute=CB(lambda *x:None)
lib.whisper_log_set.argtypes=[CB,C.c_void_p];lib.whisper_log_set(mute,None)
model=P/'vad.bin'
assert hashlib.sha256(model.read_bytes()).hexdigest()=='2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987'
ctx=lib.whisper_vad_init_from_file_with_params(str(model).encode(),Params(1,False,0));assert ctx
def pcm(name):
    b=subprocess.check_output(['ffmpeg','-v','error','-i',str(P/name),'-ac','1','-ar','16000','-f','s16le','-'])
    return np.frombuffer(b,'<i2').astype(np.float32)/32768
def normalize(x, rms=.032):
    return x*(rms/(np.mean(x*x)**.5+1e-12))
def loop(x, length, fade=1600):
    y=x.copy()
    while len(y)<length:
        w=np.linspace(0,1,fade,endpoint=False,dtype=np.float32)
        y=np.concatenate([y[:-fade],y[-fade:]*(1-w)+x[:fade]*w,x[fade:]])
    return y[:length]
def quant(x):
    return (np.clip(x*32768,-32768,32767).round().astype(np.int16).astype(np.float32)/32768)
def suppression(x):
    # Independent, explicitly known fan-only prefix in the generated experiment.
    # Causal profile (first 2 seconds), soft spectral gain; not an automatic real-world gate.
    _,t,z=stft(x,fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
    psd=abs(z)**2; noise=np.median(psd[:,(t>.05)&(t<1.95)],axis=1,keepdims=True)
    g=np.sqrt(np.clip(1-1.15*noise/(psd+1e-12),.12**2,1))
    _,y=istft(z*g,fs=16000,nperseg=512,noverlap=352,boundary=True)
    return quant(y[:len(x)].astype(np.float32))
def detect(x, threshold=.5):
    lib.whisper_vad_reset_state(ctx)
    x=quant(x); x=np.pad(x,(0,(-len(x))%320))
    buf=np.zeros(512,dtype=np.float32);used=0;last=False; frames=[]
    for j in range(0,len(x),320):
        frame=x[j:j+320];take=min(320,512-used);buf[used:used+take]=frame[:take];used+=take
        if used==512:
            assert lib.whisper_vad_detect_speech_no_reset(ctx,buf.ctypes.data_as(C.POINTER(C.c_float)),512)
            assert lib.whisper_vad_n_probs(ctx)==1
            last=lib.whisper_vad_probs(ctx)[0]>=threshold
            used=320-take;buf[:used]=frame[take:]
        frames.append(last)
    # Faithful endpoint lead/5 voiced/32 quiet/5 tail; 900 frame cap.
    endpoints=[];lead=0;start=None;voiced=quiet=0
    for i,v in enumerate(frames):
        if start is None:
            if not v:lead=min(10,lead+1);continue
            start=i-lead;voiced=quiet=0;lead=0
        if v:voiced+=1;quiet=0
        else:quiet+=1
        if quiet>=32 or i-start+1>=900:
            if voiced>=5:endpoints.append((start*320,(i+1-max(0,quiet-5))*320))
            start=None;voiced=quiet=0
    return endpoints, frames
def stats(x,start,stop):
    e,f=detect(x); covered=sum(max(0,min(b,stop)-max(a,start)) for a,b in e)
    return {'endpoints':len(e),'coverage_pct':round(100*covered/max(1,stop-start),2),'voiced_frames':sum(f),'outside_ms':round(sum(b-a-max(0,min(b,stop)-max(a,start)) for a,b in e)/16)}
from scipy.signal import sosfilt, butter
def stereo(name,start,duration):
    b=subprocess.check_output(['ffmpeg','-v','error','-ss',str(start),'-i',str(P/name),'-t',str(duration),'-ac','2','-ar','16000','-f','s16le','-'])
    return np.frombuffer(b,'<i2').astype(np.float32).reshape(-1,2)/32768
def spatial(x):
    # Mid/side with causal baseline estimated from known noise-only prefix, soft suppression.
    m=x.mean(axis=1); d=(x[:,0]-x[:,1])*.5
    f,t,z=stft(m,fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
    _,_,side=stft(d,fs=16000,nperseg=512,noverlap=352,boundary='zeros',padded=True)
    p=abs(z)**2; q=abs(side)**2
    lead=(t>.05)&(t<1.95)
    mn=np.median(p[:,lead],axis=1,keepdims=True); sn=np.median(q[:,lead],axis=1,keepdims=True)
    # Side-to-mid noise transfer capped, tempered and blended with conservative baseline.
    ratio=np.clip(mn/(sn+1e-12),.1,4.)
    smooth=q.copy()
    for i in range(1,smooth.shape[1]): smooth[:,i]=.85*smooth[:,i-1]+.15*smooth[:,i]
    est=.35*mn+.65*ratio*smooth
    gain=np.sqrt(np.clip(1-.9*est/(p+1e-12),.25**2,1))
    _,y=istft(z*gain,fs=16000,nperseg=512,noverlap=352,boundary=True)
    return quant(y[:len(m)].astype(np.float32))
def sisdr(estimate,truth):
    a=estimate.astype(np.float64);b=truth.astype(np.float64);a-=a.mean();b-=b.mean();s=b*np.dot(a,b)/(np.dot(b,b)+1e-12)
    return 10*np.log10((np.dot(s,s)+1e-12)/(np.dot(a-s,a-s)+1e-12))
def metrics(y,truth,start,stop):
    q=stats(y,start,stop);q['si_sdr']=round(sisdr(y[start:stop],truth[start:stop]),3); return q
def shift(x,n):
    if n==0:return x.copy()
    return np.pad(x,(n,0))[:len(x)]
def mono_file_series(prefix,count):
  return np.concatenate([pcm(f'{prefix}{i}.wav') for i in range(count)])
def stereo_dup(x,n):
  return np.stack([loop(x,n)]*2,axis=1)
def rawnorm(x,level=.032):
  return x*(level/(np.mean(x.mean(axis=1)**2)**.5+1e-12))
def moving_speech(clean,moving):
  if not moving:return np.stack([clean,clean],axis=1)
  t=np.arange(len(clean));s=t/16000
  lag=3*np.sin(2*np.pi*.35*s)+1.5*np.sin(2*np.pi*.17*s)
  r=np.interp(t-lag,t,clean,left=0,right=0).astype(np.float32)
  amp=.9+.12*np.sin(2*np.pi*.31*s)
  return np.stack([clean,r*amp],axis=1)
def gated_spatial(mix):
  a=mix[:32000];m=a.mean(axis=1);d=(a[:,0]-a[:,1])*.5
  ratio=10*np.log10(np.mean(d*d)/(np.mean(m*m)+1e-12)+1e-12)
  return (spatial(mix) if ratio>=-20 else quant(mix.mean(axis=1))),float(ratio)
n=22*16000;t=np.arange(n)/16000
street=rawnorm(stereo('road2.ogg',70,22))
wet=rawnorm(stereo('road3.mp3',40,22))
passby=stereo('road5.mp3',0,6);passby=rawnorm(np.stack([loop(passby[:,i],n) for i in [0,1]],axis=1))
road_mono=rawnorm(stereo_dup(mono_file_series('demand_traffic',3),n))
bus=rawnorm(stereo_dup(mono_file_series('bus',5),n))
car=rawnorm(stereo_dup(mono_file_series('car',5),n))
horn=rawnorm(stereo('horn.wav',0,4));h=np.zeros((n,2),np.float32)
for sec,g in [(4.5,1.8),(9.5,1.1),(14.5,1.4)]:
  k=int(sec*16000); h[k:k+len(horn)]+=horn*g
# Actual recordings layered with smoothly varying relative source gains and horn bursts.
scenes=[
 ('wet_road_passby',rawnorm(wet*(.9+.55*np.sin(t*1.2))[:,None]+passby*(.6+.40*np.sin(t*.8+1))[:,None]+road_mono*.45)),
 ('intersection_horns',rawnorm(street*(.85+.45*np.sin(t*.7))[:,None]+wet*.65+road_mono*.4+h)),
 ('bus_car_and_traffic',rawnorm(bus*(.95+.4*np.sin(t*.9))[:,None]+car*.35+wet*.45+h*.45))]
rows=[];controls=[]
for ni,(name,nse) in enumerate(scenes):
 for si,sf in enumerate(['whisper93.wav','whisper95.wav','ko1.wav','ko3.wav']):
  sp=normalize(pcm(sf));start=32000;stop=start+len(sp);total=stop+16000;clean=np.pad(sp,(start,16000))
  for motion in (False,True):
   sv=moving_speech(clean,motion);truth=sv.mean(axis=1);ns=rawnorm(nse[:total])
   for snr in [-10,-5,0]:
    mix=quant(sv+ns*10**(-snr/20));raw=mix.mean(axis=1);hp=quant(sosfilt(butter(2,180,fs=16000,btype='highpass',output='sos'),raw).astype(np.float32));spout,ratio=gated_spatial(mix);combo=quant(sosfilt(butter(2,180,fs=16000,btype='highpass',output='sos'),spout).astype(np.float32))
    rows.append(dict(scene=name,speech=sf,moving=motion,snr=snr,side_mid=round(ratio,3),raw=metrics(raw,truth,start,stop),highpass=metrics(hp,truth,start,stop),spatial=metrics(spout,truth,start,stop),combo=metrics(combo,truth,start,stop)))
    # fixed 6 reviews (2 speech types in 3 noise scenes) at -5 dB with moving handset/target.
    if motion and snr==-5 and si in ([0,2] if ni!=1 else [1,3]):
     for mode,y in [('raw',raw),('highpass',hp),('spatial',spout),('combo',combo)]:
      (P/f'commute_{ni}_{si}_{mode}.pcm').write_bytes((np.clip(y[start:stop]*32768,-32768,32767).round().astype('<i2')).tobytes())
  if ni==0:
   m=clean;hp=quant(sosfilt(butter(2,180,fs=16000,btype='highpass',output='sos'),m))
   controls.append(dict(kind='clean',speech=sf,raw=stats(m,start,stop),highpass=stats(hp,start,stop)))
 pure=quant(nse);raw=pure.mean(axis=1);hp=quant(sosfilt(butter(2,180,fs=16000,btype='highpass',output='sos'),raw));spout,ratio=gated_spatial(pure);combo=quant(sosfilt(butter(2,180,fs=16000,btype='highpass',output='sos'),spout))
 controls.append(dict(kind='noise_only',scene=name,raw=stats(raw,0,n),highpass=stats(hp,0,n),spatial=stats(spout,0,n),combo=stats(combo,0,n)))
 print('complete',name,flush=True)
lib.whisper_vad_free(ctx)
(P/'commute_aggregate.json').write_text(json.dumps(dict(rows=rows,controls=controls),indent=2))
for mode in ['highpass','spatial','combo']:
 ds=[r[mode]['si_sdr']-r['raw']['si_sdr'] for r in rows];cov=[r[mode]['coverage_pct']-r['raw']['coverage_pct'] for r in rows]
 print(mode,len(rows),'SI-SDR gain median',np.median(ds),'pos',sum(d>0 for d in ds),'VAD coverage median delta',np.median(cov),'improve',sum(d>0 for d in cov),'worse',sum(d<0 for d in cov),flush=True)
print([(r['scene'],*[r[k]['endpoints'] for k in ('raw','highpass','spatial','combo')]) for r in controls if r['kind']=='noise_only'])
