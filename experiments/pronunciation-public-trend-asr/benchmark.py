"""Public-source synthetic term experiment only; no private registry or phone input."""
import argparse,hashlib,json,subprocess,struct,unicodedata,wave,ctypes,re
from pathlib import Path
import numpy as np
from scipy.spatial.distance import cdist
MD_SHA='1c891933e06dd810dd31d05163be93bad0d1ff48922d1c123fe56ef52eb0cf7c'
LABELS={'ko':('서버','클라우드','인공지능','지능','포털','데이터','모델','배포'),'en-us':('GitLab','Docker','Kubernetes','Argo','CI/CD','OIDC','OAuth','PostgreSQL')}
MODES=('normal','whisper_variant');RATES={'1':'','1.5':'atempo=1.5','3':'atempo=2,atempo=1.5'}
def sha(b):return hashlib.sha256(b).hexdigest()
def run(a,raw=None):return subprocess.run(a,input=raw,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=90).stdout
def public_labels(md):
 b=md.read_bytes();assert len(b)==795493 and sha(b)==MD_SHA
 text=b.decode('utf8').casefold();assert all(t.casefold() in text for terms in LABELS.values() for t in terms)
 return [(i,l,t) for i,(l,t) in enumerate((l,t) for l,terms in LABELS.items() for t in terms)]
