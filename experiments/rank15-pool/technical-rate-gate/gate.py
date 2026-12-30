"""Nested source-group advisory rank selector; no change to production search."""
import argparse
import pathlib

P=pathlib.Path(__file__).resolve().parent


def run(output,checkpoint):
    import sys,json,time,hashlib
    # Explicit run only: standard import, no execution of a parsed source prefix.
    enroll=P.parent/'technical-rate-enroll'
    sys.path.insert(0,str(enroll))
    try:
        from eval import load_inputs
        ctx=load_inputs()
    finally:
        sys.path.pop(0)
    np,r,fn,ptr,h,base=(ctx[k] for k in ('np','r','fn','ptr','h','base'))
    H=lambda b:hashlib.sha256(b).hexdigest()
    assert H((P/'protocol.json').read_bytes())=='5a56754355001c3252a1fef42b69e083b1135ae457627cbc82d0a50ef9a80cf3'
    folds=('fex','xous','zen','build','manufacture');rates=(1.,1.5,2.,3.);TH=(4,8,16)

    def rank(m,ix,l,paired):
     o=np.argsort(m,kind='stable'); winner=int(o[0]);gap=int(m[o[1]]-m[winner]);
     return dict(strict=bool(l in ix and ix[l]==winner and gap>0),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),top20=bool(l in ix and m[ix[l]]<=m[o[19]]),winner=winner,margin=gap,nearest_human=winner in paired,unique=gap>0)

    def query_fold(held,exclude=()):
     tr=[x for x in h if x['source'] not in (*exclude,held)];te=[x for x in h if x['source']==held]
     assert not {x['source_sha']for x in tr}&{x['source_sha']for x in te}
     assert not {q['pcm_sha']for x in tr for q in x['observations']}&{q['pcm_sha']for x in te for q in x['observations']}
     assert not set(exclude)&{x['source']for x in tr+te}
     labs=sorted({x[0]for x in base}|{x['term']for x in tr});ix={l:i for i,l in enumerate(labs)}
     paired={ix[x['term']]for x in tr};official=[ix[x[0]]for x in base];ids=np.asarray(official+[ix[x['term']] for x in tr for q in x['observations']],np.int64)
     mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24)for x in base]+[r.sampled(q['codes'],24)for x in tr for q in x['observations']],np.uint16)
     n0=len(base);basemat=np.ascontiguousarray(np.concatenate([mat[:n0],mat[n0::4]]));baseids=np.concatenate([ids[:n0],ids[n0::4]])
     out=[]
     for i,x in enumerate(te):
      for q in x['observations']:
       l=x['term'];qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16)
       def get_base():
        t=time.perf_counter();v=np.empty(len(basemat),np.int32);assert fn(ptr(qq),ptr(basemat),len(basemat),ptr(v))==0
        m=np.full(len(labs),30000,np.int32);np.minimum.at(m,baseids,v);z=rank(m,ix,l,paired);return m,z,(time.perf_counter()-t)*1000
       def get_multi():
        t=time.perf_counter();v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
        common=np.full(len(labs),30000,np.int32);np.minimum.at(common,ids[:n0],v[:n0]);rm=[]
        for k in range(4):
         m=common.copy();np.minimum.at(m,ids[n0+k::4],v[n0+k::4]);rm.append(m)
        m=np.minimum.reduce(rm);z=rank(m,ix,l,paired)
        b=rank(rm[0],ix,l,paired);agree=sum(bool(a[z['winner']]==a.min() and np.count_nonzero(a==a.min())==1)for a in rm)
        cond=bool(z['unique'] and z['winner']!=b['winner'] and agree>=2 and z['margin']>=8)
        dt=(time.perf_counter()-t)*1000
        return rm[0],b,z,agree,cond,dt
       if i%2==0:bm,b,bms=get_base();am,ab,a,agree,cond,ams=get_multi()
       else:am,ab,a,agree,cond,ams=get_multi();bm,b,bms=get_base()
       assert np.array_equal(bm,am) and b==ab
       out.append(dict(held=held,rate=q['rate'],known=l in ix,paired=bool(l in ix and ix[l]in paired),base=b,multi=a,agree=agree,eligible=cond,gap=a['margin']-b['margin'],bms=bms,ams=ams))
     return out

    def choose(q,T):return 'multi' if T is not None and q['eligible'] and q['gap']>=T else 'base'
    def stat(z,T):
     a=[x[choose(x,T)]for x in z];b=[x['base']for x in z]
     return dict(n=len(z),known=sum(x['known']for x in z),strict=sum(x['strict']for x in a),top5=sum(x['top5']for x in a),top20=sum(x['top20']for x in a),base_strict=sum(x['strict']for x in b),base_top5=sum(x['top5']for x in b),base_top20=sum(x['top20']for x in b),unique=sum(x['unique']for x in a),base_unique=sum(x['unique']for x in b),nearest_human=sum(x['nearest_human']for x in a),base_nearest_human=sum(x['nearest_human']for x in b),switched=sum(choose(x,T)=='multi'for x in z),p95_ms=float(np.percentile([x['ams']if T is not None else x['bms']for x in z],95))if z else None,base_p95_ms=float(np.percentile([x['bms']for x in z],95))if z else None)
    def group(z,held=None,rate=None,scope='paired'):
     return [x for x in z if (held is None or x['held']==held) and (rate is None or rate=='primary'and x['rate']!=3 or x['rate']==rate)and(scope=='all'or scope=='paired'and x['paired']or scope=='oov'and not x['known'])]
    def nonloss(s):return s['strict']>=s['base_strict']
    def rate_nonloss(s):return 100*(s['base_strict']-s['strict'])<=5*s['n']
    def evaluate(z,T,fs,outer=False):
     p=stat(group(z,rate='primary'),T);all_oov=stat(group(z,scope='oov'),T);r3=stat(group(z,rate=3.),T)
     c=dict(gain=(100*(p['strict']-p['base_strict'])>=3*p['n'] if outer else p['strict']>=p['base_strict']+1),fold_nonloss=all(nonloss(stat(group(z,f,'primary'),T))for f in fs),rate_nonloss=all(rate_nonloss(stat(group(z,f,v),T))for f in fs for v in rates),top5=p['top5']>=p['base_top5'],oov_unique=all_oov['unique']<=all_oov['base_unique'],oov_nearest_human=all_oov['nearest_human']<=all_oov['base_nearest_human'])
     if outer:c.update(rate3=nonloss(r3),latency=all((a:=stat(group(z,f,scope='all'),T))['p95_ms']<=10 and a['p95_ms']<=2*a['base_p95_ms']for f in fs))
     return {'checks':c,'paired_primary':p,'oov_all':all_oov,'rate3':r3,'pass':all(c.values())}

    selected={};outer_rows=[];inner_proof={}
    # No outer held rows scored until its inner threshold decision is frozen.
    for held in folds:
     fs=[f for f in folds if f!=held];inner=[]
     for f in fs:inner.extend(query_fold(f,(held,)))
     results={T:evaluate(inner,T,fs)for T in TH};valid=[T for T in TH if results[T]['pass']];T=max(valid,key=lambda t:(results[t]['paired_primary']['strict'],t))if valid else None
     selected[held]=T;inner_proof[held]={'inner_rows':len(inner),'threshold_candidates':results,'chosen':T,'outer_excluded':held};print('frozen',held,T,flush=True)
     z=query_fold(held)
     for a in z:a['selected_threshold']=T
     outer_rows.extend(z)
     # Persist exact completed fold aggregate after each held-source scoring.
     checkpoint.write_text(json.dumps({'selected':selected,'inner_proof':inner_proof,'outer_completed':list(selected)},indent=2)+'\n')

    def selectedstat(z):
     # Combine exact counts and measured times using each fold's frozen threshold.
     if not z:return stat([],None)
     a=[x[choose(x,x['selected_threshold'])]for x in z];b=[x['base']for x in z]
     q=dict(n=len(z),known=sum(x['known']for x in z),strict=sum(x['strict']for x in a),top5=sum(x['top5']for x in a),top20=sum(x['top20']for x in a),base_strict=sum(x['strict']for x in b),base_top5=sum(x['top5']for x in b),base_top20=sum(x['top20']for x in b),unique=sum(x['unique']for x in a),base_unique=sum(x['unique']for x in b),nearest_human=sum(x['nearest_human']for x in a),base_nearest_human=sum(x['nearest_human']for x in b),switched=sum(choose(x,x['selected_threshold'])=='multi'for x in z))
     q.update(p95_ms=float(np.percentile([x['ams']if x['selected_threshold']is not None else x['bms']for x in z],95)),base_p95_ms=float(np.percentile([x['bms']for x in z],95)));return q
    stats={}
    for held in (*folds,'pooled'):
     for rate in ('primary','all',*rates):
      for scope in ('all','paired','oov'):
       stats[f'{held}|{rate}|{scope}']=selectedstat(group(outer_rows,None if held=='pooled'else held,None if rate=='all'else rate,scope))
    prev=json.loads((P.parent/'technical-rate-enroll/aggregate.json').read_text())['stats']
    for k,v in stats.items():
     a=prev['base|'+k];assert all(v[x]==a[y]for x,y in [('n','n'),('known','known'),('base_strict','strict'),('base_top5','top5'),('base_top20','top20')]),k
    p=stats['pooled|primary|paired'];o=stats['pooled|all|oov'];checks=dict(gain=100*(p['strict']-p['base_strict'])>=3*p['n'],fold_nonloss=all(nonloss(stats[f'{f}|primary|paired'])for f in folds),rate_nonloss=all(rate_nonloss(stats[f'{f}|{v}|paired'])for f in folds for v in rates),top5=p['top5']>=p['base_top5'],rate3=nonloss(stats['pooled|3.0|paired']),oov_unique=o['unique']<=o['base_unique'],oov_nearest_human=o['nearest_human']<=o['base_nearest_human'],latency=all((a:=stats[f'{f}|all|all'])['p95_ms']<=10 and a['p95_ms']<=2*a['base_p95_ms']for f in folds))
    res=dict(scope='Previously used TRAIN groups only; nested outer source exclusion; no external test or acceptance',selected=selected,inner_proof=inner_proof,stats=stats,checks=checks,pass_gate=all(checks.values()),outer_queries=len(outer_rows),baseline_parity=True,protocol_sha=H((P/'protocol.json').read_bytes()))
    output.write_text(json.dumps(res,indent=2)+'\n');print(json.dumps({'selected':selected,'paired_primary':p,'oov':o,'checks':checks},indent=2))


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true',help='run actual pinned nested benchmark (requires NumPy, native library, local receipts)')
    p.add_argument('--output',type=pathlib.Path,default=P/'rerun-aggregate.json')
    p.add_argument('--checkpoint',type=pathlib.Path,default=P/'rerun-checkpoint.json')
    a=p.parse_args()
    if not a.run:
        p.print_help()
        print('Usage check only; benchmark NOT run.')
        return 0
    run(a.output,a.checkpoint)
    return 0


if __name__=='__main__':
    raise SystemExit(main())
