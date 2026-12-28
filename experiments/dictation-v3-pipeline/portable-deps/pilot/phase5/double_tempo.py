"""Ablate 2x training among fixed same-source tempo derivatives. No human-fit."""
import argparse,concurrent.futures,json,sqlite3,sys,tempfile
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[1]
sys.path[:0]=[str(ROOT/'phase3'),str(ROOT/'phase4')]
from pattern_search import Search
from tempo_invariance import rep,load
from build_fast import transcode,wav
from evaluate_holdout import hash_file
def val(x):return json.dumps(np.round(x,5).tolist(),separators=(',',':'))
def metrics(engine,queries,short=32):
 n=correct1=correct5=possible1=possible5=miss=0;unsupported=[];oov=0
 for lab,p in queries:
  if lab not in engine.labels:oov+=1;continue
  try:q=engine.prepare(p)
  except ValueError as e:unsupported.append({'label':lab,'reason':str(e)});continue
  n+=1;ids,scores=engine.scores(q,short);labels=[engine.labels[i] for i in ids]
  if lab not in labels:miss+=1;continue
  x=scores[labels.index(lab)];lo=int(sum(scores<x-1e-7))+1;hi=int(sum(scores<=x+1e-7))
  correct1+=hi<=1;correct5+=hi<=5;possible1+=lo<=1;possible5+=lo<=5
 return dict(in_vocab=n+len(unsupported),evaluable=n,oov=oov,unsupported=unsupported,top1_guaranteed=correct1,top5_guaranteed=correct5,top1_possible=possible1,top5_possible=possible5,shortlist_missed=miss)
def main():
 p=argparse.ArgumentParser();p.add_argument('--base',type=Path,required=True);p.add_argument('--normal',type=Path,required=True);p.add_argument('--fast',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--db',type=Path,required=True);p.add_argument('--report',type=Path,required=True);a=p.parse_args()
 if a.db.exists():raise FileExistsError(a.db)
 normal=dict(load(a.normal,'normal'));fast=dict(load(a.fast,'fast'));assert set(normal)==set(fast) and len(normal)==399
 old=Search(a.base)
 with tempfile.TemporaryDirectory() as td,sqlite3.connect(a.db) as c:
  root=Path(td);c.executescript("CREATE TABLE stable_candidate(cp INTEGER PRIMARY KEY,text TEXT NOT NULL,source_hash TEXT NOT NULL,fast_hash TEXT NOT NULL,slow_hash TEXT NOT NULL,double_hash TEXT,mfcc_median TEXT NOT NULL,mfcc_mad TEXT NOT NULL,landmark_median TEXT NOT NULL,landmark_mad TEXT NOT NULL,provenance TEXT CHECK(provenance='SAME_SOURCE_SYNTHETIC_TEMPO'),human_verified INTEGER CHECK(human_verified=0));")
  def one(lab):
   n=normal[lab];f=fast[lab];s=root/f'{ord(lab)}-slow.wav';d=root/f'{ord(lab)}-double.wav';u=root/f'{ord(lab)}-1.25.wav';v=root/f'{ord(lab)}-1.75.wav'
   for path,ratio in [(s,.75),(d,2),(u,1.25),(v,1.75)]:transcode(n,path,ratio)
   R=[rep(x) for x in [n,f,s]]
   err=None
   try:R.append(rep(d))
   except ValueError as e:err=str(e)
   result=[]
   for i in (0,1):
    x=np.stack([r[i] for r in R]);med=np.median(x,axis=0);mad=np.median(abs(x-med),axis=0);result.extend([val(med),val(mad)])
   row=(ord(lab),lab,hash_file(n),hash_file(f),hash_file(s),None if err else hash_file(d),*result,'SAME_SOURCE_SYNTHETIC_TEMPO',0)
   return lab,row,d,u,v,err
  with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:rows=list(ex.map(one,normal))
  c.executemany('insert into stable_candidate values(?,?,?,?,?,?,?,?,?,?,?,?)',[r[1] for r in rows]);c.commit();assert c.execute('pragma integrity_check').fetchone()[0]=='ok'
  new=Search(a.db)
  report={'method':'Fixed base 0.75/1.0/1.5x median+MAD versus same method with 2.0x added; no tuning; 1.25x and 1.75x are held-out tempo transforms of same synthetic source, not independent speakers. 2x is added reference tempo, not a holdout for augmented system. Human original/2x separately evaluation only. All queries review-only.'}
  report['double_train_valid']=sum(r[5] is None for r in rows);report['double_train_unsupported']=[{'label':r[0],'reason':r[5]} for r in rows if r[5] is not None]
  for key,i in [('2x_seen_by_augmented',2),('1.25x_unseen',3),('1.75x_unseen',4)]:
   q=[(r[0],r[i]) for r in rows];report[key]={'base':metrics(old,q),'augmented':metrics(new,q)};print(key,json.dumps(report[key],ensure_ascii=False),flush=True)
  for speed in [1,2]:
   human=[]
   for i,r in enumerate(json.loads(a.manifest.read_text())):
    q=root/f'human-{speed}-{i}.wav';transcode(a.manifest.parent/r['file'],q,speed);human.append((r['text'],q))
   report[f'human_{speed}x']={'base':metrics(old,human),'augmented':metrics(new,human)}
  a.report.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf8');print(json.dumps({k:v for k,v in report.items() if k.startswith('human')},ensure_ascii=False))
if __name__=='__main__':main()
