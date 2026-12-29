"""Source-heldout experiment: tune on development queries only, freeze before test scoring."""
import argparse,collections,json,pathlib,random,subprocess,sys,time
try:
    import numpy as np
    from representative_optimizer import load_core,load_rows,cohort,strata,optimize_group,full_group,exact_greedy_cached
    from source_map import resolve_source
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
GRID=[(s,k,a) for s in [8,12,16] for k in [2,3] for a in [0.,.25]]
def sample_by_group(rows,cap,seed):
 out=[];seen=set()
 for i,(k,v) in enumerate(sorted(strata(rows).items())):
  u=[]
  for r in v:
   h=r['codes'].tobytes()
   if h not in seen:u.append(r);seen.add(h)
  out += random.Random(seed+i).sample(u,min(cap,len(u)))
 return out
def get_partition(rows,fold):
 tr=[r for r in rows if r['src'] in fold['train']]
 dv=[r for r in rows if r['src'] in fold['dev']]
 te=[r for r in rows if r['src'] in fold['test']]
 if set(fold['train'])&set(fold['dev']) or set(fold['train'])&set(fold['test']) or set(fold['dev'])&set(fold['test']):raise ValueError('overlapping original-source split')
 seen={r['codes'].tobytes() for r in tr};before=(len(dv),len(te))
 dv=[r for r in dv if r['codes'].tobytes() not in seen];te=[r for r in te if r['codes'].tobytes() not in seen]
 seen.update(r['codes'].tobytes() for r in dv);te=[r for r in te if r['codes'].tobytes() not in seen]
 return tr,dv,te,before
def score(query,refs,core):
 union={r['id']:r for v in refs.values() for r in v};idx={k:i for i,k in enumerate(union)};arr=np.stack([r['codes'] for r in union.values()])
 ix={m:np.asarray([idx[r['id']] for r in v],np.int32) for m,v in refs.items()};out={m:[] for m in refs}
 t=time.perf_counter()
 for q in query:
  d=core.dtw24_batch(q['codes'],arr)
  for m,v in ix.items():out[m].append(int(d[v].min()))
 return out,time.perf_counter()-t,len(union)
def stats(x):
 a=np.asarray(x);return {'n':len(a),'mean':float(a.mean()),'p95':float(np.percentile(a,95)),'max':int(a.max()),'c150':float((a<=150).mean()),'c200':float((a<=200).mean())}
def key(s,k,a):return f's{s}_k{k}_t{a}'
def lowbit(D,w,rr,b,k=3):
 anchor=int(np.argmin(D@w));bk=collections.defaultdict(list)
 for i,v in enumerate(D[anchor]):bk[int(v)>>k].append(i)
 ks=sorted(bk);used=min(b,len(ks));choose=[ks[int(round(i*(len(ks)-1)/max(1,used-1)))] for i in range(used)]
 out=[min(bk[z],key=lambda i:rr[i]['id']) for z in choose]
 while len(out)<b:out.append(min([i for i in range(len(rr)) if i not in out],key=lambda i:rr[i]['id']))
 return out
