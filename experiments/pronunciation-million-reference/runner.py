"""Research-only machine-TTS observations; no user PCM or raw file artifacts."""
import argparse,base64,hashlib,io,json,os,sqlite3,struct,subprocess,tempfile,time,wave
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly,stft
from recipe_plan import RECIPES,LABELS,N,shard_slots,qualification_slots,QUALIFICATION_RESIDUES
ROOT=Path(__file__).resolve().parent
VERSION='million-review-v1'
RANK_SHA='a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4'
ONSET_SHA='e78b33fd96b3837525f0ea31efe90b55c5c856e8451d8a7cc6aa3f5132bcb528'
EXTRACT_SHA='71c496839c5bc4507ec378deee5a34dd0d3ce5a1a10cfbf21ce8beef0ad2e5ca'
ESPEAK_SHA='01ba93df87f0e8deefd01803a64f299a42b8ded400a5b6673b1ae226b90abc05'
STDLIB_SHA='fb169596659a518357c4b2c16f43dc75ab1c4980565ed4b4a317a050e5e39006'
def sha(b):return hashlib.sha256(b).hexdigest()
def file_sha(p):
 h=hashlib.sha256()
 with open(p,'rb') as f:
  for b in iter(lambda:f.read(1<<20),b''):h.update(b)
 return h.hexdigest()
def source_id():
 files=('runner.py','recipe_plan.py','synth.mjs','Extract.kt','Rank15BandOnset.kt','catalog.py','selection.py')
 return sha('\n'.join(x+':'+file_sha(ROOT/x) for x in files).encode())
def ids(stage,j):
 if stage=='smoke':
  assert j==0
  return [s*100+(s*13)%100 for s in range(8)]
 if stage=='pilot':
  assert 0<=j<4
  # Same common canonical text across all 100 recipes; distinguishes actual acoustic variation from different labels. Disjoint from smoke.
  return [(ord('나')-0xac00)*100+j*25+i for i in range(25)]
 if stage=='qualification':return list(qualification_slots(j))
 assert stage=='full' and 0<=j<256
 return list(shard_slots(j))
def recipe(i):
 label,k=divmod(i,100);v,s,p=RECIPES[k]
 return {'id':i,'text':chr(0xac00+label),'voice':v,'speed':s,'pitch':p}
class Extract:
 def __init__(self,dep):
  self.p=subprocess.Popen(['java','-cp',str(dep/'extract.jar')+':'+str(dep/'kotlin-stdlib-2.0.20.jar'),'kr.kivilab.appbot.ui.ExtractKt'],stdin=subprocess.PIPE,stdout=subprocess.PIPE)
 def read(self,n):
  b=self.p.stdout.read(n)
  if len(b)!=n:raise RuntimeError('extractor transport failed')
  return b
 def get(self,x):
  self.p.stdin.write(struct.pack('>I',len(x)));self.p.stdin.write(x.astype('<i2',copy=False).tobytes());self.p.stdin.flush()
  n=struct.unpack('>I',self.read(4))[0];assert n<=128
  rank=np.frombuffer(self.read(2*n),dtype='>u2').astype('u2')
  k=struct.unpack('>I',self.read(4))[0];assert k==(len(x)-512)//160+1
  raw=np.frombuffer(self.read(k*8),dtype='>u4').reshape(-1,2)[:,0]
  if not n:return None
  rise=((raw[:,None]>>(np.arange(8,dtype='uint32')*4))&15).astype('u1')
  on=np.stack([g.max(axis=0) if len(g) else np.zeros(8,dtype='u1') for g in np.array_split(rise,24)])
  packed=(on[:,::2]<<4)|on[:,1::2]
  rank=rank[np.rint(np.linspace(0,n-1,24)).astype(int)].astype('<u2').tobytes()
  return rank+packed.tobytes()
 def close(self):
  self.p.stdin.close()
  if self.p.wait(timeout=30)!=0:raise RuntimeError('extractor process failed')
def spectra(pcm):
 f,_,z=stft(pcm.astype(float)/32768,fs=16000,nperseg=512,noverlap=352)
 e=np.abs(z)**2;edges=[70,1021,1397,1699,2647,3557,4919,7507,8001];rows=[]
 for chunk in np.array_split(e,6,axis=1):
  v=np.array([chunk[(f>=a)&(f<b)].sum() for a,b in zip(edges,edges[1:])]);v/=max(v.sum(),1e-15)
  rows.extend(np.rint(np.clip(np.log1p(v*255)/np.log(256)*255,0,255)).astype('u1'))
 return bytes(rows)
