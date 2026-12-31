import pathlib,json,sqlite3,hashlib,ctypes as C,time,numpy as np,collections
import rank15_core as r
P=pathlib.Path(__file__).resolve().parent;ROOT=P.parent/'held-recovery';H=lambda b:hashlib.sha256(b).hexdigest()
pins={'prior.json':'544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7','new.json':'bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1','main_pool.sqlite':'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'}
for f,d in pins.items():assert H((ROOT/f).read_bytes())==d
prior=json.loads((ROOT/'prior.json').read_text());new=json.loads((ROOT/'new.json').read_text())
h=[x for x in prior['hints'] if x['split']=='TRAIN']+[x for x in new['hints'] if x['split']=='TRAIN_HINT']
counts=dict(collections.Counter(x['source'] for x in h));assert counts=={'fex':27,'xous':25,'asahi':19,'zen':6,'build':65,'manufacture':59}
assert len(h)==201 and all(x['label_role']=='INTERPRETER_AND_CAPTION_AGREEMENT_HINT' and x.get('autoaccept',0)==0 and x.get('confirmed_hits',0)==0 for x in h)
for x in h:
 for q in x['observations']:assert bool(r.valid_sequence(q['codes']))==q['valid'] and H(r.pack_codes(q['codes']))==q['rank_sha']
db=sqlite3.connect((ROOT/'main_pool.sqlite').resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=[(*x,'official') for x in db.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id")];assert len(base)==3580
assert not {x[2] for x in base if x[2]}&{q['pcm_sha'] for x in h for q in x['observations']}
lib=C.CDLL(str(P/'libdtw.so'));fn=lib.wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
folds=('fex','xous','zen','build','manufacture');arms=('base','rich')
feature_proof=json.loads((P/'feature-proof.json').read_text());assert feature_proof['actual_features']==603 and feature_proof['all_source_segment_pcm_rank_verified'] and H((P/'private-shape.npz').read_bytes())==feature_proof['cache_sha']
cache=np.load(P/'private-shape.npz',allow_pickle=False);assert len(cache.files)==603
# Decode feature cache once, not on each query.
cache={k:np.ascontiguousarray(cache[k],np.int8) for k in cache.files}
joint=C.CDLL(str(P/'libjoint.so')).joint_batch;joint.argtypes=[C.c_void_p]*4+[C.c_size_t,C.c_void_p];joint.restype=C.c_int
out=[];proof={}
def scalar_joint(q,qr,ref,rr):
 a=np.full((25,25),1e9);a[0,0]=0.
 for i in range(1,25):
  for j in range(max(1,i-4),min(24,i+4)+1):
   d=.25*(int(q[i-1])^int(qr[j-1])).bit_count()/15+.75*abs(ref[i-1].astype(int)-rr[j-1].astype(int)).sum()/(16*96)
   a[i,j]=2*d if (i,j)==(1,1) else min(a[i-1,j-1]+2*d,a[i-1,j]+d,a[i,j-1]+d)
 return a[-1,-1]/48

for held in folds:
 tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
 assert not {x['source_sha'] for x in tr}&{x['source_sha'] for x in te}
 assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
 ref=[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha'],x['source']) for x in tr if x['observations'][0]['valid']]
 rr=base+ref;labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};ids=np.asarray([ix[x[0]] for x in rr],dtype=np.int64)
 mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16)
 groups=sorted({x[3] for x in ref});gix={s:i for i,s in enumerate(groups)}
 flat_ids=np.array([ix[x[0]]*len(groups)+gix[x[3]] for x in ref],dtype=np.int64)
 realshape=np.ascontiguousarray([cache[x[2]] for x in ref],np.int8);realmat=np.ascontiguousarray(mat[len(base):]);realids=ids[len(base):]
 paired={x[0] for x in ref};assert len(groups)==5
 proof[held]={'reference_count':len(rr),'real_ref_count':len(ref),'labels':len(labs),'paired_terms':sorted({x['term'] for x in te}&paired),'query_intervals':len(te)}
 for x in te:
  for q in x['observations']:
   for arm in arms:
    l=x['term'];z=dict(held=held,rate=q['rate'],arm=arm,known=l in ix,paired=l in paired,rank_ready=q['valid'],strict=False,top5=False,top20=False,bonus_labels=0,bonus_for_raw_top=False)
    if q['valid']:
     t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(rr),np.int32);assert fn(ptr(qq),ptr(mat),len(rr),ptr(v))==0
     m=np.full(len(labs),30000.,np.float64);np.minimum.at(m,ids,v);base_score=m.copy()
     if arm=='rich':
      official=np.full(len(labs),30000.,np.float64);real=np.full(len(labs),30000.,np.float64)
      np.minimum.at(official,ids[:len(base)],v[:len(base)]);np.minimum.at(real,realids,v[len(base):])
      # Existing raw rank slot positions belonging only to labels whose best is real.
      eligible=np.flatnonzero(real<official);slots=np.sort(m[eligible])
      qs=np.ascontiguousarray(cache[q['pcm_sha']],np.int8);jointv=np.empty(len(ref),dtype=np.float64)
      assert joint(ptr(qq),ptr(realmat),ptr(qs),ptr(realshape),len(ref),ptr(jointv))==0
      jm=np.full(len(labs),np.inf);np.minimum.at(jm,realids,jointv)
      assert np.isfinite(jm[eligible]).all()
      order=eligible[np.argsort(jm[eligible],kind='stable')]
      # Tied joint scores assigned the same earliest slot value, no arbitrary winner.
      last=None;value=None
      for n,i in enumerate(order):
       if last is None or abs(jm[i]-last)>1e-10:value=slots[n]
       m[i]=value;last=jm[i]
      assert np.array_equal(m[real>=official],base_score[real>=official])
      z['bonus_labels']=int(len(eligible));z['bonus_for_raw_top']=bool(real[int(np.argmin(base_score))]<official[int(np.argmin(base_score))])
     o=np.argsort(m,kind='stable');best=m[o[0]]
     z.update(strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best+1e-10),top5=bool(l in ix and m[ix[l]]<=m[o[4]]+1e-10),top20=bool(l in ix and m[ix[l]]<=m[o[19]]+1e-10),ms=(time.perf_counter()-t)*1000)
     if arm=='rich':
      for ri in (0,len(ref)-1):assert abs(jointv[ri]-scalar_joint(qq,realmat[ri],qs,realshape[ri]))<1e-12
    out.append(z)
