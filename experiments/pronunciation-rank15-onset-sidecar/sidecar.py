"""Newest synthetic rank15 onset sidecar; exact prior public synthetic runner artifact required."""
import argparse,hashlib,importlib.util,json,re,sqlite3,struct,subprocess,sys
from pathlib import Path
HERE=Path(__file__).resolve().parent
RECIPE=HERE.parent/'pronunciation-rank15-subset'/'rank15_subset.py'
LABELS=RECIPE.with_name('manifest.json')
RECIPE_SHA='65030540806a48e6409717ba6adedcd29560ac4db2e223ac027a9ebc3ff0d63d'
LABELS_SHA='0e12011608a3dbc81bed8edd433b856ee4feefe5021e927d19ce65b697fa5e54'
PKG='espeak-ng=1.51+dfsg-12build1\nffmpeg=7:6.1.1-3ubuntu5'
MODES=('normal','whisper_variant'); RATES=('1','1.5','2','3','4')
BANK='e8bfb6a5cccad5f1aba59db986885a3ffaddfaa1f9b09c5d651272325f2cd666'
ARCHIVE='dcbb140878ae2f4aaa2ee33db4f5a6e46418c134a0bf5e1598cade30c64266fe'
ONSET='ad8d5476bf16a35e8c82b8af56728832ea9f280fe41fb240acd460309a867f0e'
VERSION='410231a217d8ecc6c670dec26b82cc03a7bc4fb2d093325d8eabaa14bcd5d51c'
RANK='a970dc7e2d7327233264c13d23b1057f1774710e7057c86a4c6bf32cfd998ec4'
HEX=re.compile('[0-9a-f]{64}\\Z')
def sha(b):return hashlib.sha256(b).hexdigest()
def require(ok,why):
 if not ok:raise ValueError(why)
def load_original(path):
 require(path.stat().st_size==983040 and sha(path.read_bytes())==BANK,'original public DB SHA mismatch')
 with sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True) as c:
  require(c.execute('pragma integrity_check').fetchone()==('ok',),'original DB integrity')
  meta=dict(c.execute('select * from meta'))
  require(meta=={'espeak':'eSpeak NG text-to-speech: 1.51','extractor':'rank15_source_port_v1','ffmpeg':'ffmpeg version 6.1.1-3ubuntu5 Copyright (c) 2000-2023 the FFmpeg developers','manifest_sha256':LABELS_SHA,'packages':PKG,'source':'3715d97235e2372d28a6c08c7ccfc0fbd2ff3eac:RetrySoundCode'},'original metadata mismatch')
  rows=c.execute('select canonical_id,mode,rate,base_pcm_sha256,pcm_sha256,rank15_sha256,base_samples,samples,rank15,provenance,auto_accept from reference').fetchall()
 result={};base={}
 for cid,mode,rate,bh,ph,rh,bn,n,rank,prov,accept in rows:
  require(type(cid)==int and 634<=cid<=897 and mode in MODES and rate in RATES and 512<=n<=288000 and 512<=bn<=288000,'original values')
  require(all(type(x)==str and HEX.fullmatch(x) for x in (bh,ph,rh)) and type(rank)==bytes and 2<=len(rank)<=256 and len(rank)%2==0 and sha(rank)==rh and prov=='SYNTHETIC_ONLY' and accept==0,'original digest or provenance')
  require(all(code<32768 and len({(code>>j)&7 for j in (12,9,6,3,0)})==5 for (code,) in struct.iter_unpack('<H',rank)),'original rank encoding')
  key=(cid,mode,rate);require(key not in result and base.setdefault((cid,mode),(bh,bn))==(bh,bn),'duplicate or lineage conflict')
  if rate=='1':require(bh==ph and bn==n,'base digest mismatch')
  result[key]=(cid,mode,rate,bh,ph,rh,bn,n,rank)
 require(len(rows)==2640 and set(result)=={(i,m,r) for i in range(634,898) for m in MODES for r in RATES},'missing original canonical keys')
 return result
