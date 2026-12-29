"""Read-only aggregate benchmark: native scalar vs runtime-gated SIMD, no record writes."""
import argparse,collections,json,pathlib,random,statistics,sys,time
try:
    import resource
    import numpy as np
    from simd_batch import SimdBatch,NativeBatch
    from test_simd import check,self_test
except ImportError as error:
    # Run as a script without an optional module: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name not in ('numpy', 'resource'):
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-representative-opt'))
from representative_optimizer import load_core,load_rows,cohort,exact_greedy_cached

def summary(v):
    return {'total_s':sum(v),'median_ms':statistics.median(v)*1e3,'p95_ms':float(np.percentile(v,95))*1e3}

def timed(fn,*args):
    t=time.perf_counter();v=fn(*args);return v,time.perf_counter()-t

def main():
    p=argparse.ArgumentParser();p.add_argument('--core',required=True);p.add_argument('--baseline',required=True);p.add_argument('--library',required=True);p.add_argument('--inputs',nargs='+',required=True);p.add_argument('--folds',required=True);p.add_argument('--output',required=True);p.add_argument('--queries-per-source',type=int,default=16);a=p.parse_args();out=pathlib.Path(a.output).resolve()
    if out.exists() or out in {pathlib.Path(x).resolve() for x in a.inputs+[a.core,a.baseline,a.library,a.folds]}:p.error('new output must not alias an input')
    if not 1<=a.queries_per_source<=128:p.error('queries-per-source 1..128')
    core=load_core(a.core);base=NativeBatch(a.baseline);simd=SimdBatch(a.library);fall=SimdBatch(a.library,True);rows,audit=load_rows(a.inputs,core);cfg=json.load(open(a.folds));groups=collections.defaultdict(list)
    for r in rows:
        found=[v for pat,v in cfg['source_map'].items() if pat in r['url']]
        if len(found)!=1:raise ValueError('invalid source map')
        r['src']=found[0]['source'];r['domain']=found[0]['domain'];groups[r['src']].append(r)
    if len(groups)<2:raise ValueError('multiple sources required')
    timings=[[],[],[]];nq=npairs=ties=0;funcs=[base.dtw24_batch,simd.dtw24_batch,fall.dtw24_batch]
    for i,(source,own) in enumerate(sorted(groups.items())):
        bank=np.stack([r['codes'] for k,v in groups.items() if k!=source for r in v]);queries=random.Random(1181+i).sample(own,min(a.queries_per_source,len(own)))
        for j,r in enumerate(queries):
            q=r['codes'];result=[None]*3
            for k in [(j+l)%3 for l in range(3)]:
                result[k],sec=timed(funcs[k],q,bank);timings[k].append(sec)
            ref=core.dtw24_batch(q,bank);check(all(np.array_equal(ref,x) for x in result),'original Python/native/SIMD/fallback mismatch')
            check(np.array_equal(np.argsort(ref,kind='stable'),np.argsort(result[1],kind='stable')),'tie ranking mismatch');ties+=int(np.count_nonzero(ref==ref.min())>1);npairs+=len(bank);nq+=1
    pt=[[],[],[]];mp=reps=0
    for i,(_,picked,_,_) in enumerate(cohort(rows,64,20261229)):
        bank=np.stack([r['codes'] for r,w in picked]);w=np.asarray([w for r,w in picked]);res=[None]*3
        for k in [(i+l)%3 for l in range(3)]:
            t=time.perf_counter();d=np.stack([funcs[k](q,bank) for q in bank]);ids,nearest=exact_greedy_cached(d,w,32);pt[k].append(time.perf_counter()-t);res[k]=(d,ids,nearest)
        check(all(np.array_equal(res[0][0],x[0]) and res[0][1]==x[1] and np.array_equal(res[0][2],x[2]) for x in res[1:]),'matrix/representative mismatch');mp+=len(bank)**2;reps+=len(res[0][1])
    report={'audit':audit,'source_count':len(groups),'runtime_avx2':simd.has_avx2,'queries':nq,'exact_pairs':npairs,'min_ties':ties,'matrix_pairs':mp,'representative_ids':reps,'groups':len(pt[0]),'query':dict(zip(['native_baseline','simd','forced_portable'],map(summary,timings))),'pipeline':dict(zip(['native_baseline','simd','forced_portable'],map(summary,pt))),'query_speedup':sum(timings[0])/sum(timings[1]),'pipeline_speedup':sum(pt[0])/sum(pt[1]),'combined_peak_rss_kib':resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,'scope':'actual host candidate code distances only, not lexical ASR or Android'}
    with out.open('x') as f:json.dump(report,f,indent=2)
    print(json.dumps(report,indent=2))
# No arguments: there is no data to time, so run the differential test of the measured libraries.
if __name__=='__main__':main() if sys.argv[1:] else self_test()
