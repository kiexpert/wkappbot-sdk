"""Exact source-held Rank15 benchmark; dependency-free usage unless --run."""
import argparse
import pathlib
import hashlib

P=pathlib.Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
PROTOCOL='545ee8238b557b18b55e01cc1212a90545b64427bb5b43f233db7d2a2efba214'


def load_inputs():
    """Load and verify frozen inputs on explicit benchmark entry only."""
    import json,sqlite3,ctypes as C,collections
    import numpy as np
    import rank15_core as r
    assert H((P/'protocol.json').read_bytes())==PROTOCOL
    pins={'prior.json':'544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7','new.json':'bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1','main_pool.sqlite':'f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc','rich-aggregate.json':'dca82c93127fc4cc0150ac5c6bab35b7bb3cea44abc11e65e5f051878f22cf27'}
    for fn,v in pins.items(): assert H((P/fn).read_bytes())==v,fn
    # Verify exact previously published 3x receipt Git blob, not just its metadata.
    raw=(P/'rate3.json').read_bytes();assert hashlib.sha1(b'blob '+str(len(raw)).encode()+b'\0'+raw).hexdigest()=='f056efb4a53c511c6a7c70a7b7ef9884952a53fa'
    h=[x for x in json.loads((P/'prior.json').read_text())['hints'] if x['split']=='TRAIN']+[x for x in json.loads((P/'new.json').read_text())['hints'] if x['split']=='TRAIN_HINT']
    counts=collections.Counter(x['source'] for x in h);assert counts=={'fex':27,'xous':25,'asahi':19,'zen':6,'build':65,'manufacture':59}
    assert len(h)==201
    q3=json.loads(raw)['candidates'];assert len(q3)==201
    by_parent={q['parent_pcm_sha']:q for q in q3};assert len(by_parent)==201
    for x in h:
     assert x['label_role']=='INTERPRETER_AND_CAPTION_AGREEMENT_HINT' and not x.get('confirmed_hits') and not x.get('autoaccept')
     q0=x['observations'][0];q=by_parent.pop(q0['pcm_sha']);assert q['parent_rank_sha']==q0['rank_sha'];assert all(x[k]==q[k] for k in ('source','source_sha','start_ms','end_ms','term'))
     assert q['rate']==3 and q['recipe']=='atempo=1.5,atempo=2' and q['role']=='TRAIN_HINT_DEPENDENT_RATE_VARIANT' and not q['confirmed_hits'] and not q['autoaccept'] and not q['standard'];x['observations'].append(q)
     assert tuple(z['rate'] for z in x['observations'])==(1,1.5,2,3)
     for z in x['observations']:assert z['valid'] and r.valid_sequence(z['codes']) and H(r.pack_codes(z['codes']))==z['rank_sha']
    assert not by_parent
    all_pcm=[q['pcm_sha'] for x in h for q in x['observations']];assert len(all_pcm)==len(set(all_pcm))==804
    base_db=sqlite3.connect((P/'main_pool.sqlite').resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
    base=[(*x,'official') for x in base_db.execute("select label,frames_blob,pcm_sha256 from tokens where lang='en-us' and origin='EN_R1_ESPEAK' order by id")];assert len(base)==3580
    assert not {x[2] for x in base if x[2]} & set(all_pcm);base_db.close()
    lib=C.CDLL(str(P/'libdtw.so'));fn=lib.wk_dtw24_batch;fn.argtypes=[C.c_void_p,C.c_void_p,C.c_size_t,C.c_void_p];fn.restype=C.c_int;ptr=lambda a:C.c_void_p(a.ctypes.data)
    return dict(np=np,r=r,fn=fn,ptr=ptr,h=h,base=base,counts=counts,raw=raw,pins=pins)


def run(output):
    import json,time
    ctx=load_inputs()
    np,r,fn,ptr,h,base,counts,raw,pins=(ctx[k] for k in ('np','r','fn','ptr','h','base','counts','raw','pins'))
    folds=('fex','xous','zen','build','manufacture');rates=(1.,1.5,2.,3.);arms=('base','multi');out=[];proof={}
    for held in folds:
     tr=[x for x in h if x['source']!=held];te=[x for x in h if x['source']==held]
     assert not {x['source_sha'] for x in tr}&{x['source_sha'] for x in te}
     assert not {q['pcm_sha'] for x in tr for q in x['observations']}&{q['pcm_sha'] for x in te for q in x['observations']}
     labs=sorted({x[0] for x in base}|{x['term'] for x in tr});ix={l:i for i,l in enumerate(labs)};paired={x['term'] for x in tr}
     refs={}
     for arm in arms:
      real=[(x['term'],r.pack_codes(q['codes']),q['pcm_sha'],x['source']) for x in tr for q in (x['observations'] if arm=='multi' else x['observations'][:1])]
      rr=base+real
      mat=np.ascontiguousarray([r.sampled(r.unpack_codes(x[1]),24) for x in rr],np.uint16);ids=np.asarray([ix[x[0]] for x in rr],dtype=np.int64)
      refs[arm]=(mat,ids,len(real));assert len(real)==len(tr)*(4 if arm=='multi' else 1)
     proof[held]={'train_intervals':len(tr),'test_intervals':len(te),'labels':len(labs),'base_refs':len(refs['base'][0]),'multi_refs':len(refs['multi'][0]),'source_overlap':0,'pcm_overlap':0}
     for i,x in enumerate(te):
      for q in x['observations']:
       for arm in arms if (i%2==0) else reversed(arms):
        mat,ids,_=refs[arm];l=x['term'];t=time.perf_counter();qq=np.ascontiguousarray(r.sampled(q['codes'],24),np.uint16);v=np.empty(len(mat),np.int32);assert fn(ptr(qq),ptr(mat),len(mat),ptr(v))==0
        m=np.full(len(labs),30000,np.int32);np.minimum.at(m,ids,v);o=np.argsort(m,kind='stable');best=int(m[o[0]]);ms=(time.perf_counter()-t)*1000
        # Exact parity independent scalar DP, two end references per query; not timed.
        for ri in (0,len(mat)-1):assert int(v[ri])==r.dtw24_scalar(qq.tolist(),mat[ri].tolist())
        out.append(dict(held=held,rate=q['rate'],arm=arm,known=l in ix,paired=l in paired,ready=True,strict=bool(l in ix and labs[o[0]]==l and m[o[1]]>best),top5=bool(l in ix and m[ix[l]]<=m[o[4]]),top20=bool(l in ix and m[ix[l]]<=m[o[19]]),margin=int(m[o[1]])-best,best=best,nearest_human_label=labs[o[0]] in paired,top_tie=int(m[o[1]])==best,ms=ms))
     print('done',held,len(te)*4,flush=True)
    def st(z):
     if not z:return dict(n=0,known=0,strict=0,top5=0,top20=0,ready=0,p95_ms=None)
     return dict(n=len(z),known=sum(x['known'] for x in z),strict=sum(x['strict'] for x in z),top5=sum(x['top5'] for x in z),top20=sum(x['top20'] for x in z),ready=sum(x['ready'] for x in z),p95_ms=float(np.percentile([x['ms'] for x in z],95)),median_nearest=float(np.median([x['best'] for x in z])),unique_top=sum(not x['top_tie'] for x in z),nearest_human_label=sum(x['nearest_human_label'] for x in z),median_margin=float(np.median([x['margin'] for x in z])))
    stats={}
    for a in arms:
     for held in (*folds,'pooled'):
      for rate in ('primary','all',*rates):
       for scope in ('all','paired','oov'):
        z=[x for x in out if x['arm']==a and (held=='pooled' or x['held']==held) and (rate=='all' or rate=='primary' and x['rate']!=3 or rate==x['rate']) and (scope=='all' or scope=='paired' and x['paired'] or scope=='oov' and not x['known'])]
        stats[f'{a}|{held}|{rate}|{scope}']=st(z)
    g=lambda a,h,s,t:stats[f'{a}|{h}|{s}|{t}']
    prev=json.loads((P/'rich-aggregate.json').read_text())['stats']
    for k,v in stats.items():
     a,f,t,s=k.split('|');key=f'{a}|{f}|'+('all' if t=='primary' else t)+f'|{s}'
     if a=='base' and f!='pooled' and t not in ('all','3.0'):assert all(v[x]==prev[key][x] for x in ('n','known','strict','top5','top20','ready')),(k,v,prev.get(key))
    basep=g('base','pooled','primary','paired');multip=g('multi','pooled','primary','paired');assert basep['n']==414 and basep['strict']==58
    checks={'primary_gain':100*(multip['strict']-basep['strict'])>=3*basep['n'],'each_fold_nonloss':all(g('multi',h,'primary','paired')['strict']>=g('base',h,'primary','paired')['strict']for h in folds),'each_fold_rate_nonloss':all(100*(g('base',h,s,'paired')['strict']-g('multi',h,s,'paired')['strict'])<=5*g('base',h,s,'paired')['n']for h in folds for s in rates),'primary_top5_nonloss':multip['top5']>=basep['top5'],'rate3_nonloss':g('multi','pooled',3.,'paired')['strict']>=g('base','pooled',3.,'paired')['strict'],'latency':all(g('multi',h,'all','all')['p95_ms']<=10 and g('multi',h,'all','all')['p95_ms']<=2*g('base',h,'all','all')['p95_ms']for h in folds)}
    res={'scope':'Source-held TRAIN diagnostic only; dependent rate variants; not independent external lexical test or acceptance','source_counts':dict(counts),'protocol_sha':PROTOCOL,'rank_core_sha':H((P/'rank15_core.py').read_bytes()),'rate3_sha':H(raw),'input_pins':pins,'fold_proof':proof,'stats':stats,'checks':checks,'pass_gate':all(checks.values()),'reference_count_source_intervals':201,'query_count_per_arm':sum(x['arm']=='base' for x in out),'historical_primary_base_parity':True,'independent_scalar_dtw_pair_checks':2*len(out),'raw_ranking_only':True}
    output.write_text(json.dumps(res,indent=2)+'\n')
    print(json.dumps({'pooled':{k:v for k,v in stats.items()if '|pooled|'in k and k.endswith('|paired')},'checks':checks,'pass_gate':res['pass_gate']},indent=2))


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true',help='run actual pinned host benchmark (requires NumPy, native library, and local input receipts)')
    p.add_argument('--output',type=pathlib.Path,default=P/'rerun-aggregate.json',help='write new measured result; checked-in aggregate remains unchanged by default')
    a=p.parse_args()
    if not a.run:
        p.print_help()
        print('Usage check only; benchmark NOT run.')
        return 0
    run(a.output)
    return 0


if __name__=='__main__':
    raise SystemExit(main())
