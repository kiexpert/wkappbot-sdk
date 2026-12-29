"""Read-only exact scorer comparison; exclusive aggregate-only output, no raw records."""
import argparse,collections,json,pathlib,random,shutil,statistics,subprocess,sys,tempfile,time
try:
    import numpy as np
    from native_batch import NativeBatch
    sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent.parent/'rank15-representative-opt'))
    from representative_optimizer import load_core,load_rows,cohort,exact_greedy_cached
    from source_map import resolve_source,peak_rss_kib
    from test_native import require
except ImportError as error:
    # Run as a script without numpy: skip. Imported, or anything else missing: fail.
    if __name__ != '__main__' or error.name != 'numpy':
        raise
    print('SKIP: missing module', error.name)
    raise SystemExit(0)

def clock(fn,*a):
    t=time.perf_counter();v=fn(*a);return v,time.perf_counter()-t

def summary(v):
    return {'n':len(v),'total_s':sum(v),'median_ms':statistics.median(v)*1e3,'p95_ms':float(np.percentile(v,95))*1e3}

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--core',required=True);p.add_argument('--library',required=True);p.add_argument('--inputs',nargs='+',required=True);p.add_argument('--folds',required=True);p.add_argument('--output',required=True);p.add_argument('--queries-per-source',type=int,default=16);a=p.parse_args();out=pathlib.Path(a.output).resolve()
    if out.exists() or out in {pathlib.Path(x).resolve() for x in a.inputs+[a.core,a.library,a.folds]}:p.error('output must be new, not an input')
    if not 1<=a.queries_per_source<=128:p.error('queries-per-source 1..128')
    core=load_core(a.core);native=NativeBatch(a.library);rows,audit=load_rows(a.inputs,core);cfg=json.load(open(a.folds));group=collections.defaultdict(list)
    for r in rows:
        found=resolve_source(r,cfg['source_map'])
        r['src']=found['source'];r['domain']=found['domain'];group[r['src']].append(r)
    if len(group)<2:raise ValueError('requires multiple independent recording sources')
    py_times=[];native_times=[];npairs=0;nqueries=0;ties=0
    # Leave-one-recording-out. Every observation is a reference in other folds, even repeated variants.
    for i,(source,own) in enumerate(sorted(group.items())):
        bank=np.stack([r['codes'] for k,v in group.items() if k!=source for r in v]);queries=random.Random(1181+i).sample(own,min(a.queries_per_source,len(own)))
        for j,r in enumerate(queries):
            q=r['codes']; funcs=[core.dtw24_batch,native.dtw24_batch];order=[0,1] if j%2==0 else [1,0]; results=[None,None];timing=[0,0]
            for k in order:results[k],timing[k]=clock(funcs[k],q,bank)
            require(np.array_equal(*results),'source-heldout score difference')
            require(np.array_equal(np.argsort(results[0],kind='stable'),np.argsort(results[1],kind='stable')),'source-heldout tie difference')
            py_times.append(timing[0]);native_times.append(timing[1]);npairs+=len(bank);nqueries+=1;ties+=int(np.count_nonzero(results[0]==results[0].min())>1)
    # Full existing representative pipeline: exact matrix then unchanged weighted greedy.
    matrix_counts=0;reps_total=0;ref_time=[];nat_time=[]
    for i,(_,picked,_,_) in enumerate(cohort(rows,64,20261229)):
        ar=np.stack([r['codes'] for r,w in picked]);w=np.asarray([w for r,w in picked]);res=[None,None];tim=[0,0];funcs=[core.dtw24_batch,native.dtw24_batch]
        for k in ([0,1] if i%2==0 else [1,0]):
            t=time.perf_counter();D=np.stack([funcs[k](q,ar) for q in ar]);ids,nearest=exact_greedy_cached(D,w,32);tim[k]=time.perf_counter()-t;res[k]=D,ids,nearest
        require(np.array_equal(res[0][0],res[1][0]) and res[0][1]==res[1][1] and np.array_equal(res[0][2],res[1][2]),'full pipeline mismatch')
        ref_time.append(tim[0]);nat_time.append(tim[1]);matrix_counts+=len(ar)**2;reps_total+=len(res[0][1])
    report={'audit':audit,'source_count':len(group),'queries':nqueries,'pair_scores_exact':npairs,'query_min_tie_cases':ties,'full_pipeline_pair_scores_exact':matrix_counts,'representative_ids_exact':reps_total,'full_pipeline_groups':len(ref_time),'python_query':summary(py_times),'native_query':summary(native_times),'python_full_pipeline':summary(ref_time),'native_full_pipeline':summary(nat_time),'query_speedup':sum(py_times)/sum(native_times),'pipeline_speedup':sum(ref_time)/sum(nat_time),'peak_rss_kib_process_combined':peak_rss_kib(),'scope':'full scorer and existing sampled-cohort medoid; no ASR, Android, label, or DB change'}
    with out.open('x') as f:json.dump(report,f,indent=2)
    print(json.dumps(report,indent=2))
def self_test():
    """No arguments: there is no data to time, so build the scorer and run its differential test."""
    compiler=shutil.which('g++')
    if not compiler:
        print('SKIP: missing compiler g++')
        return
    here=pathlib.Path(__file__).resolve().parent
    with tempfile.TemporaryDirectory() as tmp:
        library=str(pathlib.Path(tmp)/'libdtw24.so')
        subprocess.run([compiler,'-std=c++20','-O3','-fPIC','-shared','-Wall','-Wextra','-Werror',str(here/'dtw24_native.cpp'),'-o',library],check=True)
        subprocess.run([sys.executable,str(here/'test_native.py'),'--core',str(here.parent/'rank15-expansion'/'rank15_core.py'),'--library',library],check=True)

if __name__=='__main__':main() if sys.argv[1:] else self_test()
