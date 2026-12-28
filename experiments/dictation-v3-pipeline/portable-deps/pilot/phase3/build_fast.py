"""Build whole-token acoustic evidence from licensed existing PCM WAV; no TTS synthesis."""
import argparse, hashlib, json, os, pathlib, sqlite3, subprocess, tempfile, wave
import numpy as np
from scipy.fft import dct

def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def wav(p):
    with wave.open(str(p)) as w:
        assert w.getsampwidth()==2 and w.getnchannels()==1
        return w.getframerate(), np.frombuffer(w.readframes(w.getnframes()), dtype='<i2').astype(np.float64)/32768
def transcode(src, out, speed):
    cmd=['ffmpeg','-v','error','-nostdin','-y','-i',str(src),'-map','0:a:0']
    if speed != 1.0: cmd += ['-af',f'atempo={speed}']
    subprocess.run(cmd+['-ar','16000','-ac','1','-c:a','pcm_s16le',str(out)],check=True)
def features(x):
    # Whole-token only; no invented internal boundaries. Trim outer near-silence by energy.
    env=np.convolve(x*x,np.ones(160)/160,'same')
    indices=np.flatnonzero(env>max(1e-7,env.max()*0.005))
    if len(indices)<800: raise ValueError('too little active audio')
    x=x[max(0,indices[0]-160):min(len(x),indices[-1]+161)]
    frames=np.lib.stride_tricks.sliding_window_view(np.pad(x,(0,400)),400)[::160]
    power=np.abs(np.fft.rfft(frames*np.hanning(400),512))**2
    mel=lambda h:2595*np.log10(1+h/700)
    hz=lambda m:700*(10**(m/2595)-1)
    f=np.arange(257)*16000/512; edges=hz(np.linspace(mel(50),mel(7600),28))
    fb=np.maximum(0,np.minimum((f[None,:]-edges[:-2,None])/(edges[1:-1]-edges[:-2])[:,None],(edges[2:,None]-f[None,:])/(edges[2:]-edges[1:-1])[:,None]))
    m=dct(np.log(np.maximum(power@fb.T,1e-12)),type=2,norm='ortho',axis=1)[:,:13]
    return json.dumps(m.round(5).tolist(),separators=(',',':')),len(m)
def build(manifest,out):
    if out.exists(): raise FileExistsError(out)
    rows=json.loads(manifest.read_text())
    with tempfile.TemporaryDirectory() as td, sqlite3.connect(out) as db:
        db.execute("""CREATE TABLE fast_observation(id INTEGER PRIMARY KEY, text TEXT NOT NULL, scope TEXT NOT NULL CHECK(scope IN ('isolated_syllable','whole_token')), source_kind TEXT NOT NULL CHECK(source_kind IN ('public_human','synthetic_tts')), source_url TEXT NOT NULL, license TEXT NOT NULL, source_sha256 TEXT NOT NULL, edited_sha256 TEXT NOT NULL, source_samples INTEGER NOT NULL, fast_samples INTEGER NOT NULL, tempo REAL NOT NULL, transform TEXT NOT NULL, mfcc_json TEXT NOT NULL, frames INTEGER NOT NULL, asr_verified INTEGER NOT NULL CHECK(asr_verified=0), UNIQUE(text,source_sha256))""")
        for i,r in enumerate(rows):
            assert r['text'] and r['license'] and r['source_url']
            if r['scope']=='isolated_syllable': assert len(r['text'])==1 and 0xac00<=ord(r['text'])<=0xd7a3
            src=manifest.parent/r['file']
            p=pathlib.Path(td)/'normal.wav'; q=pathlib.Path(td)/'fast.wav'
            transcode(src,p,1.0); transcode(src,q,1.5)
            sr,x=wav(p); sr2,y=wav(q)
            assert sr==sr2==16000 and .45<len(y)/len(x)<.85
            assert np.max(abs(y))>.005
            f,n=features(y)
            db.execute('INSERT INTO fast_observation VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(i+1,r['text'],r['scope'],r['source_kind'],r['source_url'],r['license'],sha(src),sha(q),len(x),len(y),1.5,'ffmpeg atempo=1.5; mono PCM16 16kHz',f,n,0))
        assert db.execute('PRAGMA integrity_check').fetchone()==('ok',)
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('manifest',type=pathlib.Path);p.add_argument('out',type=pathlib.Path)
    a=p.parse_args();build(a.manifest,a.out)
