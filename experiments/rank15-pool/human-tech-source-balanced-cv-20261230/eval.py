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
folds=('fex','xous','zen','build','manufacture');arms=('base','balanced')
out=[];proof={}
for held in folds:
 tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
 assert not {x['source_sha'] for x in tr}&{x['source_sha'] for x in te}
 assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
 ref=[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha'],x['source']) for x in tr if x['observations'][0]['valid']]
 rr=base+ref;labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};ids=np.asarray([ix[x[0]] for x in rr],dtype=np.int64)
 mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16)
 groups=sorted({x[3] for x in ref});gix={s:i for i,s in enumerate(groups)}
 flat_ids=np.array([ix[x[0]]*len(groups)+gix[x[3]] for x in ref],dtype=np.int64)
 paired={x[0] for x in ref};assert len(groups)==5
 proof[held]={'reference_count':len(rr),'real_ref_count':len(ref),'labels':len(labs),'paired_terms':sorted({x['term'] for x in te}&paired),'query_intervals':len(te)}
 for x in te:
  for q in x['observations']:
   for arm in arms:
    l=x['term'];z=dict(held=held,rate=q['rate'],arm=arm,known=l in ix,paired=l in paired,rank_ready=q['valid'],strict=False,top5=False,top20=False,bonus_labels=0,bonus_for_raw_top=False)
    if q['valid']:
     t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(rr),np.int32);assert fn(ptr(qq),ptr(mat),len(rr),ptr(v))==0
     m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v);base_score=m.copy()
     if arm=='balanced':
      gm=np.full(len(labs)*len(groups),30000,np.int32);np.minimum.at(gm,flat_ids,v[len(base):])
      second=np.partition(gm.reshape(len(labs),len(groups)),1,axis=1)[:,1]
      bonus=np.maximum(0,24-(second-m));bonus[second==30000]=0
      assert (bonus>=0).all() and (bonus<=24).all()
      m=np.maximum(0,m-bonus)
      z['bonus_labels']=int((bonus>0).sum());z['bonus_for_raw_top']=bool(bonus[int(np.argmin(base_score))]>0)
     o=np.argsort(m,kind='stable');best=m[o[0]]
     z.update(strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),top20=bool(l in ix and m[ix[l]]<=m[o[19]]),ms=(time.perf_counter()-t)*1000)
     if arm=='balanced':
      # Independent Python reference aggregation, not counted in latency.
      expected={}
      for n,row in enumerate(ref):
       by=expected.setdefault(row[0],{});by[row[3]]=min(int(v[len(base)+n]),by.get(row[3],30000))
      for i,label in enumerate(labs):
       ss=sorted(expected.get(label,{}).values())
       b=max(0,24-(ss[1]-int(base_score[i]))) if len(ss)>=2 else 0
       assert m[i]==max(0,int(base_score[i])-b)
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
a='balanced'
checks=dict(directional_gain=all(g(a,h,'all','paired')['n']>0 and 100*(g(a,h,'all','paired')['strict']-g('base',h,'all','paired')['strict'])>=3*g(a,h,'all','paired')['n'] for h in folds),top5_nonloss=sum(g(a,h,'all','paired')['top5']for h in folds)>=sum(g('base',h,'all','paired')['top5']for h in folds),rate_nonloss=all(100*(g('base',h,s,'paired')['strict']-g(a,h,s,'paired')['strict'])<=5*g(a,h,s,'paired')['n']for h in folds for s in (1.,1.5,2.)),speed=all(g(a,h,'all','all')['p95_ms']<=10 and g(a,h,'all','all')['p95_ms']<=2*g('base',h,'all','all')['p95_ms']for h in folds))
res=dict(scope='TRAIN-source only diagnostic, Asahi reference only, WiFi/latest held never scored, no acceptance',source_counts=counts,fold_proof=proof,stats=stats,checks=checks,pass_gate=all(checks.values()),query_rows_per_arm=sum(x['arm']=='base' for x in out))
(P/'aggregate.json').write_text(json.dumps(res,indent=2)+'\n')
print(json.dumps(dict(summary={k:v for k,v in stats.items() if '|all|' in k and k.endswith('|paired')},checks=checks,pass_gate=res['pass_gate'])))
