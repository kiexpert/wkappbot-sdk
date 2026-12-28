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
rows=[]
for filename,at in [('road4.mp3',4),('road4.mp3',35),('wet.flac',620),('road3.mp3',50),('road2.ogg',60),('road5.mp3',0)]:
 n=stereo(filename,at,22);n=normalize(n,.032)
 if len(n)<22*16000: n=np.stack([loop(n[:,c],22*16000) for c in [0,1]],axis=1)
 m=n[:32000].mean(axis=1);side=(n[:32000,0]-n[:32000,1])*.5
 ratio=10*np.log10(np.mean(side**2)/(np.mean(m**2)+1e-12)+1e-12)
 # no processing when left/right are practically the same; the side signal lacks noise evidence
 enabled=ratio>=-20.
 for sf in ['whisper93.wav','ko1.wav']:
  sp=normalize(pcm(sf));start=32000;stop=start+len(sp);total=stop+16000
  for lag in [0,2,6]:
   clean=np.pad(sp,(start,16000));voice=np.stack([clean,shift(clean,lag)*(.9 if lag else 1.)],axis=1);truth=voice.mean(axis=1)
   chunk=n[:total].copy();chunk*=.032/(np.mean(chunk.mean(axis=1)**2)**.5+1e-12)
   for snr in [-5,0,5]:
    mixed=quant(voice+chunk*10**(-snr/20));raw=mixed.mean(axis=1);y=spatial(mixed)
    a=sisdr(raw[start:stop],truth[start:stop]);b=sisdr(y[start:stop],truth[start:stop])
    rows.append(dict(filename=filename,offset=at,side_mid_db=round(float(ratio),3),speech=sf,lag=lag,snr=snr,enabled=bool(enabled),raw=round(float(a),4),spatial=round(float(b),4),gated=round(float(b if enabled else a),4)))
lib.whisper_vad_free(ctx)
(P/'holdout_aggregate.json').write_text(json.dumps(rows,indent=2))
for name,at in sorted(set((r['filename'],r['offset']) for r in rows)):
 a=[r for r in rows if r['filename']==name and r['offset']==at];d=np.array([r['spatial']-r['raw'] for r in a]);g=np.array([r['gated']-r['raw'] for r in a])
 print(name,at,'ratio',a[0]['side_mid_db'],'enabled',a[0]['enabled'],'N',len(a),'gain raw',round(float(np.median(d)),3),'gated',round(float(np.median(g)),3),'pos',int(sum(g>0)),'negative',int(sum(g<0)))
