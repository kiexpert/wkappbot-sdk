"""Replay the measured research-only retrieval experiment; no audio or identifiers in output."""
import numpy as np,scipy.signal as sig,scipy.spatial.distance as sd, pyarrow.parquet as pq, collections,subprocess,hashlib,time,json,sys
p=sys.argv[1];assert hashlib.sha256(open(p,'rb').read()).hexdigest()=='2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502'
t=pq.read_table(p,columns=['audio','text','speaker_id']);labels=t.column('text').to_pylist();groups=t.column('speaker_id').to_pylist();d=collections.defaultdict(list)
for j,(txt,g) in enumerate(zip(labels,groups)):d[txt].append(j)
g=sorted(set(groups));rg=np.random.default_rng(917283);rg.shuffle(g);a=set(g[:len(g)//2]);b=set(g)-a
pairs=[]
for txt,js in sorted(d.items()):
 x=[j for j in js if groups[j] in a];y=[j for j in js if groups[j] in b]
 if x and y:pairs.append((x[0],y[0]))
assert len(pairs)==16
rg.shuffle(pairs);N=48
def read(j):
 raw=t.column('audio')[j].as_py()['bytes'];x=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=raw,timeout=30);return np.frombuffer(x,dtype='<f4').astype('float64')
def energy(x):
 _,_,z=sig.stft(x,fs=16000,nperseg=400,noverlap=240,nfft=512)
 hz=np.arange(257)*16000/512;mel=lambda q:2595*np.log10(1+q/700);inv=lambda q:700*(10**(q/2595)-1)
 edges=inv(np.linspace(mel(60),mel(7600),42));m=np.stack([np.maximum(0,np.minimum((hz-edges[k])/(edges[k+1]-edges[k]),(edges[k+2]-hz)/(edges[k+2]-edges[k+1]))) for k in range(40)])
 return (m@(abs(z)**2)).T
def feat(x,mode):
 e=energy(x);a=np.sqrt(np.mean(e,axis=1));ix=np.flatnonzero(a>=np.quantile(a,.9)*10**(-30/20))
 if len(ix)>0:e=e[max(0,ix[0]-2):min(len(e),ix[-1]+3)]
 if mode=='log':v=np.log(e+1e-10)
 else:
  smooth=sig.lfilter([.025],[1,-.975],e,axis=0,zi=(.975*e[0])[None,:])[0]
  v=np.sqrt(e/(1e-10+smooth)**.98+2)-np.sqrt(2)
 v=np.stack([np.interp(np.linspace(0,len(v)-1,N),np.arange(len(v)),v[:,j]) for j in range(v.shape[1])],axis=1)
 v-=np.mean(v,axis=0,keepdims=True)
 v/=max(np.linalg.norm(v)/np.sqrt(N),1e-10)
 return v
def hashbits(f):
 return np.mean(f.reshape(8,6,40),axis=1).ravel()>=0
def dtw(q,r,partial):
 c=sd.cdist(q,r,'cosine');c=np.nan_to_num(c,nan=1.,posinf=2.,neginf=0.)
 if partial:
  c=np.minimum(c,1.2);w=np.linalg.norm(q,axis=1);w=np.clip(w/(np.median(w)+1e-10),.5,1.);c*=w[:,None]
 D=np.full((N+1,N+1),np.inf);D[0,0]=0
 if partial:D[:6,0]=0;D[0,:6]=0
 for i in range(1,N+1):
  for j in range(max(1,i-10),min(N,i+10)+1):D[i,j]=c[i-1,j-1]+min(D[i-1,j],D[i,j-1],D[i-1,j-1])
 return float((min(np.min(D[-1,-6:]),np.min(D[-6:,-1])) if partial else D[-1,-1])/N)
def noise(n,seed):
 r=np.random.default_rng(seed);v=sig.lfilter([1],[1,-.92],r.normal(size=n));ix=r.choice(n,max(1,n//1200),replace=False);v[ix]+=r.normal(0,12,size=len(ix));return v/(np.sqrt(np.mean(v*v))+1e-12)
def mixture(x,snr,seed):
 n=noise(len(x),seed);return x+n*np.sqrt(np.mean(x*x))*10**(-snr/20)
refs=[];queries=[]
for x,y in pairs:refs.append(read(x));queries.append(read(y))
ref={m:[feat(x,m) for x in refs] for m in ('log','pcen')};bits=np.array([hashbits(x) for x in ref['pcen']])
def search(q,mode):
 start=time.monotonic();f=feat(q,'log' if mode=='baseline' else 'pcen')
 if mode=='shortlist':
  h=np.count_nonzero(bits!=hashbits(f),axis=1);k=np.sort(h)[7];idx=np.flatnonzero(h<=k)
 else:idx=np.arange(len(ref['log']))
 sc=np.full(len(ref['log']),np.inf)
 for j in idx:sc[j]=dtw(f,ref['log' if mode=='baseline' else 'pcen'][j],mode!='baseline')
 order=np.argsort(sc,kind='stable');best=float(sc[order[0]]);gap=float(sc[order[1]]-best)
 return order.tolist(),sc,best,gap,time.monotonic()-start,len(idx)
modes=('baseline','partial','shortlist');conds=('clean',10,0,-5,'noise_only');rows=[]
for j,x in enumerate(queries):
 split='dev' if j<5 else 'holdout'
 for ci,snr in enumerate(conds):
  seed=(100000 if split=='dev' else 200000)+j*101+ci
  q=x if snr=='clean' else noise(len(x),seed)*np.sqrt(np.mean(x*x)) if snr=='noise_only' else mixture(x,snr,seed)
  for mode in modes:
   order,sc,best,gap,elapsed,count=search(q,mode);target=None if snr=='noise_only' else j
   possible=guaranteed=None
   if target is not None:
    val=sc[target];possible=1+int(np.sum(sc<val)) if np.isfinite(val) else 17;guaranteed=int(np.sum(sc<=val)) if np.isfinite(val) else 17
   rows.append({'split':split,'condition':str(snr),'mode':mode,'best':best,'gap':gap,'target':target is not None,'possible_rank':possible,'guaranteed_rank':guaranteed,'seconds':elapsed,'shortlist':count})
out={'scope':'actual Korean NORMAL Zeroth same-sentence classes; 5/5 disjoint anonymous recording groups, 5 dev and 11 heldout labels; same corpus, not Korean whisper/phoneme retrieval; clean reference per class and different recording query; procedural AR(1) colored+impulsive nonmusic noise, distinct seeds; no user audio; no raw audio or text or IDs retained; in-memory only','conditions':{}}
for mode in modes:
 dev=[r for r in rows if r['split']=='dev' and r['mode']==mode]
 neg=[r for r in dev if not r['target']];pos=[r for r in dev if r['target'] and r['guaranteed_rank']==1]
 min_gap=max([.02]+[r['gap']+1e-6 for r in neg]);max_cost=float(np.median([r['best'] for r in pos])) if pos else -1.
 out['conditions'][mode]={'dev_gate':{'min_margin':min_gap,'max_cost':max_cost,'correct_top1_dev':len(pos)},'holdout':{}}
 for c in map(str,conds):
  rr=[r for r in rows if r['split']=='holdout' and r['mode']==mode and r['condition']==c];passed=[r for r in rr if r['best']<=max_cost and r['gap']>=min_gap]
  out['conditions'][mode]['holdout'][c]={'n':len(rr),'top1_guaranteed':sum(r['guaranteed_rank']==1 for r in rr) if c!='noise_only' else None,'top5_guaranteed':sum(r['guaranteed_rank']<=5 for r in rr) if c!='noise_only' else None,'covered':sum(r['possible_rank']<=16 for r in rr) if c!='noise_only' else None,'review_gate_passed':len(passed),'review_correct_top1':sum(r['guaranteed_rank']==1 for r in passed) if c!='noise_only' else None,'median_search_ms':round(1000*np.median([r['seconds'] for r in rr]),3),'p95_search_ms':round(1000*np.quantile([r['seconds'] for r in rr],.95),3),'median_shortlist':float(np.median([r['shortlist'] for r in rr]))}
print(json.dumps(out,indent=2,sort_keys=True))
