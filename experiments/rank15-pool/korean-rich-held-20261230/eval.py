from pathlib import Path
import hashlib,json,collections,ctypes as C,sqlite3,time,numpy as np
from extract import data,H
import rank15_core as r
D=Path(__file__).resolve().parent;P=D.parent/'held-recovery/main_pool.sqlite'
assert H(P.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
assert H((D/'protocol.json').read_bytes())=='4867a9f36f7bd4ea8dce182a78c093832e82df570af29b22ea754e23b954ffd0'
h,ss=data()
db=sqlite3.connect(P.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=db.execute("select label,frames_blob,pcm_sha256 from tokens where lang='ko' and origin!='SONG_CODEC_R1' order by id").fetchall()
assert len(base)==110567
invalid=sum(not r.valid_sequence(r.unpack_codes(b))for _,b,_ in base)
base=[x for x in base if r.valid_sequence(r.unpack_codes(x[1]))]
assert not {x[2] for x in base if x[2]}&{q['pcm_sha']for x in h for q in x['observations']}
proof=json.loads((D/'feature-proof.json').read_text());assert proof['complete'] and H((D/'private-shape.npz').read_bytes())==proof['cache_sha']
cache=np.load(D/'private-shape.npz',allow_pickle=False);cache={k:np.ascontiguousarray(cache[k],np.int8)for k in cache.files};assert len(cache)==237
fn=C.CDLL(str(D/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int
joint=C.CDLL(str(D/'libjoint.so')).joint_batch;joint.argtypes=[C.c_void_p]*4+[C.c_size_t,C.c_void_p];joint.restype=C.c_int
ptr=lambda a:C.c_void_p(a.ctypes.data)
# All official rows retained. Build the common sampled matrix only once.
om=np.ascontiguousarray([r.sampled(r.unpack_codes(b),24)for _,b,_ in base],np.uint16)
folds=sorted({x['source_group_sha']for x in h});out=[];fold_proof=[]
for fi,held in enumerate(folds):
 tr=[x for x in h if x['source_group_sha']!=held];te=[x for x in h if x['source_group_sha']==held]
 assert not {x['source_sha']for x in tr}&{x['source_sha']for x in te}
 assert not {q['pcm_sha']for x in tr for q in x['observations']}&{q['pcm_sha']for x in te for q in x['observations']}
 ref=[(x['term'],x['observations'][0])for x in tr if x['observations'][0]['candidate_eligible']]
 labs=sorted({x[0]for x in base}|{x[0]for x in ref});ix={l:i for i,l in enumerate(labs)}
 oi=np.array([ix[x[0]]for x in base],np.int64);ri=np.array([ix[x[0]]for x in ref],np.int64)
 rm=np.ascontiguousarray([r.sampled(q['codes'],24)for _,q in ref],np.uint16);rs=np.ascontiguousarray([cache[q['pcm_sha']]for _,q in ref],np.int8)
 mat=np.ascontiguousarray(np.concatenate((om,rm)));ids=np.concatenate((oi,ri));assert len(mat)==len(ids)
 paired={x[0]for x in ref};fold_proof.append(dict(fold=fi,ref_count=len(mat),real_ref_count=len(ref),intervals=len(te),paired_intervals=sum(x['term']in paired for x in te),oov_intervals=sum(x['term']not in ix for x in te)))
 for x in te:
  for q in x['observations']:
   for arm in ('base','rich'):
    t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
    m=np.full(len(labs),30000.,np.float64);np.minimum.at(m,ids,v);before=m.copy()
    eligible=np.array([],dtype=int)
    if arm=='rich':
      official=np.full(len(labs),30000.,np.float64);real=np.full(len(labs),30000.,np.float64)
      np.minimum.at(official,oi,v[:len(base)]);np.minimum.at(real,ri,v[len(base):])
      eligible=np.flatnonzero(real<official);slots=np.sort(m[eligible])
      qs=np.ascontiguousarray(cache[q['pcm_sha']],np.int8);jv=np.empty(len(ref),np.float64)
      assert joint(ptr(qq),ptr(rm),ptr(qs),ptr(rs),len(ref),ptr(jv))==0
      jm=np.full(len(labs),np.inf);np.minimum.at(jm,ri,jv);assert np.isfinite(jm[eligible]).all()
      order=eligible[np.argsort(jm[eligible],kind='stable')];last=None;value=None
      for n,i in enumerate(order):
        if last is None or abs(jm[i]-last)>1e-10:value=slots[n]
        m[i]=value;last=jm[i]
      assert np.array_equal(m[real>=official],before[real>=official])
    o=np.argsort(m,kind='stable');l=x['term'];best=m[o[0]]
    result=dict(fold=fi,arm=arm,rate=q['rate'],paired=l in paired,known=l in ix,strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best+1e-10),top5=bool(l in ix and m[ix[l]]<=m[o[4]]+1e-10),top20=bool(l in ix and m[ix[l]]<=m[o[19]]+1e-10),top_tie=bool(m[o[1]]<=best+1e-10),eligible_slots=len(eligible),ms=(time.perf_counter()-t)*1000)
    out.append(result)
    if arm=='base':
      for k in (0,len(mat)-1):assert v[k]==r.dtw24_scalar(qq,mat[k])
 print('scored',fi+1,len(folds),len(te),flush=True)
def stats(z):
 return dict(n=len(z),strict=sum(x['strict']for x in z),top5=sum(x['top5']for x in z),top20=sum(x['top20']for x in z),top_tie=sum(x['top_tie']for x in z),eligible_slots=sum(x['eligible_slots']for x in z),p95_ms=float(np.percentile([x['ms']for x in z],95))if z else None)
s={}
for arm in ('base','rich'):
 for fold in ['all',*range(len(folds))]:
  for rate in ('all',1.,1.5,2.):
   for scope in ('all','paired','known','oov'):
    z=[x for x in out if x['arm']==arm and (fold=='all'or x['fold']==fold) and (rate=='all'or x['rate']==rate) and (scope=='all'or (scope=='paired'and x['paired'])or(scope=='known'and x['known'])or(scope=='oov'and not x['known']))]
    s[f'{arm}|{fold}|{rate}|{scope}']=stats(z)
g=lambda a,h,r,t:s[f'{a}|{h}|{r}|{t}']
f=[i for i in range(len(folds))if g('base',i,'all','paired')['n']]
checks=dict(direction=all(100*(g('rich',i,'all','paired')['strict']-g('base',i,'all','paired')['strict'])>=3*g('base',i,'all','paired')['n'] for i in f),top5=g('rich','all','all','paired')['top5']>=g('base','all','all','paired')['top5'],rate=all(100*(g('base',i,sr,'paired')['strict']-g('rich',i,sr,'paired')['strict'])<=5*g('base',i,sr,'paired')['n']for i in f for sr in (1.,1.5,2.)),speed=all(g('rich',i,'all','all')['p95_ms']<=10 and g('rich',i,'all','all')['p95_ms']<=2*g('base',i,'all','all')['p95_ms']for i in range(len(folds))))
result=dict(scope='source-group-held Korean read speech, dependent rates, advisory label hints only, no qualification',reference_rows=len(base),invalid_official=invalid,query_rows_per_arm=len(out)//2,folds=fold_proof,stats=s,checks=checks,pass_gate=all(checks.values()),feature_proof=proof)
(D/'aggregate.json').write_text(json.dumps(result,indent=2)+'\n')
print({k:v for k,v in s.items()if '|all|all|'in k},checks,flush=True)
