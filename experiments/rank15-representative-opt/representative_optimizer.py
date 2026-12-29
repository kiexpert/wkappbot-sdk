"""Read-only experimental Rank15 representative selector. No canonical labels or DB writes."""
import argparse,base64,collections,gzip,hashlib,importlib.util,json,pathlib,random,time
try:
    import numpy as np
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
EXPECTED_BLOB='a4ea4ad21627554416d493d0aeb4e0330c14fe61'
def load_core(path):
 p=pathlib.Path(path); b=p.read_bytes()
 if hashlib.sha1(b'blob '+str(len(b)).encode()+b'\0'+b).hexdigest()!=EXPECTED_BLOB:raise ValueError('unverified Rank15 comparator source')
 s=importlib.util.spec_from_file_location('verified_rank15_core',p);r=importlib.util.module_from_spec(s);s.loader.exec_module(r);return r
def sha(x):return hashlib.sha256(x).hexdigest()
def load_rows(paths,core):
 rows=[];identities={};bad=0;dupes=0
 for path in paths:
  with (gzip.open(path,'rt') if str(path).endswith('.gz') else open(path)) as f:
   for line in f:
    record=json.loads(line);cid=record['candidate_sha256'];raw=json.dumps(record,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode();sig=sha(raw)
    if cid in identities:
     if identities[cid]!=sig:raise ValueError('conflicting candidate identity: '+cid)
     dupes+=1;continue
    identities[cid]=sig
    if not record.get('frames_base64'):bad+=1;continue
    blob=base64.b64decode(record['frames_base64'],validate=True)
    if sha(blob)!=record['frames_sha256']:raise ValueError('frame hash mismatch: '+cid)
    codes=core.unpack_codes(blob)
    if not core.valid_sequence(codes):raise ValueError('invalid Rank15 sequence: '+cid)
    source=record.get('source_pcm_wav_sha256') or record.get('source_url') or record.get('origin')
    if not isinstance(source,str) or not source:raise ValueError('missing or non-string source provenance')
    url=record.get('source_url') or '';origin=record.get('origin') or '';pcm_source=record.get('source_pcm_wav_sha256') or ''
    if any(not isinstance(x,str) for x in (url,origin,pcm_source)):raise ValueError('unsupported source provenance type')
    rows.append({'id':cid,'src':source,'url':url,'origin':origin,'pcm_source':pcm_source,'domain':record.get('domain') or record.get('source_domain') or record.get('lang_hint','unknown-domain'),'rate':str(record.get('rate_schedule')),'noise':str(record.get('noise_augmentation')),'codes':np.asarray(core.sampled(codes,24),np.uint16),'coarse':np.asarray(core.sampled(codes,8),np.uint16),'verified_label':str(record['label']) if record.get('label_verified') is True and isinstance(record.get('label'),str) and record['label'] else None,'label_lang':str(record.get('lang_hint') or record.get('lang') or 'unknown')})
 return rows,{'records_seen':len(identities)+dupes,'duplicate_id_records':dupes,'null_frame_candidates':bad,'valid_candidates':len(rows)}
def strata(rows):
 g=collections.defaultdict(list)
 for r in rows:
  key=('verified-label',r['label_lang'],r['verified_label'],'all-observed-variants') if r.get('verified_label') else (r['src'],r['domain'],r['rate'],r['noise'])
  g[key].append(r)
 return g
def sample_n(rows,m,seed):return random.Random(seed).sample(rows,min(m,len(rows)))
def cohort(rows,cap,seed):
 out=[]
 for i,(k,x) in enumerate(sorted(strata(rows).items())):
  u={}
  for r in x:
   b=r['codes'].tobytes()
   if b in u:u[b][1]+=1
   else:u[b]=[r,1]
  entries=sorted(u.values(),key=lambda t:(-t[1],t[0]['id']));head=entries[:min(6,cap,len(entries))]
  picked=head+sample_n(entries[len(head):],max(0,cap-len(head)),seed+i)
  out.append((k,picked,len(x),len(entries)))
 return out
def tail_cost(dist,w,tail_fraction=.1):
 # weighted upper-tail mean (including fractional weight at boundary)
 order=np.argsort(-dist,kind='stable'); rem=float(sum(w))*tail_fraction;acc=0;initial=rem
 for i in order:
  take=min(rem,float(w[i]));acc+=take*float(dist[i]);rem-=take
  if rem<=0:break
 return acc/initial if initial else 0.
def cost(nearest,w,alpha):
 return float(nearest@w)/float(w.sum())+alpha*tail_cost(nearest,w)
def select_rows(D,weights,budget,alpha=0.,candidate_ids=None):
 n=len(D);selected=[];current=np.full(len(weights),np.inf)
 for _ in range(min(n,budget)):
  costs=[cost(np.minimum(current,D[j]),weights,alpha) if j not in selected else np.inf for j in range(n)]
  j=int(np.argmin(costs));selected.append(j);current=np.minimum(current,D[j])
 return selected,current
def coarse_shortlist(C,w,rr,s,shift):
 n=len(rr);C=C.astype(np.float64);anchor=int(np.argmin(C@w));pen=C[anchor].astype(np.int32)
 buckets=pen>>shift;selected=[anchor];reasons={anchor:'coarse-weighted-anchor'};cur=C[anchor].copy()
 while len(selected)<min(s,n):
  options=[i for i in range(n) if i not in selected]
  # Greedy coarse coverage with alternating tail witness. Favor new buckets only as weak tie-breaker,
  # never omit exact rerank. Weight tail 0.20 for shortlist geometry; final objective independently tuned.
  represented={int(buckets[i]) for i in selected}
  if len(selected)%4==3:
   chosen=max(options,key=lambda i:(float(cur[i]),int(buckets[i]) not in represented,float(1/w[i]),rr[i]['id']))
   why='coarse-farthest-tail-witness'
  else:
   chosen=min(options,key=lambda i:(cost(np.minimum(cur,C[i]),w,.20)-(.4 if int(buckets[i]) not in represented else 0.),rr[i]['id']))
   why='coarse-coverage-new-bucket' if int(buckets[chosen]) not in represented else 'coarse-coverage'
  selected.append(chosen);reasons[chosen]=why;cur=np.minimum(cur,C[chosen])
 return selected,reasons,anchor,buckets
def optimize_group(rr,w,core,budget,shortlist,shift,tail):
 t=time.perf_counter();w=np.asarray(w,np.float64);a=np.stack([r['codes'] for r in rr]);q=np.stack([r['coarse'] for r in rr])
 C=core.POPCOUNT[np.bitwise_xor(q[:,None,:],q[None,:,:])].sum(axis=2)
 ix,reason,anchor,buckets=coarse_shortlist(C,w,rr,max(shortlist,budget),shift)
 pre=time.perf_counter();D=np.stack([core.dtw24_batch(a[i],a) for i in ix])
 mid=time.perf_counter();chosen,nearest=select_rows(D,w,budget,tail);ret=[]
 for j in chosen:
  i=ix[j];ret.append({'id':rr[i]['id'],'reason':reason[i]+' | exact-dtw24-coverage-tail','proxy_penalty_bucket':int(buckets[i])})
 end=time.perf_counter()
 return ret,{'exact_calls':len(ix),'exact_pairs':len(ix)*len(rr),'full_pairs':len(rr)**2,'coarse_seconds':pre-t,'exact_seconds':mid-pre,'rerank_seconds':end-mid,'train_mean':float(nearest@w)/float(w.sum()),'train_tail':tail_cost(nearest,w),'anchor_id':rr[anchor]['id'],'shortlist_size':len(ix)}
def exact_greedy_cached(D,w,budget):
 # Same weighted-nearest facility objective/ties as the original implementation.
 # Vectorized, reuses nearest vector across selections; matrix scores stay exact.
 D=np.asarray(D,np.float64);w=np.asarray(w,np.float64);selected=[];nearest=np.full(len(w),np.inf)
 for _ in range(min(budget,len(D))):
  scores=np.minimum(nearest[None,:],D)@w
  scores[selected]=np.inf
  j=int(np.argmin(scores));selected.append(j);nearest=np.minimum(nearest,D[j])
 return selected,nearest
def full_group(rr,w,core,budget,tail=0.):
 t=time.perf_counter();w=np.asarray(w,np.float64);a=np.stack([r['codes'] for r in rr])
 D=np.stack([core.dtw24_batch(q,a) for q in a]);mid=time.perf_counter()
 chosen,nearest=exact_greedy_cached(D,w,budget) if tail==0 else select_rows(D,w,budget,tail);end=time.perf_counter()
 ret=[{'id':rr[i]['id'],'reason':'full-exact-dtw24-greedy-medoid','proxy_penalty_bucket':None} for i in chosen]
 return ret,{'exact_calls':len(rr),'exact_pairs':len(rr)**2,'full_pairs':len(rr)**2,'coarse_seconds':0.,'exact_seconds':mid-t,'rerank_seconds':end-mid,'train_mean':float(nearest@w)/float(w.sum()),'train_tail':tail_cost(nearest,w),'shortlist_size':len(rr)}
def threshold_group(rr,core,budget,threshold):
 from threshold_selection import exact_incremental
 t=time.perf_counter();a=np.stack([r['codes'] for r in rr]);D=np.stack([core.dtw24_batch(q,a) for q in a]);mid=time.perf_counter()
 chosen,nearest=exact_incremental(D,budget,threshold);end=time.perf_counter()
 return [{'id':rr[i]['id'],'reason':'exact-threshold-coverage-incremental','proxy_penalty_bucket':None} for i in chosen],{'threshold':threshold,'exact_calls':len(rr),'exact_pairs':len(rr)**2,'full_pairs':len(rr)**2,'coarse_seconds':0.,'exact_seconds':mid-t,'rerank_seconds':end-mid,'train_mean_unweighted':float(nearest.mean()),'train_threshold_coverage_unweighted':float((nearest<=threshold).mean()),'shortlist_size':len(rr)}