def st(z):
 return dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),top20=sum(x['top20'] for x in z),ready=sum(x['rank_ready'] for x in z),bonus_query=sum(x['bonus_labels']>0 for x in z),bonus_labels=sum(x['bonus_labels'] for x in z),bonus_for_raw_top=sum(x['bonus_for_raw_top'] for x in z),p95_ms=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
stats={}
for a in arms:
 for held in folds:
  for rate in ('all',1.,1.5,2.):
   for scope in ('all','paired','oov'):
    z=[x for x in out if x['arm']==a and x['held']==held and (rate=='all' or rate==x['rate']) and (scope=='all' or (scope=='paired' and x['paired']) or (scope=='oov' and not x['known']))]
    stats[f'{a}|{held}|{rate}|{scope}']=st(z)
g=lambda a,h,s,t:stats[f'{a}|{h}|{s}|{t}']
a='rich'
checks=dict(directional_gain=all(g(a,h,'all','paired')['n']>0 and 100*(g(a,h,'all','paired')['strict']-g('base',h,'all','paired')['strict'])>=3*g(a,h,'all','paired')['n'] for h in folds),top5_nonloss=sum(g(a,h,'all','paired')['top5']for h in folds)>=sum(g('base',h,'all','paired')['top5']for h in folds),rate_nonloss=all(100*(g('base',h,s,'paired')['strict']-g(a,h,s,'paired')['strict'])<=5*g(a,h,s,'paired')['n']for h in folds for s in (1.,1.5,2.)),speed=all(g(a,h,'all','all')['p95_ms']<=10 and g(a,h,'all','all')['p95_ms']<=2*g('base',h,'all','all')['p95_ms']for h in folds))
prev=json.loads((P.parent/'tech-source-balanced/aggregate.json').read_text())['stats']
for k,v in stats.items():
 if k.startswith('base|'):
  assert all(v[z]==prev[k][z]for z in ('n','known','strict','top5','top20','ready'))
res=dict(scope='TRAIN-source only diagnostic, Asahi reference only, WiFi/latest held never scored, no acceptance',source_counts=counts,fold_proof=proof,stats=stats,checks=checks,pass_gate=all(checks.values()),query_rows_per_arm=sum(x['arm']=='base' for x in out),feature_proof=feature_proof,rich_stats_field_note='bonus_labels = eligible real-label slots, bonus_query = nonzero eligible slots, bonus_for_raw_top = raw top real-backed; legacy names only, no actual bonus')
(P/'aggregate.json').write_text(json.dumps(res,indent=2)+'\n')
print(json.dumps(dict(summary={k:v for k,v in stats.items() if '|all|' in k and k.endswith('|paired')},checks=checks,pass_gate=res['pass_gate'])))
