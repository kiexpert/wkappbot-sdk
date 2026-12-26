"""Synthetic-only Korean phrase retrieval, no PCM artifacts. Java core exact existing rank15 + research onset, dev/test labels disjoint."""
import json, subprocess, base64, struct, hashlib, io, wave, sys, os
if sys.argv[1:] != ["--run"]:
 print("Usage: run.sh --benchmark (requires pinned eSpeak npm package and Kotlin/JUnit dependencies)")
 sys.exit(0 if len(sys.argv)==1 else 2)
import numpy as np
import scipy.signal as sig
from rerank import rerank_candidates
K=os.environ['ONSET_KOTLIN_STDLIB']
proc=subprocess.Popen(['java','-cp',f"{os.environ['ONSET_EXTRACT_JAR']}:{K}",'kr.kivilab.appbot.ui.ExtractKt'],stdin=subprocess.PIPE,stdout=subprocess.PIPE)
pop=np.array([i.bit_count() for i in range(32768)])
def read(n):
 x=proc.stdout.read(n); assert len(x)==n; return x
def featurize(x):
 x=np.asarray(np.clip(x,-32768,32767),dtype='<i2');proc.stdin.write(struct.pack('>I',len(x))+x.tobytes());proc.stdin.flush()
 n=struct.unpack('>I',read(4))[0]; assert n
 r=np.frombuffer(read(n*2),dtype='>u2').astype('u2');n=struct.unpack('>I',read(4))[0];o=np.frombuffer(read(n*8),dtype='>u4').reshape(-1,2)
 # Preserve rank15 symbols. Advisory onset sequence pooled over 24 time bins, same alignment for both fall weights.
 q=r[np.rint(np.linspace(0,len(r)-1,24)).astype(int)]
 o=((o[:,:,None] >> (np.arange(8,dtype='uint32')*4)) &15).astype(float)
 groups=np.array_split(o,24); po=np.stack([g.max(axis=0) if len(g) else np.zeros((2,8)) for g in groups])/15
 return q,po

def to16(b):
 with wave.open(io.BytesIO(b),'rb') as w:
  assert w.getnchannels()==1 and w.getsampwidth()==2
  pcm=np.frombuffer(w.readframes(w.getnframes()),'<i2'); sr=w.getframerate()
 return sig.resample_poly(pcm.astype(float),16000,sr)
def variant(x,kind,seed):
 if kind=='clean': return x
 rng=np.random.default_rng(seed)
 y=x.copy(); n=len(y)
 if kind in ('reverb','noise_reverb'):
  # PA coloration, early reflections and decaying late energy, causal and same duration.
  y=sig.sosfilt(sig.butter(3,[300,5600],btype='bandpass',fs=16000,output='sos'),y)
  direct=y.copy()
  for ms,a in [(37,.49),(73,.31),(121,-.19),(187,.09)]:
   offset=int(ms*16); y[offset:]+=a*direct[:-offset]
 if kind in ('noise','noise_reverb'):
  t=np.arange(n)/16000; noise=.6*np.sin(2*np.pi*130*t)+.2*np.sin(2*np.pi*260*t)+.3*rng.normal(size=n)
  noise*=np.sqrt(np.mean(y*y))/np.sqrt(np.mean(noise*noise))*10**(-2/20)
  y+=noise
 return y/ max(1,np.max(np.abs(y))/30000)

def dtw(a,b):
 d=np.full((25,25),np.inf);d[0,0]=0
 for i in range(1,25):
  for j in range(max(1,i-4),min(24,i+4)+1):
   d[i,j]=float(pop[a[i-1]^b[j-1]])/15+min(d[i-1,j],d[i,j-1],d[i-1,j-1])
 return d[-1,-1]/24
