"""All 399 modern no-final Hangul CV, native exact recipe; independent synthetic holdout, no private mapping."""
import argparse,hashlib,importlib.util,json,sqlite3,struct,subprocess
from pathlib import Path
import numpy as np
from scipy.spatial.distance import cdist
HERE=Path(__file__).resolve().parent;RECIPE=HERE.parent/'pronunciation-rank15-subset'/'rank15_subset.py';ONSET=HERE.parent/'pronunciation-rank15-onset-sidecar'/'sidecar.py'
CV=[chr(0xac00+(i*21+j)*28) for i in range(19) for j in range(21)];MODES=('normal','whisper_variant');RATES=('1','1.5','3');PKG='espeak-ng=1.51+dfsg-12build1\nffmpeg=7:6.1.1-3ubuntu5';VERSION='410231a217d8ecc6c670dec26b82cc03a7bc4fb2d093325d8eabaa14bcd5d51c'
def sha(x):return hashlib.sha256(x).hexdigest()
def module(path,name):
 spec=importlib.util.spec_from_file_location(name,path);m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m);return m
def expected(shard,mode):
 return {(ord(x),mode,r,'REFERENCE') for x in CV[shard::8] for r in RATES}|{(ord(x),mode,RATES[(i+(mode=='whisper_variant'))%3],'HOLDOUT') for i,x in enumerate(CV) if i%8==shard}
SCHEMA='''CREATE TABLE meta(key TEXT PRIMARY KEY,value TEXT NOT NULL) WITHOUT ROWID; CREATE TABLE cv_reference(codepoint INTEGER NOT NULL,mode TEXT NOT NULL,rate TEXT NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('REFERENCE','HOLDOUT')),base_pcm_sha256 TEXT NOT NULL,pcm_sha256 TEXT NOT NULL,samples INTEGER NOT NULL,rank15 BLOB NOT NULL,rank15_sha256 TEXT NOT NULL,onset_packed BLOB NOT NULL CHECK(length(onset_packed)=96),onset_sha256 TEXT NOT NULL,auto_accept INTEGER NOT NULL CHECK(auto_accept=0),PRIMARY KEY(codepoint,mode,rate,kind)) WITHOUT ROWID;'''
def read(p,n):x=p.stdout.read(n);assert len(x)==n;return x
def save(path,rows,scope):
 assert not path.exists();c=sqlite3.connect(path);c.executescript(SCHEMA);c.executemany('insert into meta values(?,?)',sorted({'scope':scope,'schema':'basic_CV_native_synthetic_v1','onset_version':VERSION,'packages':PKG,'auto_accept':'0','complete':'1'}.items()));c.executemany('insert into cv_reference values(?,?,?,?,?,?,?,?,?,?,?,?)',rows);c.commit();assert c.execute('pragma integrity_check').fetchone()==('ok',);c.close()
def generate_rows(q,indexed_labels,holdout_for):
 assert sha(RECIPE.read_bytes())=='65030540806a48e6409717ba6adedcd29560ac4db2e223ac027a9ebc3ff0d63d';r=module(RECIPE,'recipe');o=module(ONSET,'pool');assert o.VERSION==VERSION;_,_,pkg=r.versions();assert pkg==PKG;voice=r.VOICES[q.mode]
 proc=subprocess.Popen(['java','-cp',str(q.jar)+':'+str(q.stdlib),'kr.kivilab.appbot.ui.ExtractKt'],stdin=subprocess.PIPE,stdout=subprocess.PIPE);rows=[]
 try:
  for i,x in indexed_labels:
   variants=[('REFERENCE',['-s','160'],RATES)]
   if holdout_for(i):variants.append(('HOLDOUT',['-s','173','-p','67'],(RATES[(i+(q.mode=='whisper_variant'))%3],)))
   for kind,params,rates in variants:
    w=r.run(['espeak-ng','--stdout','-v',voice]+params+[x]);raw=r.pcm_from_wav(w);assert raw and any(raw);base=bytes(6400)+raw+bytes(6400)
    for rate in rates:
     pcm=r.tempo(base,rate);rank=r.sketch(pcm);n=len(pcm)//2;assert rank and 512<=n<=288000
     proc.stdin.write(struct.pack('>I',n));proc.stdin.write(pcm);proc.stdin.flush();k=struct.unpack('>I',read(proc,4))[0];exact=struct.pack('<'+'H'*k,*struct.unpack('>'+'H'*k,read(proc,k*2)));assert exact==rank
     frames=struct.unpack('>I',read(proc,4))[0];assert frames==(n-512)//160+1;packed=o.pool_pack([a for a,_ in struct.iter_unpack('>II',read(proc,frames*8))]);assert len(packed)==96
     rows.append((ord(x),q.mode,rate,kind,sha(base),sha(pcm),n,rank,sha(rank),packed,sha(packed),0))
  proc.stdin.close();assert proc.wait(timeout=30)==0
 except BaseException:proc.kill();proc.wait();raise
 return rows
def gen(q):
 rows=generate_rows(q,((i,x) for i,x in enumerate(CV) if i%8==q.shard),lambda i:True)
 assert {r[:4] for r in rows}==expected(q.shard,q.mode);save(q.output,rows,f'{q.mode}-{q.shard}');print('Exact native parity rows',len(rows))
