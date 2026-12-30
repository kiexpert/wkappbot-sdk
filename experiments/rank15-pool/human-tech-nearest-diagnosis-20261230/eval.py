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
folds=('fex','xous','zen','build','manufacture')
def make_refs(tr):
 return [(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha'],x['source']) for x in tr if x['observations'][0]['valid']]
def collision(rr):
 raw=collections.defaultdict(list);sampled=collections.defaultdict(list)
 for label,blob,_,src in rr:
  raw[blob].append((label,src));sampled[r.pack_codes(r.sampled(r.unpack_codes(blob),24))].append((label,src))
 def info(groups):
  cross=[g for g in groups.values() if len({x[0] for x in g})>1]
  return dict(distinct=len(groups),aliases=sum(len(g)>1 for g in groups.values()),cross_label_groups=len(cross),cross_label_links=sum(map(len,cross)),max_distinct_labels=max([len({z[0]for z in g}) for g in cross],default=0),cross_family_groups=sum(len({z[0]for z in g})>1 and any(z[1]=='official' for z in g) and any(z[1]!='official' for z in g)for g in cross))
 return {'raw':info(raw),'sampled24':info(sampled)}
def source_stats(rr):
 seq=[r.unpack_codes(x[1])for x in rr]; flat=[v for row in seq for v in row];count=len(flat)
 slots=np.zeros((5,8),int)
 for v in flat:
  for i in range(5):slots[i,(v>>(12-3*i))&7]+=1
 return dict(refs=len(rr),labels=len({x[0]for x in rr}),code_count=count,distinct_codes=len(set(flat)),median_codes_per_ref=float(np.median([len(x)for x in seq])),slot_fraction=(slots/max(1,count)).tolist())
full=base+make_refs(h);collision_proof={'all_train':collision(full),'official':collision(base),'real':collision(make_refs(h))}
coverage={l:{x[3] for x in full if x[0]==l}for l in {x[0]for x in full}}
coverage_stats=dict(labels=len(coverage),official_only=sum(v=={'official'} for v in coverage.values()),real_only=sum('official' not in v for v in coverage.values()),both=sum('official'in v and len(v)>1 for v in coverage.values()),distinct_real_source_count_hist=dict(collections.Counter(len(v-{'official'})for v in coverage.values())))
out=[];fold_proof={}
def family(v,mask):
 if not mask.any():return 'none'
 best=v[mask].min();idx=np.flatnonzero(mask&(v==best))
 off=bool((idx<len(base)).any());real=bool((idx>=len(base)).any())
 return 'both' if off and real else 'official' if off else 'real'
for held in folds:
 tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
 assert not {x['source_sha'] for x in tr}&{x['source_sha'] for x in te}
 assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
 ref=make_refs(tr);rr=base+ref;labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};ids=np.asarray([ix[x[0]] for x in rr],dtype=np.int64)
 mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16)
 rawmap=collections.defaultdict(set);samplemap=collections.defaultdict(set)
 for i,row in enumerate(rr):
  rawmap[row[1]].add(row[0]);samplemap[mat[i].tobytes()].add(row[0])
 paired={x[0] for x in ref};fold_proof[held]={'refs':len(rr),'real_refs':len(ref),'labels':len(labs),'collisions':collision(rr)}
 for x in te:
  for q in x['observations']:
   l=x['term'];z=dict(held=held,rate=q['rate'],known=l in ix,paired=l in paired,ready=q['valid'],strict=False,top5=False,top20=False)
   if not q['valid']:out.append(z);continue
   qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(rr),np.int32);assert fn(ptr(qq),ptr(mat),len(rr),ptr(v))==0
   for i in (0,len(mat)-1):assert v[i]==r.dtw24_scalar(qq,mat[i])
   m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v)
   sv=np.sort(m);best=sv[0];tie=int((m==best).sum());raw=rawmap.get(r.pack_codes(q['codes']),set());sm=samplemap.get(qq.tobytes(),set())
   z.update(nearest_family=family(v,np.ones(len(v),bool)),best=best/48,margin=(sv[1]-best)/48,top_tie=tie,raw_exact_any=bool(raw),sample_exact_any=bool(sm),raw_exact_other=bool(raw-{l}),sample_exact_other=bool(sm-{l}),raw_exact_true=l in raw,sample_exact_true=l in sm)
   if l in ix:
    i=ix[l];true=m[i];other=m[np.arange(len(labs))!=i].min();gap=(other-true)/48
    z.update(strict=bool(gap>0),top5=bool(true<=sv[4]),top20=bool(true<=sv[19]),true=true/48,impostor=other/48,gap=gap,true_family=family(v,ids==i),impostor_family=family(v,ids!=i))
    z['nearest_is_real_wrong']=bool(gap<0 and z['impostor_family']=='real')
   out.append(z)