def pool_pack(frames):
 # numpy.array_split semantics: first remainder bins have one extra frame.
 require(len(frames)>0,'empty frame sequence');q,rem=divmod(len(frames),24);pos=0;values=[]
 for j in range(24):
  group=frames[pos:pos+q+(j<rem)];pos+=len(group)
  values.extend(max(((x>>(4*b))&15 for x in group),default=0) for b in range(8))
 return bytes(values[i]|(values[i+1]<<4) for i in range(0,192,2))
def load_recipe():
 require(sha(RECIPE.read_bytes())==RECIPE_SHA and sha(LABELS.read_bytes())==LABELS_SHA,'original recipe/labels differ')
 spec=importlib.util.spec_from_file_location('rank15_exact',RECIPE);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);return module
SCHEMA='''create table meta(key text primary key,value text not null) without rowid;
create table onset_reference(canonical_id integer not null check(canonical_id between 634 and 897),mode text not null check(mode in ('normal','whisper_variant')),rate text not null check(rate in ('1','1.5','2','3','4')),source_pcm_sha256 text not null,rank15_sha256 text not null,onset_version_sha256 text not null,source_samples integer not null check(source_samples between 512 and 288000),rank_count integer not null check(rank_count between 1 and 128),onset_packed blob not null check(length(onset_packed)=96),onset_sha256 text not null,provenance text not null check(provenance='SYNTHETIC_NATIVE_PARITY'),auto_accept integer not null check(auto_accept=0),primary key(canonical_id,mode,rate)) without rowid;'''
def save(path,rows,scope):
 require(not path.exists(),'output already exists')
 with sqlite3.connect(path) as c:
  c.executescript(SCHEMA);c.executemany('insert into meta values(?,?)',sorted({'schema':'new_syllable_onset_v1','source_archive_sha256':ARCHIVE,'source_bank_sha256':BANK,'onset_version_sha256':VERSION,'scope':scope,'auto_accept':'0','complete':'1'}.items()))
  c.executemany('insert into onset_reference values(?,?,?,?,?,?,?,?,?,?,?,?)',rows);c.commit();require(c.execute('pragma integrity_check').fetchone()==('ok',),'integrity')
def read_exact(proc,n):
 b=proc.stdout.read(n);require(len(b)==n,'extract output truncated');return b
