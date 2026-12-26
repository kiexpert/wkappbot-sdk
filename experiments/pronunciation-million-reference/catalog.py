"""Verify complete staged shard inventory and generate one logical bundle catalog."""
import argparse,hashlib,json,math,os,sqlite3
from pathlib import Path
from runner import ids,source_id,file_sha,VERSION,ESPEAK_SHA,RANK_SHA,ONSET_SHA,EXTRACT_SHA
COUNT={'smoke':1,'pilot':4,'full':256}
def req(ok,msg):
 if not ok:raise ValueError(msg)
def connect_ro(p):return sqlite3.connect(p.resolve().as_uri()+'?mode=ro',uri=True)
def unhex(x):
 req(isinstance(x,str) and len(x)==64,'invalid digest');return bytes.fromhex(x)
def aggregate(stage,inp,out):
 if out.exists():raise FileExistsError(out)
 out.mkdir()
 paths=sorted(inp.rglob('*.sqlite'));req(len(paths)==COUNT[stage],'wrong shard count')
 catalog=out/'catalog.sqlite';db=sqlite3.connect(catalog)
 db.executescript("""
 CREATE TABLE chunk(id INTEGER PRIMARY KEY, sha BLOB UNIQUE, size INTEGER, logical_name TEXT);
 CREATE TABLE obs(slot INTEGER PRIMARY KEY, canonical INTEGER, recipe INTEGER, chunk INTEGER,
 status TEXT, pcm BLOB, feature BLOB, samples INTEGER, source_rate INTEGER);
 CREATE TABLE pcm(hash BLOB PRIMARY KEY, first_slot INTEGER,canonical INTEGER,feature BLOB,ambiguous INTEGER DEFAULT 0);
 CREATE TABLE feature(hash BLOB PRIMARY KEY, first_chunk INTEGER,first_slot INTEGER,canonical INTEGER,ambiguous INTEGER DEFAULT 0);
 """)
 meta_ref=None;seen=set();chunks=[];wall=0;statuses={}
 for p in paths:
  c=connect_ro(p);req(c.execute('PRAGMA integrity_check').fetchone()==('ok',),'invalid chunk integrity')
  req(c.execute('PRAGMA foreign_key_check').fetchone() is None,'dangling feature')
  m=dict(c.execute('SELECT key,value FROM metadata'));j=int(m['shard']);req(0<=j<COUNT[stage] and j not in seen,'duplicate/invalid shard')
  seen.add(j)
  expected={'schema':VERSION,'source_id':source_id(),'stage':stage,'rank_source_sha':RANK_SHA,'onset_source_sha':ONSET_SHA,'extract_source_sha':EXTRACT_SHA,'engine_sha':ESPEAK_SHA,'review_only':'true','raw_output':'0','promotion':'0'}
  req(all(m.get(k)==v for k,v in expected.items()),'incompatible provenance')
  if meta_ref is None:meta_ref=m
  req(meta_ref['extract_binary_sha']==m['extract_binary_sha'],'mixed compiler artifact')
  wall+=float(m['total_wall_s']); req(math.isfinite(wall) and wall>=0,'invalid timing')
  h=file_sha(p);size=p.stat().st_size;db.execute('INSERT INTO chunk VALUES (?,?,?,?)',(j,unhex(h),size,f'shard-{j:03}.sqlite'))
  chunks.append({'shard':j,'sha256':h,'bytes':size,'asset_name':f'million-{stage}-{j}.sqlite'})
  fs=set()
  for f,b in c.execute('SELECT hash,data FROM feature'):
   req(len(b)==192 and hashlib.sha256(b).hexdigest()==f,'invalid feature bytes');fs.add(f)
  got=set();used=set()
  for slot,label,r,status,pcm,feature,n,sr in c.execute('SELECT * FROM attempt'):
   req(slot not in got and label==0xac00+slot//100 and r==slot%100,'bad identity/link')
   got.add(slot);statuses[status]=statuses.get(status,0)+1
   req(status in ('ok','synthesis_failed','invalid_audio','no_rank'),'invalid status')
   if status=='ok':
    req(feature in fs and pcm is not None and 512<=n<=281600 and 8000<=sr<=48000,'bad accepted research observation')
    used.add(feature);ph=unhex(pcm);fh=unhex(feature)
    db.execute('INSERT OR IGNORE INTO pcm(hash,first_slot,canonical,feature) VALUES (?,?,?,?)',(ph,slot,label,fh))
    same=db.execute('SELECT feature FROM pcm WHERE hash=?',(ph,)).fetchone()[0]
    req(same==fh,'same PCM digest has conflicting deterministic feature digest')
    db.execute('UPDATE pcm SET ambiguous=1 WHERE hash=? AND canonical!=?',(ph,label))
    db.execute('INSERT OR IGNORE INTO feature(hash,first_chunk,first_slot,canonical) VALUES (?,?,?,?)',(fh,j,slot,label))
    db.execute('UPDATE feature SET ambiguous=1 WHERE hash=? AND canonical!=?',(fh,label))
   else:
    req(feature is None,'failed row supplied feature')
    ph=unhex(pcm) if pcm is not None else None;fh=None
   db.execute('INSERT INTO obs VALUES (?,?,?,?,?,?,?,?,?)',(slot,label,r,j,status,ph,fh,n,sr))
  req(got==set(ids(stage,j)) and used==fs,'wrong slots or orphan features')
  c.close();db.commit()
 req(seen==set(range(COUNT[stage])),'missing shard')
 attempted=db.execute('SELECT count(*) FROM obs').fetchone()[0];unique_pcm=db.execute('SELECT count(*) FROM pcm').fetchone()[0]
 feature_unique=db.execute('SELECT count(*) FROM feature').fetchone()[0];ambiguous=db.execute('SELECT count(*) FROM feature WHERE ambiguous').fetchone()[0]
 successful=statuses.get('ok',0)
 ambiguous_pcm=db.execute('SELECT count(*) FROM pcm WHERE ambiguous').fetchone()[0]
 assert db.execute('PRAGMA integrity_check').fetchone()==('ok',)
 db.close()
 report={'schema':VERSION,'source_id':source_id(),'stage':stage,'shards':sorted(chunks,key=lambda z:z['shard']),'attempted':attempted,'successful':successful,'status_counts':statuses,'unique_successful_pcm':unique_pcm,'unique_features':feature_unique,'ambiguous_cross_label_features':ambiguous,'ambiguous_cross_label_pcm':ambiguous_pcm,'duplicate_pcm_successes':successful-unique_pcm,'sum_shard_wall_s':wall,'sec_per_attempt':wall/attempted,'catalog_sha256':file_sha(catalog),'catalog_bytes':catalog.stat().st_size,'raw_output':0,'promotion':0,'review_only':True,'million_unique_observations_achieved':unique_pcm>=1_000_000}
 if stage=='smoke':report['quality_gate']=attempted==8 and successful>=6 and unique_pcm>=6 and feature_unique>=4 and wall/attempted<=1.5
 if stage=='pilot':report['quality_gate']=attempted==100 and successful>=85 and unique_pcm>=80 and feature_unique>=50 and wall/attempted<=1.5
 if stage=='full':report['quality_gate']=attempted==1_117_200 and successful>=1_000_000 and unique_pcm>=1_000_000
 (out/'manifest.json').write_text(json.dumps(report,indent=2,sort_keys=True))
 return report

def verify_previous(stage,p):
 want={'pilot':'smoke','full':'pilot'}[stage];r=json.loads(p.read_text())
 req(r.get('schema')==VERSION and r.get('source_id')==source_id() and r.get('stage')==want,'wrong predecessor source/stage')
 req(r.get('quality_gate') is True and r.get('review_only') is True and r.get('raw_output')==r.get('promotion')==0,'predecessor gate failed')
 a=8 if want=='smoke' else 100
 req(r.get('attempted')==a and r.get('successful',0)>=(6 if a==8 else 85) and r.get('unique_successful_pcm',0)>=(6 if a==8 else 80) and r.get('unique_features',0)>=(4 if a==8 else 50) and 0<r.get('sec_per_attempt',999)<=1.5,'predecessor metrics invalid')
 req(len(r.get('shards',[]))==COUNT[want],'predecessor shard inventory invalid')
 print('predecessor source/quality gate verified; no ASR or human accuracy inference')

def main():
 a=argparse.ArgumentParser();s=a.add_subparsers(dest='cmd',required=True);p=s.add_parser('aggregate');p.add_argument('--stage',choices=list(COUNT),required=True);p.add_argument('--input',type=Path,required=True);p.add_argument('--output',type=Path,required=True);q=s.add_parser('verify-previous');q.add_argument('--stage',choices=['pilot','full'],required=True);q.add_argument('--manifest',type=Path,required=True);x=a.parse_args()
 if x.cmd=='aggregate':
  r=aggregate(x.stage,x.input,x.output);print(json.dumps({k:v for k,v in r.items() if k!='shards'},sort_keys=True))
  if not r['quality_gate']:raise SystemExit('stage quality/count gate failed; no next-stage authorization')
 else:verify_previous(x.stage,x.manifest)
if __name__=='__main__':main()