def quants(x):
 if not x:return None
 return dict(p05=float(np.percentile(x,5)),p50=float(np.median(x)),p95=float(np.percentile(x,95)))
def stats(rows):
 y=[x for x in rows if x['ready']];k=[x for x in y if x['known']]
 def hist(key,xs):return dict(collections.Counter(x[key] for x in xs))
 return dict(n=len(rows),known=sum(x['known']for x in rows),ready=len(y),strict=sum(x['strict']for x in rows),top5=sum(x['top5']for x in rows),top20=sum(x['top20']for x in rows),nearest_family=hist('nearest_family',y),true_family=hist('true_family',k),impostor_family=hist('impostor_family',k),known_gap_counts=dict(wins=sum(x['gap']>0 for x in k),tie=sum(x['gap']==0 for x in k),impostor_wins=sum(x['gap']<0 for x in k)),known_gap=quants([x['gap']for x in k]),true_distance=quants([x['true']for x in k]),impostor_distance=quants([x['impostor']for x in k]),nearest_distance=quants([x['best']for x in y]),nearest_margin=quants([x['margin']for x in y]),top_label_ties=sum(x['top_tie']>1 for x in y),exact_hits={a:sum(x[a]for x in y)for a in ('raw_exact_any','sample_exact_any','raw_exact_true','sample_exact_true','raw_exact_other','sample_exact_other')},strict_errors_nearest_real=sum(x['nearest_is_real_wrong']for x in k))
stats_all={}
for held in ('all',*folds):
 for rate in ('all',1.,1.5,2.):
  for scope in ('all','paired','oov','known','known_wrong','known_tie','known_strict'):
   rows=[x for x in out if (held=='all' or x['held']==held) and (rate=='all' or rate==x['rate']) and (scope=='all' or (scope=='paired' and x['paired']) or (scope=='oov' and not x['known']) or (scope=='known' and x['known']) or (scope=='known_wrong' and x['known'] and x.get('gap',0)<0) or (scope=='known_tie' and x['known'] and x.get('gap',1)==0) or (scope=='known_strict' and x['known'] and x['strict']))]
   stats_all[f'{held}|{rate}|{scope}']=stats(rows)
prev=json.loads((P.parent/'tech-source-balanced/aggregate.json').read_text())['stats']
for held in folds:
 for rate in ('all',1.,1.5,2.):
  for scope in ('all','paired','oov'):
   for k in ('n','known','ready','strict','top5','top20'):assert stats_all[f'{held}|{rate}|{scope}'][k]==prev[f'base|{held}|{rate}|{scope}'][k]
res=dict(scope='exact baseline diagnostic only, no new ranking or thresholds',source_counts=counts,reference_collision=collision_proof,fold_proof=fold_proof,coverage=coverage_stats,source_representation={'official':source_stats(base),'real':source_stats(make_refs(h)),'band_fft_bin_counts':[int(len(x)) for x in r.BAND_BINS],'power_floor':r.POWER_FLOOR,'max_codes':r.MAX_CODES},stats=stats_all,query_rows=len(out))
(P/'aggregate.json').write_text(json.dumps(res,indent=2,default=lambda x:x.item())+'\n')
print(json.dumps({k:res[k] for k in ('coverage','reference_collision','source_representation')},indent=2))
for k in ('all|all|all','all|all|known','all|all|known_wrong','all|all|oov'):print(k,json.dumps(stats_all[k],default=lambda x:x.item()))
