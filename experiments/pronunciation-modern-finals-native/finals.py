"""Native synthetic final-consonant staging, distinct from basic CV, no raw PCM export."""
import argparse,json,sqlite3,sys,os
from contextlib import closing
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parent.parent/'pronunciation-basic-cv-native'))
import basic as b
BATCHES={'smoke':range(1,28),'1-9':range(1,10),'10-18':range(10,19),'19-27':range(19,28)}
SCHEMA=b.SCHEMA
META={'schema':'modern_final_native_synthetic_v1','onset_version':b.VERSION,'packages':b.PKG,'auto_accept':'0','complete':'1'}
def plan(batch,unit):
 if batch=='smoke':
  assert unit==0
  return [(14*(f-1)%399,chr(0xac00+(14*(f-1)%399)*28+f)) for f in BATCHES[batch]]
 assert unit in BATCHES[batch]
 return [(i,chr(0xac00+i*28+unit)) for i in range(399)]
def holdout(batch,i):return batch=='smoke' or i%29==0
def expected(batch,unit,mode):
 return {(ord(x),mode,r,'REFERENCE') for i,x in plan(batch,unit) for r in b.RATES}|{(ord(x),mode,b.RATES[(i+(mode=='whisper_variant'))%3],'HOLDOUT') for i,x in plan(batch,unit) if holdout(batch,i)}
def units(batch):return (0,) if batch=='smoke' else tuple(BATCHES[batch])
def scope(batch,unit,mode):return f'{batch}:{unit}:{mode}'
def validate_rows(rows,keys):
 assert len(rows)==len(keys) and {r[:4] for r in rows}==keys
 for r in rows:
  assert len(r[4])==len(r[5])==64 and all(c in '0123456789abcdef' for c in r[4]+r[5]);assert 512<=r[6]<=288000 and 2<=len(r[7])<=256 and len(r[7])%2==0 and len(r[9])==96 and b.sha(r[7])==r[8] and b.sha(r[9])==r[10] and r[11]==0
 return rows
def read(path,s,keys):
 with closing(sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True)) as c:
  assert c.execute('pragma integrity_check').fetchone()==('ok',)
  assert dict(c.execute('select * from meta'))==dict(META,scope=s)
  return validate_rows(c.execute('select * from cv_reference order by codepoint,mode,rate,kind').fetchall(),keys)
def write(path,rows,s,keys):
 validate_rows(rows,keys);assert not path.exists();tmp=path.with_suffix('.incomplete')
 assert not tmp.exists()
 with closing(sqlite3.connect(tmp)) as c:
  c.executescript(SCHEMA);c.executemany('insert into meta values(?,?)',sorted(dict(META,scope=s).items()));c.executemany('insert into cv_reference values(?,?,?,?,?,?,?,?,?,?,?,?)',sorted(rows,key=lambda r:r[:4]));c.commit()
 read(tmp,s,keys);os.link(tmp,path);tmp.unlink()
def generate(q):
 s=scope(q.batch,q.unit,q.mode);keys=expected(q.batch,q.unit,q.mode)
 if q.output.exists():assert q.resume;read(q.output,s,keys);print('Verified completed shard, no duplicate generation',s,len(keys));return
 # Reuse exact native extraction, packages, historical reference and unseen holdout settings unmodified.
 rows=b.generate_rows(q,plan(q.batch,q.unit),lambda i:holdout(q.batch,i));write(q.output,rows,s,keys);print('Verified native synthetic',s,len(rows))
