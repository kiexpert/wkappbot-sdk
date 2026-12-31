import pathlib,json,sqlite3,hashlib,ctypes as C,time,math,numpy as np,collections
import rank15_core as r
P=pathlib.Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
assert H((P.parent/'tech-aligned-hint-repo/aligned-hints.json').read_bytes())=='fe7a2157acafca30785dd57afcc11e9622a9e5d740bf7a2fcd8bcdc2c049b93f'
a=json.loads((P.parent/'tech-aligned-hint-repo/aligned-hints.json').read_text());h=[x for x in a['hints'] if x['split']=='TRAIN'];assert len(h)==52 and {x['source'] for x in h}=={'fex','xous'}
DB=P.parent/'public-pool-import-proof/main_pool.sqlite';assert H(DB.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
c=sqlite3.connect(DB.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
assert not {x[2] for x in base if x[2]}&{q['pcm_sha'] for x in h for q in x['observations']}
fn=C.CDLL(str(P/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
lib=C.CDLL(str(P/'libtransition.so'))
tf=lib.transition_features;tf.argtypes=[C.c_void_p,C.c_size_t,C.c_void_p];tf.restype=None
batch=lib.transition_batch;batch.argtypes=[C.c_void_p]*4+[C.c_size_t,C.c_void_p];batch.restype=C.c_int
def transitions(mat):
 v=np.empty_like(mat);tf(ptr(mat),mat.size//24,ptr(v));return v
def py_trans(q):
 def ranks(v):
  a=[5]*8
  for i in range(5):a[(int(v)>>(12-3*i))&7]=i
  return a
 def sign(a,b):return sum(1<<j if y<x else 1<<(j+8) if y>x else 0 for j,(x,y) in enumerate(zip(ranks(a),ranks(b))))
 return [0]+[sign(a,b) for a,b in zip(q[:-1],q[1:])]
def py_dtw(q,r,qt,rt):
 a=np.full((25,25),30000);a[0,0]=0
 for i in range(1,25):
  for j in range(max(1,i-4),min(24,i+4)+1):
   d=3*(int(q[i-1])^int(r[j-1])).bit_count()+(int(qt[i-1])^int(rt[j-1])).bit_count()
   a[i,j]=2*d if (i,j)==(1,1) else min(a[i-1,j-1]+2*d,a[i-1,j]+d,a[i,j-1]+d)
 return a[-1,-1]

out=[]
for held in ('fex','xous'):
 tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
 assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
 rr=base+[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr if x['observations'][0]['valid']]
 labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};ids=np.array([ix[x[0]] for x in rr]);seq=[r.unpack_codes(x[1]) for x in rr]
 mat=np.ascontiguousarray([r.sampled(s,24) for s in seq],np.uint16);tmat=transitions(mat)
 for i in (0,1,100,len(mat)-1):assert tmat[i].tolist()==py_trans(mat[i])
 paired={x['term'] for x in tr if x['observations'][0]['valid']}
 for x in te:
  for q in x['observations']:
   for arm in ('base','transition'):
    l=x['term'];z=dict(held=held,rate=q['rate'],term=l,arm=arm,paired=l in paired,known=l in ix,rank_ready=q['valid'],strict=False,top5=False,pcm_sha=q['pcm_sha'],source_start=x['start_ms'])
    if q['valid']:
     t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(rr),np.int32)
     if arm=='base':assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
     else:
      qt=transitions(qq);assert batch(ptr(qq),ptr(mat),ptr(qt),ptr(tmat),len(mat),ptr(v))==0
     vv=v.astype(float)/(4 if arm=='transition' else 1)
     elapsed=time.perf_counter()-t
     if arm=='transition':
      assert qt.tolist()==py_trans(qq)
      for i in (0,len(mat)-1):assert v[i]==py_dtw(qq,mat[i],qt,tmat[i])
     t=time.perf_counter()-elapsed
     m=np.full(len(labs),30000.);np.minimum.at(m,ids,vv);o=np.argsort(m,kind='stable');best=m[o[0]]
     z.update(top1=labs[o[0]],strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best+1e-10),top5=bool(l in ix and m[ix[l]]<=m[o[4]]+1e-10),ms=(time.perf_counter()-t)*1000,best=float(best))
    out.append(z)
def st(z):
 return dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),p95=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
stats={}
for arm in ('base','transition'):
 for held in ('fex','xous'):
  for rate in ('all',1.,1.5,2.):
   for scope in ('all','paired','oov'):
    z=[x for x in out if x['arm']==arm and x['held']==held and (rate=='all' or rate==x['rate']) and (scope=='all' or (scope=='paired' and x['paired']) or (scope=='oov' and not x['known']))]
    stats[f'{arm}|{held}|{rate}|{scope}']=st(z)
g=lambda a,h,s,t:stats[f'{a}|{h}|{s}|{t}']
checks={}
for arm in ('transition',):
 checks[arm]=dict(directional_gain=all(g(arm,h,'all','paired')['n']>0 and 100*(g(arm,h,'all','paired')['strict']-g('base',h,'all','paired')['strict'])>=3*g(arm,h,'all','paired')['n'] for h in ('fex','xous')),top5_nonloss=sum(g(arm,h,'all','paired')['top5'] for h in ('fex','xous'))>=sum(g('base',h,'all','paired')['top5'] for h in ('fex','xous')),rate_nonloss=all(100*(g('base',h,s,'paired')['strict']-g(arm,h,s,'paired')['strict'])<=5*g(arm,h,s,'paired')['n'] for h in ('fex','xous') for s in (1.,1.5,2.)),speed=all(g(arm,h,'all','all')['p95']<=10 and g(arm,h,'all','all')['p95']<=2*g('base',h,'all','all')['p95'] for h in ('fex','xous')))
prior=json.loads((P.parent/'tech-aligned-cv-repo/cv-result.json').read_text())
keys=lambda r:(r['held'],r['rate'],r['term'],r['pcm_sha'],r['source_start'])
fields=('known','paired','rank_ready','strict','top5','top1','best')
prev={keys(x):x for x in prior['rows'] if x['arm']=='base'}
assert len(prev)==sum(x['arm']=='base' for x in out)
for x in out:
 if x['arm']=='base':assert all(x.get(k)==prev[keys(x)].get(k) for k in fields),(x,prev[keys(x)])
res=dict(stats=stats,checks=checks,passes=[a for a,v in checks.items() if all(v.values())],rows=out,scope='TRAIN-source diagnostic only; no Asahi evaluation; no acceptance')
(P/'cv-result.json').write_text(json.dumps(res,indent=2))
print(json.dumps(dict(summary={k:v for k,v in stats.items() if '|all|' in k and k.endswith('|paired')},checks=checks,passes=res['passes'])))
