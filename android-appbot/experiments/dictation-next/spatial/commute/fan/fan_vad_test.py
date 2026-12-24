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
rows=[]; controls=[]
for fi in range(2):
    fan=normalize(pcm('fan%d.ogg'%fi))
    for wi in [93,95]:
        sp=normalize(pcm('whisper%d.wav'%wi))
        start=32000;stop=start+len(sp)
        clean=np.pad(sp,(start,16000))
        if fi==0:controls.append(dict(kind='clean',whisper=wi,raw=stats(clean,start,stop)))
        raw_noise=loop(fan,len(clean))
        for snr in [-10,-5,0,5]:
            noise=raw_noise*10**(-snr/20); mixed=quant(clean+noise)
            rows.append(dict(fan=fi,whisper=wi,snr=snr,raw=stats(mixed,start,stop),filtered=stats(suppression(mixed),start,stop)))
        pure=quant(raw_noise)
        controls.append(dict(kind='fan-only',fan=fi,whisper_length=wi,raw=stats(pure,0,len(pure)),filtered=stats(suppression(pure),0,len(pure))))
lib.whisper_vad_free(ctx)
out={'model_sha256':hashlib.sha256(model.read_bytes()).hexdigest(),'rows':rows,'controls':controls,'note':'Coverage of broad clip interval, not transcript accuracy. Known two-second fan-only prefix, public English whispers; no actual Fold5 audio.'}
(P/'aggregate.json').write_text(json.dumps(out,indent=2))
print(json.dumps(out))
