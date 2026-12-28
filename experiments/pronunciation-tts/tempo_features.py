"""Six-tempo feature candidates on actual synthetic WAVs. No human recognition claims."""
import argparse,hashlib,json,sqlite3,subprocess,tempfile,wave
from pathlib import Path
SCHEMA="""CREATE TABLE stable_candidate(cp INTEGER PRIMARY KEY,text TEXT NOT NULL,source_hash TEXT NOT NULL,fast_hash TEXT NOT NULL,slow_hash TEXT,double_hash TEXT,triple_hash TEXT,quadruple_hash TEXT,mfcc_median TEXT,mfcc_mad TEXT,landmark_median TEXT,landmark_mad TEXT,provenance TEXT NOT NULL CHECK(provenance='SAME_SOURCE_SYNTHETIC_TEMPO'),human_verified INTEGER NOT NULL CHECK(human_verified=0),valid_tempos INTEGER NOT NULL CHECK(valid_tempos BETWEEN 0 AND 6),status TEXT NOT NULL CHECK(status IN ('SIX_TEMPOS','FIVE_TEMPOS','FOUR_TEMPOS','PARTIAL','UNSUPPORTED')),issues TEXT NOT NULL,tempo_delta TEXT NOT NULL);"""
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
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
def val(x):
    import numpy as np
    return json.dumps(np.round(x,5).tolist(),separators=(',',':'))
def load(root,name):
    result={}
    for line in (root/(name+'.jsonl')).read_text().splitlines():
        r=json.loads(line);cp=r['cp'];p=root/f'audio/{cp}.wav'
        if cp in result or not 44032<=cp<=55203 or r['text']!=chr(cp) or r['wav']!=f'audio/{cp}.wav' or sha(p)!=r['wav_sha256'] or r['provenance']!='SYNTHETIC_ONLY':raise ValueError('bad source')
        result[cp]=(p,r)
    return result
def retime(p,d,rate):
    subprocess.run(['ffmpeg','-v','error','-nostdin','-y','-i',str(p),'-af',(','.join(f'atempo={v}' for v in ([2,rate/2] if rate>2 else [rate]))),'-ar','16000','-ac','1','-c:a','pcm_s16le',str(d)],check=True,timeout=30)
def build(normal,fast,out):
    import numpy as np
    if out.exists():raise FileExistsError(out)
    normal=load(normal,'normal');fast=load(fast,'fast')
    if normal.keys()!=fast.keys() or not normal:raise ValueError('source sets differ')
    with sqlite3.connect(out) as c,tempfile.TemporaryDirectory() as td:
        c.executescript(SCHEMA)
        for cp in normal:
            n,nr=normal[cp];f,fr=fast[cp]
            if nr['mode']!='normal' or fr['mode']!='fast1.5_pitch_preserved' or fr.get('parent_wav_sha256')!=nr['wav_sha256']:raise ValueError('wrong source relationship')
            s=Path(td)/'slow.wav';d=Path(td)/'double.wav';t=Path(td)/'triple.wav';q=Path(td)/'quadruple.wav'
            retime(n,s,.75);retime(n,d,2);retime(n,t,3);retime(n,q,4)
            reps=[];names=[];errors=[]
            for name,p in [('1.0',n),('1.5',f),('0.75',s),('2.0',d),('3.0',t),('4.0',q)]:
                try:reps.append(features(p));names.append(name)
                except ValueError as e:errors.append(f'{name}:{e}')
            count=len(reps);result=[];deltas={}
            if count>=2:
                for i in (0,1):
                    x=np.stack([v[i] for v in reps]);med=np.median(x,axis=0);mad=np.median(abs(x-med),axis=0);result.extend([val(med),val(mad)])
                    for name,frame in zip(names,x):
                        deltas.setdefault(name,[]).append(round(float(np.mean(abs(frame-med))),5))
            else:result=[None]*4
            status={6:'SIX_TEMPOS',5:'FIVE_TEMPOS',4:'FOUR_TEMPOS'}.get(count,'PARTIAL' if count>=2 else 'UNSUPPORTED')
            c.execute('insert into stable_candidate values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(cp,chr(cp),nr['wav_sha256'],fr['wav_sha256'],sha(s),sha(d),sha(t),sha(q),*result,'SAME_SOURCE_SYNTHETIC_TEMPO',0,count,status,json.dumps(errors),json.dumps(deltas,sort_keys=True)))
        print('stable candidates',c.execute('select status,count(*) from stable_candidate group by status').fetchall())
        assert c.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
def aggregate(root,out):
    if out.exists():raise FileExistsError(out)
    with sqlite3.connect(out) as c:
        c.executescript(SCHEMA)
        paths=sorted(root.glob('**/tempo-stable.sqlite'))
        if len(paths)!=8:raise ValueError('missing shard')
        for p in paths:
            with sqlite3.connect(p) as src:
                assert src.execute('pragma integrity_check').fetchone()[0]=='ok'
                c.executemany('insert into stable_candidate values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',src.execute('select * from stable_candidate'))
        if {r[0] for r in c.execute('select cp from stable_candidate')}!=set(range(44032,55204)):raise ValueError('incomplete corpus')
        counts=c.execute('select status,count(*) from stable_candidate group by status').fetchall()
        print('actual six tempo candidate coverage',json.dumps(counts))
        assert c.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--normal',type=Path);p.add_argument('--fast',type=Path);p.add_argument('--aggregate',type=Path);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
    if a.aggregate:aggregate(a.aggregate,a.output)
    else:build(a.normal,a.fast,a.output)
