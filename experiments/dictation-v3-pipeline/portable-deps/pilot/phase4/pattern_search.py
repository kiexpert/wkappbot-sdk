"""Two-stage speed-invariant synthetic pronunciation candidate search. Never auto-commits."""
import argparse,json,sqlite3,sys
from pathlib import Path
import numpy as np
sys.path.insert(0,str(Path(__file__).resolve().parents[1] / "phase3"))
from tempo_invariance import rep
from build_fast import wav
class Search:
 def __init__(self,db):
  with sqlite3.connect(Path(db).resolve().as_uri()+'?mode=ro',uri=True) as c:
   rows=c.execute("SELECT cp,text,mfcc_median,mfcc_mad,landmark_median,landmark_mad,provenance,human_verified FROM stable_candidate ORDER BY cp").fetchall()
  if not rows or any(chr(r[0])!=r[1] or r[6]!='SAME_SOURCE_SYNTHETIC_TEMPO' or r[7]!=0 for r in rows):raise ValueError("unexpected reference provenance")
  self.cp=np.array([r[0] for r in rows]); self.labels=[r[1] for r in rows]
  self.ref=[];self.w=[];self.stats=[]
  for a,b,shape in [(2,3,(24,12)),(4,5,(8,12))]:
   x=np.array([json.loads(r[a]) for r in rows],dtype=np.float32)
   u=np.array([json.loads(r[b]) for r in rows],dtype=np.float32)
   if x.shape!=(len(rows),*shape) or u.shape!=x.shape or not np.isfinite(x).all() or not np.isfinite(u).all() or (u<0).any():raise ValueError('bad feature')
   mu=x.mean(axis=(0,1));std=np.maximum(x.std(axis=(0,1)),1e-4)
   # Large changes across tempo reduce a feature's influence, not label confidence.
   w=1/(1+(u/std)**2);w/=w.sum(axis=(1,2),keepdims=True)
   self.stats.append((mu,std));self.ref.append(np.ascontiguousarray((x-mu)/std));self.w.append(np.ascontiguousarray(w))
 def prepare(self,p):
  sr,x=wav(p)
  if sr!=16000 or not np.isfinite(x).all() or len(x)<800 or len(x)>320000 or np.max(np.abs(x))<.005:raise ValueError("expected non-silent 16k PCM mono isolated audio")
  v,l,_=rep(p)
  return tuple(np.ascontiguousarray((q-m)/s,dtype=np.float32) for q,(m,s) in zip([v,l],self.stats))
 def dist(self,i,q,ids=None):
  r=self.ref[i] if ids is None else self.ref[i][ids];w=self.w[i] if ids is None else self.w[i][ids]
  d=r-q
  return np.einsum('ijk,ijk,ijk->i',d,d,w,optimize=False)
 def scores(self,q,shortlist=32):
  lm=self.dist(1,q[1]); n=len(lm)
  if not 1<=shortlist<=n:raise ValueError('invalid shortlist')
  if shortlist==n: ids=np.arange(n)
  else:
   edge=np.partition(lm,shortlist-1)[shortlist-1]
   ids=np.flatnonzero(lm<=edge+1e-7)
  # Full normalized temporal pattern refines cheap robust landmarks.
  scores=.65*self.dist(0,q[0],ids)+.35*lm[ids]
  order=np.lexsort((self.cp[ids],scores))
  return ids[order],scores[order]
 def query(self,q,shortlist=32,k=5):
  ids,scores=self.scores(q,shortlist)
  if not 1<=k<=len(self.labels):raise ValueError('invalid top k')
  kth=min(k,len(ids))-1;out=np.flatnonzero(scores<=scores[kth]+1e-7)
  return {'status':'REVIEW_ONLY','accepted':False,'examined':len(ids),'inventory':len(self.labels),'candidates':[{'text':self.labels[ids[j]],'distance':round(float(scores[j]),7)} for j in out]}
def main():
 p=argparse.ArgumentParser();p.add_argument('--db',type=Path,required=True);p.add_argument('--wav',type=Path,required=True);p.add_argument('--shortlist',type=int,default=32);p.add_argument('--top',type=int,default=5);a=p.parse_args();s=Search(a.db);print(json.dumps(s.query(s.prepare(a.wav),a.shortlist,a.top),ensure_ascii=False))
if __name__=='__main__':main()