def generate(q):
 labels=public_labels(q.document);assert not q.output.exists();q.output.mkdir()
 pkg=run(['dpkg-query','-W','-f=${Package}=${Version}\\n','espeak-ng','ffmpeg']).decode().strip();assert pkg=='espeak-ng=1.51+dfsg-12build1\nffmpeg=7:6.1.1-3ubuntu5'
 rows=[]
 for i,l,t in labels:
  for m in MODES:
   voice=l+('+whisper' if m=='whisper_variant' else '');w=run(['espeak-ng','--stdout','-v',voice,'-s','160',t]);raw=run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-c:a','pcm_s16le','-f','s16le','pipe:1'],w);assert raw and any(raw);base=bytes(6400)+raw+bytes(6400)
   for r,af in RATES.items():
    x=base if not af else run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',af,'-ar','16000','-ac','1','-c:a','pcm_s16le','-f','s16le','pipe:1'],base);assert 1024<=len(x)<=576000 and len(x)%2==0
    name=f'fit-{i}-{m}-{r}.wav';dst=q.output/name
    with wave.open(str(dst),'wb') as f:f.setnchannels(1);f.setsampwidth(2);f.setframerate(16000);f.writeframes(x)
    rows.append({'id':i,'language':l,'text':t,'mode':m,'rate':r,'wav':name,'pcm_sha256':sha(x),'wav_sha256':sha(dst.read_bytes()),'samples':len(x)//2})
 assert len(rows)==96
 (q.output/'manifest.json').write_text(json.dumps({'scope':'generated PUBLIC trend technical words only; not private registry','document_sha256':MD_SHA,'rows':rows},ensure_ascii=False,indent=2))
 print('Generated 96 public-source synthetic WAV files')
def load(d):
 obj=json.loads((d/'manifest.json').read_bytes());assert obj['document_sha256']==MD_SHA;rows=obj['rows'];expected={(i,l,t,m,r) for i,(l,t) in enumerate((l,t) for l,terms in LABELS.items() for t in terms) for m in MODES for r in RATES};assert len(rows)==96 and {(x['id'],x['language'],x['text'],x['mode'],x['rate']) for x in rows}==expected
 for row in rows:
  expected_name=f"fit-{row['id']}-{row['mode']}-{row['rate']}.wav";assert row['wav']==expected_name;f=d/expected_name;assert sha(f.read_bytes())==row['wav_sha256']
  with wave.open(str(f),'rb') as w:assert (w.getnchannels(),w.getsampwidth(),w.getframerate())==(1,2,16000);raw=w.readframes(w.getnframes())
  assert sha(raw)==row['pcm_sha256'] and len(raw)==2*row['samples'];yield row,raw
def read(p,n):
 b=p.stdout.read(n);assert len(b)==n;return b
def norm(x):return ' '.join(''.join(c if c.isalnum() or c.isspace() else ' ' for c in unicodedata.normalize('NFKC',x).casefold()).split())
def ed(a,b):
 d=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  z=[i]+[0]*len(b)
  for j,y in enumerate(b,1):z[j]=min(d[j]+1,z[j-1]+1,d[j-1]+(x!=y))
  d=z
 return d[-1]
def summary(rows):
 groups={}
 for r,h,ms in rows:
  for k in ('all',r['mode'],'rate_'+r['rate'],r['language']):
   z=groups.setdefault(k,{'n':0,'exact':0,'char_edits':0,'char_ref':0,'word_edits':0,'word_ref':0,'abstain':0});a=norm(r['text']);b=norm(h);x=''.join(a.split());y=''.join(b.split());z['n']+=1;z['exact']+=int(a==b);z['char_edits']+=ed(x,y);z['char_ref']+=len(x);z['word_edits']+=ed(a.split(),b.split());z['word_ref']+=len(a.split());z['abstain']+=int(not b)
 for z in groups.values():z['CER']=z['char_edits']/z['char_ref'];z['WER']=z['word_edits']/z['word_ref']
 return groups
def stt(q):
 assert not q.output.exists();proc=subprocess.Popen([str(q.decoder),str(q.model)],stdin=subprocess.PIPE,stdout=subprocess.PIPE);rows=[]
 try:
  for r,raw in load(q.input):
   if r['mode']!=q.mode:continue
   proc.stdin.write(struct.pack('>I',r['samples']));proc.stdin.write(raw);proc.stdin.flush();n,us=struct.unpack('>IQ',read(proc,12));assert n<=8192;h=read(proc,n).decode('utf8',errors='replace');rows.append((r,h,us/1000));print('decoded public synthetic',len(rows),flush=True)
  proc.stdin.close();assert proc.wait(timeout=30)==0
 except BaseException:proc.kill();proc.wait();raise
 assert len(rows)==48;q.output.write_text(json.dumps({'scope':'unrestricted synthetic term STT, current fixed-ko host decode settings','model':q.model.name,'mode':q.mode,'metrics':summary(rows),'median_decode_ms':float(np.median([x[2] for x in rows])),'p95_decode_ms':float(np.percentile([x[2] for x in rows],95)),'generated_results':[{'id':r['id'],'rate':r['rate'],'reference':r['text'],'hypothesis':h,'decode_ms':ms} for r,h,ms in rows]},ensure_ascii=False,indent=2))
def retrieval(q):
 proc=subprocess.Popen(['java','-cp',str(q.jar)+':'+str(q.stdlib),'kr.kivilab.appbot.ui.ExtractKt'],stdin=subprocess.PIPE,stdout=subprocess.PIPE);features=[]
 try:
  for r,raw in load(q.input):
   proc.stdin.write(struct.pack('>I',r['samples']));proc.stdin.write(raw);proc.stdin.flush();n=struct.unpack('>I',read(proc,4))[0];assert 0<n<=128;rank=np.frombuffer(read(proc,2*n),dtype='>u2').astype('u2');k=struct.unpack('>I',read(proc,4))[0];assert k==(r['samples']-512)//160+1;on=np.frombuffer(read(proc,k*8),dtype='>u4').reshape(-1,2);rise=((on[:,0,None]>>(np.arange(8,dtype='uint32')*4))&15).astype('u1');pooled=np.stack([g.max(axis=0) if len(g) else np.zeros(8,dtype='u1') for g in np.array_split(rise,24)]).ravel();features.append((r,rank[np.rint(np.linspace(0,len(rank)-1,24)).astype(int)],pooled))
  proc.stdin.close();assert proc.wait(timeout=30)==0
 except BaseException:proc.kill();proc.wait();raise
 metrics=retrieval_metrics(features,q.dtw)
 q.output.write_text(json.dumps({'scope':'closed-set 16-term synthetic retrieval; NOT unrestricted STT; no private canonical rank parity claim','metrics':metrics},indent=2))
def retrieval_metrics(features,dtw):
 dll=ctypes.CDLL(str(dtw.resolve()));pt=np.ctypeslib.ndpointer(dtype=np.uint16,flags='C_CONTIGUOUS');dll.dtw24.argtypes=[pt,pt,ctypes.c_int,pt];dll.dtw24.restype=None
 out={m:[] for m in ('old_rank_dtw','rise','hybrid')}
 for r,rank,rise in features:
  # Opposite mode all-speed gallery; no identical source mode.
  g=sorted((x for x in features if x[0]['mode']!=r['mode']),key=lambda x:x[0]['id']);gids=np.array([x[0]['id'] for x in g]);starts=np.r_[0,np.flatnonzero(np.diff(gids))+1];assert len(starts)==16;rr=np.stack([x[1] for x in g]);dd=np.empty(len(g),dtype='u2');dll.dtw24(np.ascontiguousarray(rank),np.ascontiguousarray(rr),len(g),dd);rd=cdist(rise[None,:],np.stack([x[2] for x in g]),metric='cityblock')[0].astype('u2')
  for method,cost in [('old_rank_dtw',dd),('rise',rd),('hybrid',rd+4*dd)]:
   v=np.minimum.reduceat(cost,starts);best=gids[starts][v==v.min()];h=next(x[0]['text'] for x in g if x[0]['id']==best[0]) if len(best)==1 else '';out[method].append((r,h,0))
 return {m:summary(x) for m,x in out.items()}
def main():
 p=argparse.ArgumentParser();s=p.add_subparsers(dest='cmd',required=True)
 a=s.add_parser('generate');a.add_argument('--document',type=Path,required=True);a.add_argument('--output',type=Path,required=True);a.set_defaults(fn=generate)
 for name,fn in [('stt',stt),('retrieval',retrieval)]:
  a=s.add_parser(name);a.add_argument('--input',type=Path,required=True);a.add_argument('--output',type=Path,required=True);a.set_defaults(fn=fn)
  if name=='stt':
   for n in ('decoder','model'):a.add_argument('--'+n,type=Path,required=True)
   a.add_argument('--mode',choices=MODES,required=True)
  else:
   for n in ('jar','stdlib','dtw'):a.add_argument('--'+n,type=Path,required=True)
 q=p.parse_args();q.fn(q)
if __name__=='__main__':main()