def aggregate(q):
 names={f'final-{unit}-{m}.sqlite':(unit,m) for unit in units(q.batch) for m in b.MODES};files=list(q.input.rglob('final-*.sqlite'));assert len(files)==len(names) and {p.name for p in files}==set(names)
 rows=[];keys=set()
 for p in sorted(files):
  unit,m=names[p.name];k=expected(q.batch,unit,m);assert not keys&k;rows.extend(read(p,scope(q.batch,unit,m),k));keys|=k
 refs=[r for r in rows if r[3]=='REFERENCE'];test=[r for r in rows if r[3]=='HOLDOUT'];overlap=len({r[5] for r in refs}&{r[5] for r in test})
 n=27 if q.batch=='smoke' else 399*len(BATCHES[q.batch]);assert len(refs)==n*6 and len({r[0] for r in refs})==n;assert len(test)==(54 if q.batch=='smoke' else 14*2*len(BATCHES[q.batch]))
 s='aggregate:'+q.batch;write(q.output,rows,s,keys)
 report={'schema':META['schema'],'batch':q.batch,'covered_labels':n,'references':len(refs),'holdout':len(test),'native_rank_parity_rows':len(rows),'reference_holdout_pcm_overlap':overlap,'complete_batch':True,'complete_modern_Hangul':False,'auto_accept':0,'scope':'true batch coverage only, not recognition accuracy or human evidence; holdout excluded from registry imports','db_sha256':b.sha(q.output.read_bytes())};assert not q.report.exists();q.report.write_text(json.dumps(report,indent=2));print(json.dumps(report))
def inventory(q):
 files=list(q.input.rglob('final-batch.sqlite'));assert len(files)==3;keys=set();refs=set();pcm_ref=set();pcm_test=set();batches={}
 for f in sorted(files):
  batch=f.parent.name.removeprefix('final-batch-');assert batch in ('1-9','10-18','19-27') and batch not in batches
  k=set().union(*(expected(batch,u,m) for u in units(batch) for m in b.MODES));assert not keys&k;keys|=k
  rows=read(f,'aggregate:'+batch,k);r=f.with_name('final-report.json');md=json.loads(r.read_text());digest=b.sha(f.read_bytes());assert md['db_sha256']==digest and md['batch']==batch and md['complete_batch'] is True and md['references']==21546 and md['holdout']==252
  refs|={x[0] for x in rows if x[3]=='REFERENCE'};pcm_ref|={x[5] for x in rows if x[3]=='REFERENCE'};pcm_test|={x[5] for x in rows if x[3]=='HOLDOUT'};batches[batch]={'db_sha256':digest,'report_sha256':b.sha(r.read_bytes())}
 assert refs==set(range(0xac00,0xd7a4))-{ord(x) for x in b.CV} and len(keys)==64638+756 and len(refs)==10773
 # Cross-batch PCM overlap is measured, not silently promoted as independent holdout.
 report={'complete_finals_inventory':True,'covered_final_labels':len(refs),'reference_links':64638,'holdout_links':756,'cross_batch_exact_pcm_overlap':len(pcm_ref&pcm_test),'full_modern_target':11172,'separate_verified_basic_CV_required':399,'auto_accept':0,'batches':batches,'scope':'finals reference inventory only, not recognition or product proof; all heldouts excluded from private import'};assert not q.report.exists();q.report.write_text(json.dumps(report,indent=2));print(json.dumps(report))
def main():
 p=argparse.ArgumentParser();subs=p.add_subparsers(dest='cmd',required=True);g=subs.add_parser('generate');a=subs.add_parser('aggregate');v=subs.add_parser('inventory');v.add_argument('--input',type=Path,required=True);v.add_argument('--report',type=Path,required=True);v.set_defaults(fn=inventory);
 for s in (g,a):s.add_argument('--batch',choices=BATCHES,required=True);s.add_argument('--output',type=Path,required=True)
 g.add_argument('--unit',type=int,required=True);g.add_argument('--mode',choices=b.MODES,required=True);g.add_argument('--resume',action='store_true');g.add_argument('--jar',type=Path,required=True);g.add_argument('--stdlib',type=Path,required=True);g.set_defaults(fn=generate)
 a.add_argument('--input',type=Path,required=True);a.add_argument('--report',type=Path,required=True);a.set_defaults(fn=aggregate);q=p.parse_args();q.fn(q)
if __name__=='__main__':main()