def elapsed(v):return v['coarse_seconds']+v['exact_seconds']+v['rerank_seconds']
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--core',required=True);p.add_argument('--inputs',nargs='+',required=True);p.add_argument('--folds',required=True);p.add_argument('--output',required=True);p.add_argument('--replace-output',action='store_true')
 a=p.parse_args();out=pathlib.Path(a.output).resolve()
 if out in {pathlib.Path(x).resolve() for x in a.inputs+[a.core,a.folds]} or (out.exists() and not a.replace_output):p.error('refusing to overwrite input/core/folds/existing output')
 core=load_core(a.core);rows,audit=load_rows(a.inputs,core);cfg=json.load(open(a.folds))
 # Explicit source mapping is user-supplied and private when needed; metadata not inferred from label.
 for r in rows:
  q=resolve_source(r,cfg['source_map'])
  r['src']=q['source'];r['domain']=q['domain']
 results=[];fold_ref_data=[];dev_all=collections.defaultdict(list);timings=collections.defaultdict(float);pairs=collections.Counter()
 for fi,f in enumerate(cfg['folds']):
  tr,dv,te,before=get_partition(rows,f);gd=sample_by_group(dv,20,20261229+fi*100);gt=sample_by_group(te,20,20261230+fi*100)
  groups=cohort(tr,32,20261229+fi*1000);refs={m:[] for m in ['full','even','random','lowbit']+[key(*v) for v in GRID]};tm=collections.defaultdict(float);pa=collections.Counter()
  for gi,(g,picked,total,uni) in enumerate(groups):
   rr=[r for r,w in picked];w=np.asarray([w for r,w in picked]);b=min(4,len(rr));idmap={r['id']:r for r in rr}; ar=np.stack([r['codes'] for r in rr])
   # Baseline exact full cost measured separately, then compare same earlier greedy IDs against original vector objective.
   rep,v=full_group(rr,w,core,b);refs['full'] += [idmap[z['id']] for z in rep];tm['full']+=elapsed(v);pa['full']+=v['exact_pairs']
   now=time.perf_counter();D=np.stack([core.dtw24_batch(q,ar) for q in ar]);matrix_s=time.perf_counter()-now
   chosen,_=exact_greedy_cached(D,w,b);assert [rr[i]['id'] for i in chosen]==[z['id'] for z in rep]
   order=sorted(range(len(rr)),key=lambda i:rr[i]['id']);ev=[order[int(round(j*(len(rr)-1)/max(1,b-1)))] for j in range(b)]
   refs['even'] += [rr[i] for i in ev];refs['random'] += [rr[i] for i in random.Random(20261229+fi*10000+gi*10+1).sample(list(range(len(rr))),b)]
   now=time.perf_counter();lb=lowbit(D,w,rr,b);tm['lowbit']+=matrix_s+time.perf_counter()-now;pa['lowbit']+=len(rr)**2;refs['lowbit'] += [rr[i] for i in lb]
   for v in GRID:
    k=key(*v);rep,z=optimize_group(rr,w,core,b,*v);refs[k] += [idmap[r['id']] for r in rep];tm[k]+=elapsed(z);pa[k]+=z['exact_pairs']
  ds,dev_sec,_=score(gd,refs,core)
  for k,v in ds.items():dev_all[k]+=v
  for k,v in tm.items():timings[k]+=v
  for k,v in pa.items():pairs[k]+=v
  results.append({'fold':f,'raw_train':len(tr),'raw_dev':before[0],'raw_test':before[1],'filtered_dev':len(dv),'filtered_test':len(te),'dev_n':len(gd),'test_n':len(gt),'dev':{k:stats(v) for k,v in ds.items()},'train_seconds':dict(tm),'train_pairs':dict(pa),'dev_eval_seconds':dev_sec,'budget':len(refs['full'])})
  fold_ref_data.append((refs,gt,tr,gd))
 # Dev gate fixed in advance: mean <= full +1%; p95 <=full+3, c150/c200 no more than 1pp lower; exact pair reduction and actual train wall reduction >=1.5.
 base=stats(dev_all['full']);gates={}
 for v in GRID:
  k=key(*v);m=stats(dev_all[k]);criteria={'mean':m['mean']<=base['mean']*1.01,'p95':m['p95']<=base['p95']+3,'c150':m['c150']>=base['c150']-.01,'c200':m['c200']>=base['c200']-.01,'pair_reduction':pairs['full']/pairs[k]>=1.5,'speed':timings['full']/timings[k]>=1.5}
  gates[k]={'pass':all(criteria.values()),'criteria':criteria,'dev':m,'speedup':timings['full']/timings[k],'pair_reduction':pairs['full']/pairs[k]}
 passing=[k for k,g in gates.items() if g['pass']]
 # If no dev-passing config, diagnose best dev mean candidate only; no production adoption.
 chosen=min(passing,key=lambda k:timings[k]) if passing else min(gates,key=lambda k:gates[k]['dev']['mean'])
 locked={'candidate':chosen,'dev_gate_passed':bool(passing),'dev_full':base,'passing':passing,'dev_gates':gates,'criterion':'mean<=full*1.01,p95<=full+3,c150/c200>=full-.01,pairs/time speed>=1.5'}
 print('LOCKED',json.dumps({'choice':chosen,'passing':passing,'metrics':gates[chosen]}),flush=True)
 test_all=collections.defaultdict(list);budget_dev=collections.defaultdict(list)
 for fi,(refs,gt,tr,gd) in enumerate(fold_ref_data):
  allowed={k:refs[k] for k in ['full','even','random','lowbit',chosen]}
  ts,test_sec,_=score(gt,allowed,core)
  for k,v in ts.items():test_all[k]+=v
  results[fi]['test']={k:stats(v) for k,v in ts.items()};results[fi]['test_eval_seconds']=test_sec
  # Separate DEV-only budget curve on acoustic strata, NOT true answer labels.
  br={str(b):[] for b in [8,16,32,64]};counts={}
  for g,picked,total,uni in cohort(tr,64,20261229+fi*1000):
   rr=[r for r,w in picked];w=np.asarray([w for r,w in picked]);ar=np.stack([r['codes'] for r in rr]);D=np.stack([core.dtw24_batch(q,ar) for q in ar]);ix,_=exact_greedy_cached(D,w,len(rr))
   for b in [8,16,32,64]:br[str(b)]+=[rr[i] for i in ix[:min(b,len(rr))]]
  bd,sec,_=score(gd,br,core)
  for k,v in bd.items():budget_dev[k]+=v
  results[fi]['budget_dev']={k:stats(v)|{'budget':len(br[k])} for k,v in bd.items()}
 test={k:stats(v) for k,v in test_all.items()};base_t=test['full'];q=test[chosen]
 locked['test_gate_passed']=bool(passing) and q['mean']<=base_t['mean']*1.01 and q['p95']<=base_t['p95']+3 and q['c150']>=base_t['c150']-.01 and q['c200']>=base_t['c200']-.01 and q['max']<=base_t['max']+5
 output={'audit':audit,'experimental_only':True,'tested_configs':len(GRID),'locked':locked,'aggregate_dev':{k:stats(v) for k,v in dev_all.items()},'aggregate_test':test,'budget_dev_curve':{k:stats(v) for k,v in budget_dev.items()},'folds':results,'total_train_seconds':dict(timings),'total_train_pairs':dict(pairs),'canonical_updates':0}
 pathlib.Path(a.output).write_text(json.dumps(output,indent=2));print(json.dumps({'locked_candidate':chosen,'dev_pass':bool(passing),'test_pass':locked['test_gate_passed'],'test':test,'budget_dev_curve':output['budget_dev_curve'],'seconds':dict(timings)}),flush=True)
# No arguments: there is no data to score, so run the tests of the functions measured here.
if __name__=='__main__':
 if sys.argv[1:]:main()
 else:sys.exit(subprocess.run([sys.executable,str(pathlib.Path(__file__).resolve().parent/'test_optimizer.py')]).returncode)
