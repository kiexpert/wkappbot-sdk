"""Fixed four-tempo baseline vs added 4x, same-origin pilot. No tuning."""
import argparse,concurrent.futures,json,sqlite3,sys,tempfile,subprocess
from pathlib import Path
import numpy as np
ROOT=Path(__file__).resolve().parents[1]
sys.path[:0]=[str(ROOT/'phase3'),str(ROOT/'phase4'),str(ROOT/'phase5')]
from pattern_search import Search
from tempo_invariance import rep,load
from evaluate_holdout import hash_file
from double_tempo import val,metrics
def transcode(src,out,speed):
    # FFmpeg atempo >2 may skip samples; cascade within supported 0.5..2 stages.
    factors=[]
    while speed>2:
        factors.append(2);speed/=2
    if speed!=1 or not factors:factors.append(speed)
    cmd=['ffmpeg','-v','error','-nostdin','-y','-i',str(src),'-map','0:a:0']
    if factors!=[1]:cmd+=['-af',','.join(f'atempo={x:g}' for x in factors)]
    subprocess.run(cmd+['-ar','16000','-ac','1','-c:a','pcm_s16le',str(out)],check=True,timeout=30)
    return factors
def main():
 p=argparse.ArgumentParser();p.add_argument('--base',type=Path,required=True);p.add_argument('--normal',type=Path,required=True);p.add_argument('--fast',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--db',type=Path,required=True);p.add_argument('--report',type=Path,required=True);p.add_argument('--workers',type=int,default=8);a=p.parse_args()
 if a.db.exists():raise FileExistsError(a.db)
 normal=dict(load(a.normal,'normal'));fast=dict(load(a.fast,'fast'));assert set(normal)==set(fast) and len(normal)==399
 old=Search(a.base)
 with tempfile.TemporaryDirectory() as td,sqlite3.connect(a.db) as c:
  root=Path(td);c.executescript("CREATE TABLE stable_candidate(cp INTEGER PRIMARY KEY,text TEXT NOT NULL,source_hash TEXT NOT NULL,fast_hash TEXT NOT NULL,slow_hash TEXT NOT NULL,double_hash TEXT,quadruple_hash TEXT,mfcc_median TEXT NOT NULL,mfcc_mad TEXT NOT NULL,landmark_median TEXT NOT NULL,landmark_mad TEXT NOT NULL,provenance TEXT CHECK(provenance='SAME_SOURCE_SYNTHETIC_TEMPO'),human_verified INTEGER CHECK(human_verified=0));")
  def one(lab):
   n=normal[lab];f=fast[lab];paths={ratio:root/f'{ord(lab)}-{ratio}.wav' for ratio in [.75,2,4,1.25,1.75,2.5,3.5]}
   for ratio,path in paths.items():transcode(n,path,ratio)
   R=[rep(x) for x in [n,f,paths[.75]]];errors={}
   for ratio in [2,4]:
    try:R.append(rep(paths[ratio]))
    except ValueError as e:errors[ratio]=str(e)
   result=[]
   for i in (0,1):
    x=np.stack([r[i] for r in R]);med=np.median(x,axis=0);mad=np.median(abs(x-med),axis=0);result.extend([val(med),val(mad)])
   row=(ord(lab),lab,hash_file(n),hash_file(f),hash_file(paths[.75]),None if 2 in errors else hash_file(paths[2]),None if 4 in errors else hash_file(paths[4]),*result,'SAME_SOURCE_SYNTHETIC_TEMPO',0)
   return lab,row,paths,errors
  with concurrent.futures.ThreadPoolExecutor(max_workers=a.workers) as ex:
   rows=[]
   for i,r in enumerate(ex.map(one,normal),1):
    rows.append(r)
    if i%50==0:print('reference transforms',i,'/399',flush=True)
  c.executemany('insert into stable_candidate values(?,?,?,?,?,?,?,?,?,?,?,?,?)',[r[1] for r in rows]);c.commit();assert c.execute('pragma integrity_check').fetchone()[0]=='ok'
  new=Search(a.db)
  report={'method':'Fixed four-tempo 0.75/1/1.5/2 baseline versus same fixed method with 4x added; no tuning, exact same search. 1.25/1.75/2.5/3.5x held-out tempo transforms of same synthetic source only. 4x seen diagnostic (not independent). 5 public human clips separate evaluation, no fit. All review-only. atempo <=2 chained, not direct 4.','base_sha256':hash_file(a.base),'quad_train_valid':sum(4 not in r[3] for r in rows),'quad_train_unsupported':[{'label':r[0],'reason':r[3][4]} for r in rows if 4 in r[3]],'double_train_unsupported':[{'label':r[0],'reason':r[3][2]} for r in rows if 2 in r[3]]}
  for ratio in [4,1.25,1.75,2.5,3.5]:
   key=f'{ratio:g}x_'+('seen_by_augmented' if ratio==4 else 'unseen')
   q=[(r[0],r[2][ratio]) for r in rows];report[key]={'base':metrics(old,q),'augmented':metrics(new,q)};print(key,json.dumps(report[key],ensure_ascii=False),flush=True)
  for speed in [1,4]:
   human=[]
   for i,r in enumerate(json.loads(a.manifest.read_text())):
    q=root/f'human-{speed}-{i}.wav';transcode(a.manifest.parent/r['file'],q,speed);human.append((r['text'],q))
   report[f'human_{speed}x']={'base':metrics(old,human),'augmented':metrics(new,human)}
  a.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf8');print(json.dumps({k:v for k,v in report.items() if k.startswith('human')},ensure_ascii=False))
if __name__=='__main__':main()
