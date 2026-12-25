import hashlib,json,wave
from pathlib import Path
import numpy as np
from compact_token_v2 import pack
def hash_file(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def wav(p):
    with wave.open(str(p),'rb') as w:
        if w.getsampwidth()!=2 or w.getnchannels()!=1:raise ValueError("expected mono PCM16")
        return w.getframerate(),np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(np.float64)/32768
def features(p):
    import numpy as np
    with wave.open(str(p),'rb') as w:
        if (w.getnchannels(),w.getsampwidth(),w.getframerate())!=(1,2,16000):raise ValueError('unexpected_pcm')
        if not 800<=w.getnframes()<=320000:raise ValueError('duration')
        x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(np.float64)/32768
    env=np.convolve(x*x,np.ones(160)/160,'same')
    idx=np.flatnonzero(env>max(1e-7,env.max()*0.005))
    if len(idx)<800:raise ValueError('too_short_active')
    x=x[max(0,idx[0]-160):min(len(x),idx[-1]+161)]
    frames=np.lib.stride_tricks.sliding_window_view(np.pad(x,(0,400)),400)[::160]
    power=np.abs(np.fft.rfft(frames*np.hanning(400),512))**2
    # Equivalent to orthonormal DCT-II on 26 log-Mel bands, c1..c12.
    mel=lambda h:2595*np.log10(1+h/700)
    hz=lambda m:700*(10**(m/2595)-1)
    f=np.arange(257)*16000/512;edges=hz(np.linspace(mel(50),mel(7600),28))
    fb=np.maximum(0,np.minimum((f[None,:]-edges[:-2,None])/(edges[1:-1]-edges[:-2])[:,None],(edges[2:,None]-f[None,:])/(edges[2:]-edges[1:-1])[:,None]))
    mat=np.cos(np.pi/26*(np.arange(26)[:,None]+.5)*np.arange(1,13)[None,:])*np.sqrt(2/26)
    m=(np.log(np.maximum(power@fb.T,1e-12))@mat).round(5)
    q=np.linspace(0,len(m)-1,24);z=np.arange(len(m))
    vector=np.stack([np.interp(q,z,col) for col in m.T],axis=1)
    quant=np.quantile(m,[.1,.25,.5,.75,.9],axis=0)
    landmark=np.concatenate([quant,np.stack([np.median(part,axis=0) for part in np.array_split(m,3)])],axis=0)
    if not np.isfinite(vector).all() or not np.isfinite(landmark).all():raise ValueError('nonfinite')
    return vector,landmark

def rep(path):
    a,b=features(path);return a,b,None
def load(root,mode):
    rows=[]
    for line in (root/(mode+'.jsonl')).read_text().splitlines():
        r=json.loads(line);p=root/r['wav']
        if p.resolve().parent!=(root/'audio').resolve() or hash_file(p)!=r['wav_sha256']:raise ValueError('manifest mismatch')
        rows.append((r['text'],p))
    return rows
