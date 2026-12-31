import pathlib,sys,json,hashlib,time,sqlite3,ctypes as C,numpy as np,collections
P=pathlib.Path(__file__).resolve().parent;ROOT=P.parent;sys.path.insert(0,str(ROOT/'tech-pool-audit-repo'))
import rank15_core as r
H=lambda b:hashlib.sha256(b).hexdigest()
DB=ROOT/'public-pool-import-proof/main_pool.sqlite';assert H(DB.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
a=json.loads((P/'aligned-hints.json').read_text());assert a['design_sha']=='c733ea0f9f306c99b5d41b1e655c4486d201f664382c39e00a0f79a92811a867'
assert a['model_sha']=='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498'
hints=a['hints'];assert all(x['label_role']=='INTERPRETER_AND_CAPTION_AGREEMENT_HINT' for x in hints)
tr=[x for x in hints if x['split']=='TRAIN'];te=[x for x in hints if x['split']=='TEST'];assert not {x['source_sha'] for x in tr}&{x['source_sha'] for x in te}
def sh(rows):return {o['pcm_sha'] for x in rows for o in x['observations']}
coll=sh(tr)&sh(te);assert not coll
for x in hints:
 for q in x['observations']:
  assert bool(r.valid_sequence(q['codes']))==q['valid'] and H(r.pack_codes(q['codes']))==q['rank_sha']
c=sqlite3.connect(DB.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
assert not {x[2] for x in base if x[2]}&sh(hints)
ref=[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr if x['observations'][0]['valid']]
assert len({x[2] for x in ref})==len(ref),'duplicate training PCM requires explicit quarantine before score'
assert len({x['source'] for x in tr})==4 and {x['source'] for x in te}=={'wifi'} and not a['errors']
oldref=[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr if x['source'] in ('fex','xous') and x['observations'][0]['valid']]
assert len(oldref)==52
banks={}
for name,rr in [('official',base),('old52',base+oldref),('plus_hints_train',base+ref)]:
 labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16);ids=np.array([ix[x[0]] for x in rr]);banks[name]=(labs,ix,mat,ids)
fn=C.CDLL(str(P/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
paired={x[0] for x in ref}&{x['term'] for x in te};out=[]
for x in te:
 for q in x['observations']:
  for name,(labs,ix,mat,ids) in banks.items():
   l=x['term'];z=dict(bank=name,label=l,source=x['source'],start_ms=x['start_ms'],end_ms=x['end_ms'],rate=q['rate'],pcm_sha=q['pcm_sha'],known=l in ix,paired=l in paired,rank_ready=q['valid'],strict=False,top5=False)
   if q['valid']:
    t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
    m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v);o=np.argsort(m,kind='stable')
    z.update(top1=labs[o[0]],unique=bool(m[o[0]]<m[o[1]]),strict=bool(l in ix and labs[o[0]]==l and m[o[0]]<m[o[1]]),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),ms=(time.perf_counter()-t)*1000,best=int(m[o[0]]))
   out.append(z)
stats={}
for name in banks:
 for rate in [1.,1.5,2.]:
  for scope in ['all','paired',*sorted({x['term'] for x in te})]:
   z=[x for x in out if x['bank']==name and x['rate']==rate and (scope=='all' or (scope=='paired' and x['paired']) or x['label']==scope)]
   stats[f'{name}|{rate}|{scope}']=dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),p95_ms=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
res=dict(train=len(tr),test=len(te),refs=len(ref),paired_terms=sorted(paired),source_counts={s:dict(collections.Counter(x['term'] for x in hints if x['source']==s)) for s in sorted({x['source'] for x in hints})},stats=stats,observations=out,errors=a['errors'],qualification='UNVERIFIED_HINT_MATCH_ONLY, NOT CONTINUOUS_WORD_RECOGNITION; no automatic accept; intervals conditioned on interpreter+caption agreement; no independent human adjudication')
(P/'score-result.json').write_text(json.dumps(res,indent=2));print(json.dumps({k:v for k,v in res.items() if k not in ('observations',)}))
