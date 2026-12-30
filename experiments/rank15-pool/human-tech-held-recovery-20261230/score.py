import pathlib,sys,json,hashlib,time,sqlite3,ctypes as C,numpy as np,collections
P=pathlib.Path(__file__).resolve().parent
import rank15_core as r
H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());sha=H((P/'design.json').read_bytes());assert sha=='5a2388d10c1066134c0a22d7b55936cc1159b0a3864941e3fb8c122c711011fb'
old=P/'prior.json';assert H(old.read_bytes())==d['prior_train_test_receipt_sha']
new=P/'new.json';assert H(new.read_bytes())==d['new124_receipt_sha']
o=json.loads(old.read_text());n=json.loads(new.read_text())
prior=[x for x in o['hints'] if x['split']=='TRAIN'];additional=n['hints'];assert len(prior)==77 and len(additional)==124
assert all(x['split']=='TRAIN_HINT' and not x['autoaccept'] and x['confirmed_hits']==0 for x in additional)
def sh(rows):return {o['pcm_sha'] for x in rows for o in x['observations']}
deny=sh(o['hints'])|sh(additional);deny_source={x['source_sha'] for x in o['hints']+additional}
DB=P/'main_pool.sqlite';assert H(DB.read_bytes())==d['official_db_sha']
c=sqlite3.connect(DB.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
deny|={x[2] for x in base if x[2]}
def refs(rows):return [(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in rows if x['observations'][0]['valid']]
priorref=refs(prior);addref=refs(additional);assert len(priorref)==77 and len(addref)==124 and len({x[2] for x in priorref+addref})==201
te=[];mans=[];seen=set()
for name in sorted(d['sources']):
 for off in d['segments']:
  f=P/'segments'/f'{name}-{off}.json';z=json.loads(f.read_text());s=z['source'];assert z['design_sha']==sha and z['model_sha']==d['model_sha']
  assert s['source']==name and s['segment_offset']==off and s['excerpt_samples']==1920000 and s['split']=='TEST_HINT' and s['audio_sha'] not in deny_source
  for x in z['hints']:
   assert x['source']==name and x['split']=='TEST_HINT' and x['source_sha']==s['audio_sha'] and x['term'] in d['terms'] and not x['autoaccept'] and x['confirmed_hits']==0
   assert off*1000<=x['start_ms']<x['end_ms']<=(off+120)*1000 and [q['rate'] for q in x['observations']]==[1.,1.5,2.]
   for q in x['observations']:
    assert H(r.pack_codes(q['codes']))==q['rank_sha'] and bool(r.valid_sequence(q['codes']))==q['valid']
    q['duplicate_pcm']=q['pcm_sha'] in seen or q['pcm_sha'] in deny;seen.add(q['pcm_sha'])
   te.append(x)
  s['checkpoint_sha']=H(f.read_bytes());mans.append(s)
assert len(mans)==10 and len({(x['source'],x['start_ms'],x['end_ms']) for x in te})==len(te)
banks={}
for name,rr in [('official',base),('prior77',base+priorref),('plus201',base+priorref+addref)]:
 labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)}
 mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16);ids=np.array([ix[x[0]] for x in rr]);banks[name]=(labs,ix,mat,ids)
fn=C.CDLL(str(P/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
out=[]
for x in te:
 for q in x['observations']:
  if q['duplicate_pcm']:continue
  for name,(labs,ix,mat,ids) in banks.items():
   l=x['term'];z=dict(bank=name,label=l,source=x['source'],start_ms=x['start_ms'],end_ms=x['end_ms'],rate=q['rate'],pcm_sha=q['pcm_sha'],known=l in ix,rank_ready=q['valid'],strict=False,top5=False)
   if q['valid']:
    t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
    m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v);o1=np.argsort(m,kind='stable')
    z.update(top1=labs[o1[0]],unique=bool(m[o1[0]]<m[o1[1]]),strict=bool(l in ix and labs[o1[0]]==l and m[o1[0]]<m[o1[1]]),top5=bool(l in ix and m[ix[l]]<=m[o1[4]]),ms=(time.perf_counter()-t)*1000,best=int(m[o1[0]]))
   out.append(z)
stats={}
for bank in banks:
 for rate in [1.,1.5,2.]:
  for scope in ['all','source:craft','source:onebit','known_prior','new_label','unknown_plus',*sorted({'term:'+x['term'] for x in te})]:
   z=[x for x in out if x['bank']==bank and x['rate']==rate and (scope=='all' or (scope.startswith('source:') and x['source']==scope[7:]) or (scope=='known_prior' and x['label'] in banks['prior77'][1]) or (scope=='new_label' and x['label'] not in banks['prior77'][1] and x['label'] in banks['plus201'][1]) or (scope=='unknown_plus' and x['label'] not in banks['plus201'][1]) or (scope.startswith('term:') and x['label']==scope[5:]))]
   stats[f'{bank}|{rate}|{scope}']=dict(n=len(z),known=sum(x['known'] for x in z),oov=sum(not x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),p95_ms=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
res=dict(official_refs=3580,prior_refs=77,additional_refs=124,test_intervals=len(te),test_observations=sum(len(x['observations']) for x in te),duplicate_pcm=sum(q['duplicate_pcm'] for x in te for q in x['observations']),sources=mans,source_counts={s:dict(collections.Counter(x['term'] for x in te if x['source']==s)) for s in d['sources']},stats=stats,observations=out,qualification='UNVERIFIED INTERPRETER+CAPTION HINT MATCH ONLY; no continuous lexical recognition, no autoaccept, no confirmed hits, no production.')
(P/'aligned-hints.json').write_text(json.dumps(dict(design_sha=sha,sources=mans,hints=te),indent=2))
(P/'score-result.json').write_text(json.dumps(res,indent=2));print(json.dumps({k:v for k,v in res.items() if k not in ('observations','sources')}))
