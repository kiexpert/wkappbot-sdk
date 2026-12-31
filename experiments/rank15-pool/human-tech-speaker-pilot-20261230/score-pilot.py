import json,pathlib,hashlib,numpy as np,sqlite3,ctypes as C,time,collections
import rank15_core as r
P=pathlib.Path('.');H=lambda b:hashlib.sha256(b).hexdigest()
plan=json.loads((P/'pilot-plan.json').read_text());assert H((P/'pilot-plan.json').read_bytes())=='e2973c52cdc2e39c06de246b163f83a4d6ce85b7eb3535ce314b1cc8ed9c4c5a'
a=json.loads((P/'pilot-acquired.json').read_text());rows=a['rows'];assert len({x['sha1'] for x in rows})==len(rows)
assert all(any(p['sha1']==x['sha1'] and p['split']==x['split'] and p['speaker_q']==x['speaker_q'] for p in plan['rows']) for x in rows)
assert not {x['speaker_q'] for x in rows if x['split']=='TRAIN'}&{x['speaker_q'] for x in rows if x['split']=='TEST'}
# Only actual acquired 1x valid train references. No dependent speed augmentation; all held rates remain separate observations.
# If source collision across split, exclude all rows whose transformed source hash intersects another split before ranking.
tr=[x for x in rows if x['split']=='TRAIN'];te=[x for x in rows if x['split']=='TEST']
coll={v['pcm_sha'] for x in tr for v in x['observations']}&{v['pcm_sha'] for x in te for v in x['observations']}
tr=[x for x in tr if not any(v['pcm_sha'] in coll for v in x['observations'])];te=[x for x in te if not any(v['pcm_sha'] in coll for v in x['observations'])]
paired={x['term'] for x in tr if x['observations'][0]['valid']}&{x['term'] for x in te if x['observations'][0]['valid']}
c=sqlite3.connect((P/'main_pool.sqlite').resolve().as_uri()+'?mode=ro&immutable=1',uri=True);assert H((P/'main_pool.sqlite').read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
deny={x[2] for x in base if x[2]}
assert not deny&{v['pcm_sha'] for x in rows for v in x['observations']}
ref=[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr if x['observations'][0]['valid']]
banks={}
for name,rr in [('official',base),('plus_real_train',base+ref)]:
 labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16);ids=np.array([ix[x[0]] for x in rr]);banks[name]=(labs,ix,mat,ids)
fn=C.CDLL(str(P.resolve()/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int
ptr=lambda a:C.c_void_p(a.ctypes.data)
out=[]
for x in te:
 for q in x['observations']:
  for name,(labs,ix,mat,ids) in banks.items():
   l=x['term'];z=dict(bank=name,label=l,source_sha=x['source_sha256'],speaker_q=x['speaker_q'],rate=q['rate'],pcm_sha=q['pcm_sha'],known=l in ix,paired=l in paired,rank_ready=q['valid'],strict=False,top5=False)
   if q['valid']:
    t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
    m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v);o=np.argsort(m,kind='stable')
    z.update(top1=labs[o[0]],unique=bool(m[o[0]]<m[o[1]]),strict=bool(l in ix and labs[o[0]]==l and m[o[0]]<m[o[1]]),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),ms=(time.perf_counter()-t)*1000,best=int(m[o[0]]))
   out.append(z)
stats={}
for name in banks:
 for rate in [1.,1.5,2.]:
  for scope in ['all','paired','unpaired']:
   z=[x for x in out if x['bank']==name and x['rate']==rate and (scope=='all' or x['paired']==(scope=='paired'))]
   stats[f'{name}|{rate}|{scope}']=dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),p95_ms=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
res=dict(train=len(tr),held=len(te),new_refs=len(ref),paired_terms=sorted(paired),collisions=len(coll),errors=a['errors'],speakers={s:sorted({x['speaker_q'] for x in rows if x['split']==s}) for s in ['TRAIN','TEST']},stats=stats,observations=out,qualification='candidate-only author-provided Lingua Libre isolated filename metadata, no independent audio adjudication, no active standard, no syntax decoder; rates dependent, technical meaning ambiguous')
(P/'pilot-result.json').write_text(json.dumps(res,indent=2));print(json.dumps({k:v for k,v in res.items() if k!='observations'}))