def describe(proc,raw,expected,rk):
 cid,m,rate,bh,ph,rh,bn,expected_n,original_rank=expected
 count=len(original_rank)//2
 require(len(raw)%2==0 and 1024<=len(raw)<=576000 and sha(raw)==ph and len(raw)==2*expected_n and sha(rk)==rh and rk==original_rank,'PCM or canonical rank mismatch')
 n=len(raw)//2;proc.stdin.write(struct.pack('>I',n));proc.stdin.write(raw);proc.stdin.flush()
 cnt=struct.unpack('>I',read_exact(proc,4))[0];require(cnt==count,'native rank count differs')
 rank=struct.pack('<'+'H'*cnt,*struct.unpack('>'+'H'*cnt,read_exact(proc,cnt*2)));require(rank==rk,'native rank bytes differ')
 frames=struct.unpack('>I',read_exact(proc,4))[0];require(frames==(n-512)//160+1,'onset frame count')
 packed=pool_pack([x[0] for x in struct.iter_unpack('>II',read_exact(proc,frames*8))])
 return (cid,m,rate,ph,rh,VERSION,n,cnt,packed,sha(packed),'SYNTHETIC_NATIVE_PARITY',0)
def generate(q):
 allow=load_original(q.original);r=load_recipe();es,ff,pkg=r.versions();require(pkg==PKG,'exact original package revision unavailable')
 labels,_=r.labels(LABELS); voice=r.VOICES[q.mode];r.run(['espeak-ng','-v',voice,'-q','-x','가'])
 select=labels[q.shard::8];rows=[]
 with subprocess.Popen(['java','-Xmx512m','-cp',str(q.jar)+':'+str(q.stdlib),'kr.kivilab.appbot.ui.ExtractKt'],stdin=subprocess.PIPE,stdout=subprocess.PIPE) as proc:
  try:
   for i,s in select:
    source=r.pcm_from_wav(r.run(['espeak-ng','--stdout','-v',voice,'-s','160',s]));require(source and any(source),'empty source')
    base=bytes(6400)+source+bytes(6400)
    for rate in RATES:
     expected=allow[(i,q.mode,rate)];require(sha(base)==expected[3] and len(base)==expected[6]*2,'base PCM mismatch')
     raw=r.tempo(base,rate);rk=r.sketch(raw);rows.append(describe(proc,raw,expected,rk))
    del source,base,raw,rk
   proc.stdin.close();require(proc.wait(timeout=30)==0,'native extractor failed')
  except BaseException:
   proc.kill();proc.wait();raise
 require(len(rows)==165,'shard count');save(q.output,rows,f'{q.mode}-{q.shard}');print('Verified synthetic shard',q.mode,q.shard,len(rows))
def validate_row(row,allow):
 cid,m,rate,ph,rh,ver,n,cnt,packed,h,prov,accept=row
 e=allow[(cid,m,rate)]
 require((ph,rh,n,cnt)==(e[4],e[5],e[7],len(e[8])//2) and ver==VERSION and type(n)==int and 512<=n<=288000 and type(packed)==bytes and len(packed)==96 and sha(packed)==h and prov=='SYNTHETIC_NATIVE_PARITY' and accept==0,'sidecar row mismatch')
def aggregate(q):
 allow=load_original(q.original); files=sorted(q.input.rglob('onset-*.sqlite'));require(len(files)==16,'expected 16 shard files');rows=[];scopes=set();seen=set()
 for p in files:
  with sqlite3.connect(p.resolve().as_uri()+'?mode=ro',uri=True) as c:
   require(c.execute('pragma integrity_check').fetchone()==('ok',),'bad shard integrity');meta=dict(c.execute('select * from meta'));scope=meta.pop('scope');require(meta=={'schema':'new_syllable_onset_v1','source_archive_sha256':ARCHIVE,'source_bank_sha256':BANK,'onset_version_sha256':VERSION,'auto_accept':'0','complete':'1'},'bad shard metadata')
   m,s=scope.rsplit('-',1);require(m in MODES and s in '01234567' and len(s)==1 and scope not in scopes and p.name==f'onset-{scope}.sqlite','bad shard scope');scopes.add(scope)
   shard=c.execute('select * from onset_reference').fetchall();require(len(shard)==165,'bad shard count')
   for row in shard:
    validate_row(row,allow);cid,mode,rate=row[:3];key=(cid,mode,rate);require(mode==m and (cid-634)%8==int(s) and key not in seen,'wrong shard or duplicate');seen.add(key);rows.append(row)
 require(seen==set(allow),'missing canonical keys');save(q.output,sorted(rows,key=lambda x:(x[0],x[1],float(x[2]))),'all');print('Verified all',len(rows),sha(q.output.read_bytes()))
def main():
 p=argparse.ArgumentParser();s=p.add_subparsers(dest='command',required=True)
 for name in ('generate','aggregate'):
  a=s.add_parser(name);a.add_argument('--original',type=Path,required=True);a.add_argument('--output',type=Path,required=True)
  if name=='generate':a.add_argument('--mode',choices=MODES,required=True);a.add_argument('--shard',type=int,choices=range(8),required=True);a.add_argument('--jar',type=Path,required=True);a.add_argument('--stdlib',type=Path,required=True);a.set_defaults(fn=generate)
  else:a.add_argument('--input',type=Path,required=True);a.set_defaults(fn=aggregate)
 q=p.parse_args();q.fn(q)
if __name__=='__main__':main()
