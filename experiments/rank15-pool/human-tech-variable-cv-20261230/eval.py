import pathlib,json,sqlite3,hashlib,ctypes as C,time,math,numpy as np,collections
import rank15_core as r
P=pathlib.Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
assert H((P.parent/'tech-align-diverse/aligned-hints.json').read_bytes())=='544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7'
a=json.loads((P.parent/'tech-align-diverse/aligned-hints.json').read_text());h=[x for x in a['hints'] if x['split']=='TRAIN'];assert len(h)==77 and {x['source'] for x in h}=={'fex','xous','asahi','zen'}
assert not a['errors']
for x in h:
 for q in x['observations']:
  assert bool(r.valid_sequence(q['codes']))==q['valid'] and H(r.pack_codes(q['codes']))==q['rank_sha']
DB=P.parent/'public-pool-import-proof/main_pool.sqlite';assert H(DB.read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
c=sqlite3.connect(DB.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
base=c.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id").fetchall();assert len(base)==3580
assert not {x[2] for x in base if x[2]}&{q['pcm_sha'] for x in h for q in x['observations']}
fn=C.CDLL(str(P/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
lib=C.CDLL(str(P/'libvariable.so'));vb=lib.wk_variable_batch;vb.argtypes=[C.c_void_p,C.c_int,C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];vb.restype=C.c_int
def py_dtw(q,r):
 m,n=len(q),len(r);w=min(1.,4/24+max(1/m,1/n));a=np.full((m+1,n+1),30000);a[0,0]=0
 for i in range(1,m+1):
  for j in range(1,n+1):
   if abs(i/m-j/n)>w+1e-10:continue
   d=(int(q[i-1])^int(r[j-1])).bit_count()
   a[i,j]=2*d if (i,j)==(1,1) else min(a[i-1,j-1]+2*d,a[i-1,j]+d,a[i,j-1]+d)
 return a[-1,-1]/(m+n)

out=[]
for held in ('fex','xous','zen'):
 tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
 assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
 rr=base+[(x['term'],r.pack_codes(x['observations'][0]['codes']),x['observations'][0]['pcm_sha']) for x in tr if x['observations'][0]['valid']]
 labs=sorted({x[0] for x in rr});ix={l:i for i,l in enumerate(labs)};ids=np.array([ix[x[0]] for x in rr]);seq=[r.unpack_codes(x[1]) for x in rr]
 mat=np.ascontiguousarray([r.sampled(s,24) for s in seq],np.uint16);offset=np.ascontiguousarray(np.r_[0,np.cumsum([len(s) for s in seq])],np.int32);flat=np.ascontiguousarray(np.concatenate(seq),np.uint16)
 paired={x['term'] for x in tr if x['observations'][0]['valid']}
 for x in te:
  for q in x['observations']:
   for arm in ('base','variable'):
    l=x['term'];z=dict(held=held,rate=q['rate'],term=l,arm=arm,paired=l in paired,known=l in ix,rank_ready=q['valid'],strict=False,top5=False,top20=False,pcm_sha=q['pcm_sha'],source_start=x['start_ms'])
    if q['valid']:
     t=time.perf_counter()
     if arm=='base':
      qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(rr),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0;vv=v.astype(float)/48
     else:
      qq=np.ascontiguousarray(q['codes'],np.uint16);vv=np.empty(len(rr),np.float64);assert vb(ptr(qq),len(qq),ptr(flat),ptr(offset),len(rr),ptr(vv))==0
     elapsed=time.perf_counter()-t
     assert np.isfinite(vv).all() and (vv<=15).all()
     if arm=='variable':
      for i in (0,len(rr)-1):assert abs(vv[i]-py_dtw(qq,seq[i]))<1e-12
     t=time.perf_counter()-elapsed
     m=np.full(len(labs),30000.);np.minimum.at(m,ids,vv);o=np.argsort(m,kind='stable');best=m[o[0]]
     z.update(top1=labs[o[0]],strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best+1e-10),top5=bool(l in ix and m[ix[l]]<=m[o[4]]+1e-10),top20=bool(l in ix and m[ix[l]]<=m[o[19]]+1e-10),ms=(time.perf_counter()-t)*1000,best=float(best))
    out.append(z)
def st(z):
 return dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),top20=sum(x['top20'] for x in z),p95=float(np.percentile([x['ms'] for x in z if 'ms' in x],95)) if any('ms' in x for x in z) else None)
stats={}
for arm in ('base','variable'):
 for held in ('fex','xous','zen'):
  for rate in ('all',1.,1.5,2.):
   for scope in ('all','paired','oov'):
    z=[x for x in out if x['arm']==arm and x['held']==held and (rate=='all' or rate==x['rate']) and (scope=='all' or (scope=='paired' and x['paired']) or (scope=='oov' and not x['known']))]
    stats[f'{arm}|{held}|{rate}|{scope}']=st(z)
g=lambda a,h,s,t:stats[f'{a}|{h}|{s}|{t}']
checks={}
for arm in ('variable',):
 checks[arm]=dict(directional_gain=all(g(arm,h,'all','paired')['n']>0 and 100*(g(arm,h,'all','paired')['strict']-g('base',h,'all','paired')['strict'])>=3*g(arm,h,'all','paired')['n'] for h in ('fex','xous','zen')),top5_nonloss=sum(g(arm,h,'all','paired')['top5'] for h in ('fex','xous','zen'))>=sum(g('base',h,'all','paired')['top5'] for h in ('fex','xous','zen')),rate_nonloss=all(100*(g('base',h,s,'paired')['strict']-g(arm,h,s,'paired')['strict'])<=5*g(arm,h,s,'paired')['n'] for h in ('fex','xous','zen') for s in (1.,1.5,2.)),speed=all(g(arm,h,'all','all')['p95']<=10 and g(arm,h,'all','all')['p95']<=2*g('base',h,'all','all')['p95'] for h in ('fex','xous','zen')))
res=dict(stats=stats,checks=checks,passes=[a for a,v in checks.items() if all(v.values())],rows=out,scope='TRAIN-source diagnostic only; Asahi fixed reference never scored; WiFi excluded; no acceptance',source_counts=dict(collections.Counter(x['source'] for x in h)),paired_terms={held:sorted({x['term'] for x in h if x['source']==held}&{x['term'] for x in h if x['source']!=held}) for held in ('fex','xous','zen')})
(P/'cv-result.json').write_text(json.dumps(res,indent=2))
print(json.dumps(dict(summary={k:v for k,v in stats.items() if '|all|' in k and k.endswith('|paired')},checks=checks,passes=res['passes'])))