def synth(entries,dep):
 # Manifest contains generated public Hangul text/recipe only, no waveform.
 with tempfile.TemporaryDirectory() as t:
  m=Path(t)/'entries.json';m.write_text(json.dumps(entries,ensure_ascii=False))
  p=subprocess.Popen(['node',str(ROOT/'synth.mjs'),str(dep/'package/dist/espeak-ng.js'),str(m)],stdout=subprocess.PIPE,text=True)
  got=set();expected={z['id'] for z in entries}
  try:
   for line in p.stdout:
    if len(line)>1500000:raise RuntimeError('synthesis transport overbound')
    z=json.loads(line);i=z['id']
    if i not in expected or i in got:raise RuntimeError('invalid synthesis response id')
    got.add(i)
    if 'error' in z:
     yield i,None,None,'synthesis_failed';continue
    r=base64.b64decode(z['wav'],validate=True)
    try:
     with wave.open(io.BytesIO(r)) as w:
      sr=w.getframerate()
      if w.getnchannels()!=1 or w.getsampwidth()!=2 or not 8000<=sr<=48000 or not 1<=w.getnframes()<=144000:raise ValueError()
      h=w.readframes(w.getnframes())
      x=np.frombuffer(h,dtype='<i2').astype(float)
     pcm=np.rint(np.clip(resample_poly(x,16000,sr),-32768,32767)).astype('<i2')
     if len(pcm)<512 or len(pcm)>281600:raise ValueError()
    except (ValueError,EOFError,wave.Error):
     yield i,None,None,'invalid_audio';continue
    yield i,pcm,sr,None
    pcm.fill(0)
   if p.wait(timeout=120)!=0 or expected!=got:raise RuntimeError('incomplete synthesis transport')
  finally:
   if p.poll() is None:p.kill();p.wait()
SCHEMA="""
CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL);
CREATE TABLE feature(hash TEXT PRIMARY KEY, data BLOB NOT NULL CHECK(length(data)=192));
CREATE TABLE attempt(slot INTEGER PRIMARY KEY, canonical INTEGER NOT NULL, recipe INTEGER NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('ok','synthesis_failed','invalid_audio','no_rank')),
 pcm_sha TEXT, feature_sha TEXT REFERENCES feature(hash), samples INTEGER, source_rate INTEGER,
 CHECK((status='ok' AND pcm_sha IS NOT NULL AND feature_sha IS NOT NULL AND samples>=512) OR (status!='ok' AND feature_sha IS NULL)));
"""
def generate(stage,j,dep,dst):
 if dst.exists():raise RuntimeError('immutable completed shard already exists')
 for name,h in [('espeak.tgz',ESPEAK_SHA),('kotlin-stdlib-2.0.20.jar',STDLIB_SHA)]:
  if file_sha(dep/name)!=h:raise RuntimeError('dependency hash mismatch')
 provenance={'partition':'residue-v2','planned_full_shard':str(QUALIFICATION_RESIDUES[j] if stage=='qualification' else j) if stage in ('qualification','full') else 'not_applicable','schema':VERSION,'source_id':source_id(),'stage':stage,'shard':str(j),'rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'engine_sha':ESPEAK_SHA,'extract_binary_sha':file_sha(dep/'extract.jar'),'review_only':'true','raw_output':'0','promotion':'0','license':'GPL-3.0-or-later tool; generated feature licensing review required before product distribution'}
 partial=dst.with_suffix('.partial')
 db=sqlite3.connect(partial);db.execute('PRAGMA foreign_keys=ON')
 if not db.execute("SELECT name FROM sqlite_master WHERE name='metadata'").fetchone():
  db.executescript(SCHEMA);db.executemany('INSERT INTO metadata VALUES (?,?)',provenance.items());db.commit()
 else:
  m=dict(db.execute('SELECT * FROM metadata'))
  if any(m.get(k)!=v for k,v in provenance.items()):raise RuntimeError('incompatible checkpoint')
 wanted=set(ids(stage,j));already={x[0] for x in db.execute('SELECT slot FROM attempt')}
 if not already<=wanted:raise RuntimeError('foreign checkpoint slots')
 remain=sorted(wanted-already);start=time.perf_counter();ext=Extract(dep)
 elapsed=db.execute("SELECT value FROM metadata WHERE key='total_wall_s'").fetchone()
 elapsed=float(elapsed[0]) if elapsed else 0.0
 try:
  for a in range(0,len(remain),48):
   for i,pcm,sr,err in synth([recipe(x) for x in remain[a:a+48]],dep):
    label,k=divmod(i,100);status=err;h=fh=n=None
    if pcm is not None:
     h=sha(pcm.tobytes());n=len(pcm)
     raw=ext.get(np.pad(pcm,(3200,3200)))
     if raw is None:status='no_rank'
     else:
      feature=raw+spectra(pcm);assert len(feature)==192;fh=sha(feature);status='ok'
      db.execute('INSERT OR IGNORE INTO feature VALUES (?,?)',(fh,feature))
    db.execute('INSERT INTO attempt VALUES (?,?,?,?,?,?,?,?)',(i,0xac00+label,k,status,h,fh,n,sr))
   db.execute('INSERT OR REPLACE INTO metadata VALUES (?,?)',('total_wall_s',str(elapsed+time.perf_counter()-start)))
   db.commit() # resumable local checkpoint, no incomplete artifact upload
  ext.close()
 except BaseException:
  if ext.p.poll() is None:ext.p.kill();ext.p.wait()
  db.close();raise
 if set(x[0] for x in db.execute('SELECT slot FROM attempt'))!=wanted:raise RuntimeError('incomplete shard')
 db.execute('INSERT OR REPLACE INTO metadata VALUES (?,?)',('total_wall_s',str(elapsed+time.perf_counter()-start)));db.commit()
 assert db.execute('PRAGMA integrity_check').fetchone()==('ok',)
 db.close();os.replace(partial,dst)
def main():
 a=argparse.ArgumentParser();a.add_argument('--stage',choices=['smoke','pilot','qualification','full'],required=True);a.add_argument('--shard',type=int,required=True);a.add_argument('--deps',type=Path,required=True);a.add_argument('--output',type=Path,required=True);q=a.parse_args()
 generate(q.stage,q.shard,q.deps,q.output)
if __name__=='__main__':main()
