import pathlib,json,hashlib,sqlite3,ctypes as C,time,numpy as np
import rank15_core as r
P=pathlib.Path('.');H=lambda b:hashlib.sha256(b).hexdigest()
assert H((P/'pilot-acquired.json').read_bytes())=='147f4bb88eae6104bff7358799a39d6c37a30b0eec3716db7cc519add49cca55'
rows=[x for x in json.loads((P/'pilot-acquired.json').read_text())['rows'] if x['split']=='TRAIN'];assert len(rows)==7 and len({x['speaker_q'] for x in rows})==6
# Test never inspected, no tuning.
c=sqlite3.connect((P/'main_pool.sqlite').resolve().as_uri()+'?mode=ro&immutable=1',uri=True);assert H((P/'main_pool.sqlite').read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
assert not {x[2] for x in base if x[2]}&{v['pcm_sha'] for x in rows for v in x['observations']}
ptr=lambda a:C.c_void_p(a.ctypes.data)
old=C.CDLL(str(P.resolve()/'libdtw.so')).wk_dtw24_batch;old.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];old.restype=C.c_int
lib=C.CDLL(str(P.resolve()/'rankfoot.so'));enc=lib.wk_rankfoot_encode;enc.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t];enc.restype=None
new=lib.wk_rankfoot_batch;new.argtypes=old.argtypes;new.restype=C.c_int
def encode(a):
 out=np.empty(a.shape+(8,),np.uint8);enc(ptr(a),ptr(out),a.size);return out
out=[]
for row in rows:
 tr=[x for x in rows if x['speaker_q']!=row['speaker_q'] and x['observations'][0]['valid']]
 assert not {v['pcm_sha'] for x in tr for v in x['observations']}&{v['pcm_sha'] for v in row['observations']}
 rr=base+[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr]
 labels=sorted({x[0] for x in rr});ix={v:i for i,v in enumerate(labels)};ids=np.array([ix[x[0]] for x in rr]);mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16);fmat=encode(mat)
 paired=row['term'] in {x['term'] for x in tr}
 for q in row['observations']:
  for name,fn,data in [('base',old,mat),('foot',new,fmat)]:
   l=row['term'];a=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);t=time.perf_counter();a=encode(a) if name=='foot' else a
   v=np.empty(len(rr),np.int32);assert fn(ptr(a),ptr(data),len(rr),ptr(v))==0
   m=np.full(len(labels),30000,np.int32);np.minimum.at(m,ids,v);o=np.argsort(m,kind='stable');ms=(time.perf_counter()-t)*1000
   out.append(dict(label=l,speaker=row['speaker_q'],source_sha=row['source_sha256'],pcm_sha=q['pcm_sha'],paired=paired,rate=q['rate'],arm=name,top1=labels[o[0]],strict=bool(l in ix and labels[o[0]]==l and m[o[0]]<m[o[1]]),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),ms=ms))
stats={}
for arm in ('base','foot'):
 for rate in (1.,1.5,2.):
  for scope in ('all','paired','compiler','binary'):
   z=[x for x in out if x['arm']==arm and x['rate']==rate and (scope=='all' or (scope=='paired' and x['paired']) or x['label']==scope)]
   stats[f'{arm}|{rate}|{scope}']=dict(n=len(z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),p95=float(np.percentile([x['ms'] for x in z],95)))
get=lambda a,s,t:stats[f'{a}|{s}|{t}']
checks={'one_source_gain':get('foot',1.,'paired')['strict']>=get('base',1.,'paired')['strict']+1,'rate_term_nonloss':all(get('foot',s,t)['strict']>=get('base',s,t)['strict'] for s in (1.,1.5,2.) for t in ('paired','compiler','binary')),'top5_nonloss':all(get('foot',s,'paired')['top5']>=get('base',s,'paired')['top5'] for s in (1.,1.5,2.)),'latency':all(get('foot',s,'all')['p95']<=10 for s in (1.,1.5,2.))}
res=dict(stats=stats,gate=checks,pass_=all(checks.values()),rows=out,scope='TRAIN-only feasibility, actual metadata-labelled sources, no independent external evaluation or autoaccept')
(P/'train-cv-result.json').write_text(json.dumps(res,indent=2));print(json.dumps(dict(stats=stats,checks=checks,pass_=res['pass_'])))