p=subprocess.Popen(['node','generate.mjs','--run'],stdout=subprocess.PIPE,text=True)
bank={}; programs={}; hashes={}
for line in p.stdout:
 r=json.loads(line);i=r['i']; mode=r['mode']; raw=base64.b64decode(r['wav']); programs[i]=r['phrase']; hashes[f'{i}:{mode}']=hashlib.sha256(raw).hexdigest();x=to16(raw)
 if mode=='bank': bank[i]=featurize(x)
 else:
  # keep extracted features only. bank-derived same-source queries are separately generated below.
  for v in ('clean','reverb','noise','noise_reverb'):
   for seed in (173,947) if v in ('noise','noise_reverb') else (173,):
    yieldkey=(i,mode,v,seed)
    globals().setdefault('queries',{})[yieldkey]=featurize(variant(x,v,seed+i*17))
 if mode=='bank':
  for v in ('clean','reverb','noise','noise_reverb'):
   for seed in (173,947) if v in ('noise','noise_reverb') else (173,):
    globals().setdefault('queries',{})[i,'same_source',v,seed]=featurize(variant(x,v,seed+i*17))
 assert len(x)<=288000
print('loaded',len(bank),len(queries),flush=True); assert p.wait()==0
proc.stdin.close();assert proc.wait()==0
weights=[0,.025,.05,.1,.2,.35,.5]
rows=[]
for (i,mode,v,seed),(q,o) in queries.items():
 split='dev' if i<12 else 'test'; candidates=list(range(0,12)) if i<12 else list(range(12,24))
 base=np.array([dtw(q,bank[c][0]) for c in candidates])
 true=candidates.index(i)
 def ranks(scores):
  s=scores[true];return [int(np.sum(scores<=s)==1),int(np.sum(scores<=s)<=5)]
 outcomes={'base':ranks(base)}
 for fw in (0,1):
  candidate_onsets=[bank[c][1][:,fw,:] for c in candidates]
  for w in weights[1:]:
   score=rerank_candidates(base,o[:,fw,:],candidate_onsets,w)
   outcomes[f'{fw}:{w}']=ranks(score)
 rows.append({'i':i,'mode':mode,'variant':v,'seed':seed,'split':split,'outcomes':outcomes})
# Select exclusively using dev noisy and clean; baseline fallback if no improvement or regression.
def total(rs,key): return [sum(r['outcomes'][key][z] for r in rs) for z in (0,1)]
dev=[r for r in rows if r['split']=='dev']; noisy=[r for r in dev if r['variant']!='clean']; clean=[r for r in dev if r['variant']=='clean']; keys=list(rows[0]['outcomes'])
cb=total(clean,'base'); nb=total(noisy,'base')
qualified=[k for k in keys if total(clean,k)[0]>=cb[0] and total(clean,k)[1]>=cb[1] and total(noisy,k)[0]>nb[0] and total(noisy,k)[1]>=nb[1]]
chosen=max(qualified,key=lambda k:tuple(total(noisy,k))) if qualified else 'base'
summary={}
for split in ('dev','test'):
 for mode in ('same_source','independent','pseudo_whisper'):
  for v in ('clean','reverb','noise','noise_reverb'):
   rr=[r for r in rows if (r['split'],r['mode'],r['variant'])==(split,mode,v)]; summary[f'{split}:{mode}:{v}']={'n':len(rr),'base':total(rr,'base'),'chosen':total(rr,chosen),'all':{k:total(rr,k) for k in keys}}
report={'scope':'ESpeak synthetic Korean phrases; independently generated speed/pitch configuration, NOT independent human speakers. Same-source additionally reported. Pseudo whisper synthetic.', 'split':'first 12 phrases dev; remaining 12 test; separate galleries; no test tuning', 'selected':chosen,'dev_clean_baseline':cb,'dev_noisy_baseline':nb,'dev_qualified':qualified,'summary':summary,'source_count':len(programs),'synthetic_source_sha256':hashes,'n_probes':len(rows)}
with open(os.environ['ONSET_REPORT'], 'w') as f:
 f.write(json.dumps({k:v for k,v in report.items() if k not in ('summary','synthetic_source_sha256')},ensure_ascii=True,indent=2)[:-2]+',\n  \"summary\":{\n'+',\n'.join('    '+json.dumps(k)+':'+json.dumps(v,separators=(',',':')) for k,v in summary.items())+'\n  }\n}\n');print(json.dumps({k:v for k,v in report.items() if k not in ('summary','synthetic_source_sha256')},ensure_ascii=False));
for k,v in summary.items(): print(k,v['n'],v['base'],v['chosen'])
