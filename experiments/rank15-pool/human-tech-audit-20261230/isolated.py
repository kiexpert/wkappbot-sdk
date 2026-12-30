import sqlite3, json, hashlib, numpy as np, ctypes as C, time, pathlib
import rank15_core as r
H=lambda b:hashlib.sha256(b).hexdigest()
p=pathlib.Path(__file__).parent
c=sqlite3.connect((p/'main_pool.sqlite').as_uri()+'?mode=ro&immutable=1',uri=True)
assert H((p/'main_pool.sqlite').read_bytes())=='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc'
assert c.execute('pragma quick_check').fetchone()==('ok',)
rs=c.execute("select label,origin,source,frames_blob,pcm_sha256,code_count,frames_sha256 from tokens where lang='ko' order by id").fetchall()
# Exclude all nonlexical rows, song origin, benchmark controls; only existing speech-labelled Hangul single-syllable records.
selected=[x for x in rs if len(x[0])==1 and 0xac00<=ord(x[0])<=0xd7a3 and x[1]!='SONG_CODEC_R1' and x[2] in ('espeak-wasm','espeak-native')]
banks={}
for name,rows in [('CAN2',[x for x in selected if x[1]=='WK15CAN2']),('POOL_LEXICAL',selected)]:
 labels=sorted({x[0] for x in rows});ix={l:i for i,l in enumerate(labels)}
 for l,origin,src,blob,pcm,count,sha in rows:
  assert r.valid_sequence(r.unpack_codes(blob))
  if count is not None:assert count==len(blob)//2
  if sha is not None:assert H(blob)==sha
 mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[3]),24) for x in rows],np.uint16)
 banks[name]=(labels,np.array([ix[x[0]] for x in rows]),mat,{x[4] for x in rows if x[4]})
fn=C.CDLL(str(p/'libdtw.so')).wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int
ptr=lambda a:C.c_void_p(a.ctypes.data)
q=json.loads((p/'human.json').read_text());assert len(q)==100 and len({x['source_family'] for x in q})==20
# 1/1.5/2 fixed query rate, exact existing independently acquired speech features; 20 sources but same conservative speaker group.
out=[]
for row in q:
 if row['rate'] not in (1.,1.5,2.):continue
 assert r.valid_sequence(row['codes']) and row['confirmed_hit']==0 and not row['auto_accept']
 query=np.ascontiguousarray(r.sampled(row['codes'],24),np.uint16)
 for name,(labels,ix,mat,deny) in banks.items():
  assert row['pcm_sha256'] not in deny
  t=time.perf_counter();v=np.empty(len(mat),np.int32);assert fn(ptr(query),ptr(mat),len(mat),ptr(v))==0
  m=np.full(len(labels),30000,np.int32);np.minimum.at(m,ix,v);order=np.argsort(m,kind='stable')
  elapsed=(time.perf_counter()-t)*1000
  l=row['spelling'];known=l in labels
  top=labels[order[0]];ties=int(np.sum(m==m[order[0]]))
  out.append(dict(bank=name,rate=row['rate'],label=l,query_sha=row['pcm_sha256'],source_sha1=row['source_sha1'],known=known,top1=top,unique=ties==1,strict=known and ties==1 and top==l,top5=bool(known and m[labels.index(l)]<=m[order[4]]),distance=int(m[order[0]]),ms=elapsed))
stats={}
for name,(labels,ix,mat,deny) in banks.items():
 for rate in (1.,1.5,2.):
  z=[a for a in out if a['bank']==name and a['rate']==rate];stats[f'{name}|{rate}']=dict(n=len(z),known=sum(a['known'] for a in z),strict=sum(a['strict'] for a in z),top5=sum(a['top5'] for a in z),p95_ms=float(np.percentile([a['ms'] for a in z],95)))
res=dict(stats=stats,bank={n:dict(rows=len(v[2]),labels=len(v[0])) for n,v in banks.items()},observations=out,qualification='review-only filename labels, same conservative speaker group; no human additions or active recognition',source_bank_sha='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc')
(p/'isolated-result.json').write_text(json.dumps(res,ensure_ascii=False,indent=2));print(json.dumps(stats));print(res['bank'])