def dtw24(query,refs,pop):
 # Exact same constrained weighted path rule as prior 24-point research comparator.
 # Integer vectorized rows; no alignment or threshold fitted to heldout labels.
 prev=np.full((len(refs),25),30000,dtype='int32');prev[:,0]=0
 for i in range(1,25):
  cur=np.full_like(prev,30000)
  for j in range(max(1,i-4),min(24,i+4)+1):
   d=pop[np.bitwise_xor(query[i-1],refs[:,j-1])].astype('int32')
   if i==1 and j==1:cur[:,j]=2*d
   else:cur[:,j]=np.minimum(np.minimum(prev[:,j-1]+2*d,prev[:,j]+d),cur[:,j-1]+d)
  prev=cur
 return prev[:,24].astype('u2')
def agg(q):
 files=sorted(q.input.rglob('basic-*.sqlite'));assert len(files)==16;scopes=set();rows=[];keys=set()
 for f in files:
  c=sqlite3.connect(f.resolve().as_uri()+'?mode=ro',uri=True);assert c.execute('pragma integrity_check').fetchone()==('ok',);meta=dict(c.execute('select * from meta'));scope=meta.pop('scope');assert meta=={'schema':'basic_CV_native_synthetic_v1','onset_version':VERSION,'packages':PKG,'auto_accept':'0','complete':'1'} and scope not in scopes;scopes.add(scope);m,i=scope.rsplit('-',1);assert m in MODES and i in '01234567' and len(i)==1 and f.name==f'basic-{scope}.sqlite'
  shard=c.execute('select * from cv_reference').fetchall();c.close();assert {r[:4] for r in shard}==expected(int(i),m)
  for row in shard:
   assert row[:4] not in keys and sha(row[7])==row[8] and sha(row[9])==row[10] and row[11]==0 and 1<=len(row[7])//2<=128 and 512<=row[6]<=288000;keys.add(row[:4]);rows.append(row)
 assert len(rows)==3192 and len(keys)==3192
 ref=sorted((x for x in rows if x[3]=='REFERENCE'),key=lambda x:x[0]);hold=[x for x in rows if x[3]=='HOLDOUT'];assert len(ref)==2394 and len(hold)==798
 # Fixed rank and weighted constrained DTW, onset L1 and corresponding fixed hybrids.
 def features(z):
  a=np.frombuffer(z[7],dtype='<u2');p=np.frombuffer(z[9],dtype='u1');v=np.empty(192,dtype='u1');v[::2]=p&15;v[1::2]=p>>4;return a[np.rint(np.linspace(0,len(a)-1,24)).astype(int)],v
 r=np.stack([features(z)[0] for z in ref]);o=np.stack([features(z)[1] for z in ref]);ids=np.array([x[0] for x in ref]);labels=ids[::6];assert len(labels)==399;pop=np.array([i.bit_count() for i in range(32768)],dtype='u1');metrics={}
 for z in hold:
  a,b=features(z);rd=pop[np.bitwise_xor(a,r)].sum(1,dtype='u2');od=cdist(b[None,:],o,metric='cityblock')[0].astype('u2');truth=np.flatnonzero(labels==z[0])[0]
  dt=dtw24(a,r,pop)
  for name,cost in [('rank_fixed',rd),('rank_dtw',dt),('rise',od),('hybrid_fixed',od+8*rd),('hybrid_dtw',od+4*dt)]:
   v=cost.reshape(399,6).min(1);n=int((v<=v[truth]).sum());
   for key in ('all',z[1],'rate_'+z[2],'initial_'+str((z[0]-0xac00)//(21*28)),'vowel_'+str(((z[0]-0xac00)//28)%21)):
    m=metrics.setdefault(key,{}).setdefault(name,{'n':0,'strict1':0,'strict5':0,'tie':0});m['n']+=1;m['strict1']+=n==1;m['strict5']+=n<=5;m['tie']+=int((v==v.min()).sum()>1)
 save(q.output,sorted(rows,key=lambda r:(r[0],r[1],r[2],r[3])),'all');q.report.write_text(json.dumps({'scope':'399 public Unicode basic CV, independent synthetic settings not human','references':2394,'holdout':798,'native_exact_rank_parity':3192,'controlled_target_strict_top1':1.0,'controlled_target_met_by':[m for m,v in metrics['all'].items() if v['strict1']==798],'metrics':metrics,'db_sha256':sha(q.output.read_bytes()),'auto_accept':0},indent=2));print('399 covered, 798 heldout, no automatic acceptance')
def main():
 p=argparse.ArgumentParser();s=p.add_subparsers(dest='cmd',required=True);g=s.add_parser('generate');g.add_argument('--mode',choices=MODES,required=True);g.add_argument('--shard',type=int,choices=range(8),required=True)
 for n in ('jar','stdlib','output'):g.add_argument('--'+n,type=Path,required=True)
 g.set_defaults(fn=gen);a=s.add_parser('aggregate')
 for n in ('input','output','report'):a.add_argument('--'+n,type=Path,required=True)
 a.set_defaults(fn=agg);q=p.parse_args();q.fn(q)
if __name__=='__main__':main()
