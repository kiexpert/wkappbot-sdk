"""Offline actual B2/full8 ambiguity and shortlist-overflow comparison."""
from pathlib import Path
import argparse,collections,hashlib,itertools,json,time,statistics
D=Path(__file__).resolve().parent
import sys
B2_PATH=D.parent/"band0_index.py"
RANK_PATH=D.parent.parent/"rank15-expansion"/"rank15_core.py"
sys.path[:0]=[str(B2_PATH.parent),str(RANK_PATH.parent)]
H=lambda b:hashlib.sha256(b).hexdigest()
def check(ok,msg):
    if not ok:raise ValueError(msg)
def collisions(rows,b):
    by=collections.defaultdict(set);base=set()
    for r in rows:
        for c in r['codes']:
            base.add(c);by[b.drop_band0_base(c)].add((r['source_id'],c))
    merges={k:v for k,v in by.items() if len({c for _,c in v})>1}
    cross={k:v for k,v in merges.items() if any(a!=z and c!=d for (a,c),(z,d) in itertools.combinations(v,2))}
    return dict(positions=sum(len(r['codes']) for r in rows),raw_unique=len(base),b2_unique=len(by),
        projection_merged_groups=len(merges),projection_merged_cross_source_groups=len(cross),
        distinct_raw_pairs_cross_source=sum(sum(a!=z and c!=d for (a,c),(z,d) in itertools.combinations(v,2)) for v in cross.values()),
        raw_sequence_unique=len({r['rank_sha'] for r in rows}),b2_sequence_unique=len({r['b2_sha'] for r in rows}))
def run():
    import rank15_core as c,band0_index as b
    data=json.loads((D/'observations.json').read_text());rows=data['rows'];check(rows,'no actual rows')
    for r in rows:
        check(b.valid_sequence(r['codes']) and b.frames_sha256(b.pack_codes(r['codes']))==r['rank_sha'] and H(b.encode_frames_no_band0(b.pack_codes(r['codes'])))==r['b2_sha'] and r['bit15']=='UNKNOWN','code mismatch')
    bank=c.parse_can2((D/'bank.bin').read_bytes());check(len(bank)==4770,'bank count')
    native= b.Rank15Band0Search([(r['spelling'],r['codes']) for r in bank])
    orig=[r for r in rows if r['rate']==1]
    secondary=b.Rank15Band0Search([(str(r['source_id']),r['codes']) for r in orig])
    report=dict(source_count=len(data['sources']),rows=len(rows),bank_rows=len(bank),bank_labels=native.n_labels,
        canonical_bank_sha=H((D/'bank.bin').read_bytes()),b2_source_sha=H((B2_PATH).read_bytes()),receipt_sha=H((D/'observations.json').read_bytes()),
        collisions_all=collisions(rows,b),collisions_original_only=collisions(orig,b),results={})
    for mode in (False,True):
        m='B2' if mode else 'full8';qout=[];sr=[]
        for r in rows:
            q8=b.sampled(r['codes'],8);scores=native._coarse(q8,mode)
            cut=sorted(scores)[min(native.SHORTLIST_K-1,len(scores)-1)]
            nsel=sum(s<=cut for s in scores)
            start=time.perf_counter();a=native.query(r['codes'],drop_band0=mode);lat=(time.perf_counter()-start)*1e3
            check((a['status']=='SHORTLIST_OVERFLOW')==(nsel>native.MAX_SHORTLIST),'overflow mismatch')
            qout.append(dict(source_id=r['source_id'],rate=r['rate'],status=a['status'],selected=nsel,top_tied=a['top_tied'],
                  top1_count=len(a.get('top1_labels',[])),candidate_count=len(a['candidates']),elapsed_ms=lat))
            if r['rate']!=1:
                a=secondary.query(r['codes'],drop_band0=mode)
                sr.append(dict(source_id=r['source_id'],rate=r['rate'],strict=(a.get('top1_labels')==[str(r['source_id'])]),
                  own_in_top_tie=str(r['source_id']) in a.get('top1_labels',[]),own_in_top5=str(r['source_id']) in [x['label'] for x in a['candidates']]))
        report['results'][m]=dict(ood_queries=len(qout),overflow=sum(x['status']=='SHORTLIST_OVERFLOW' for x in qout),
               raw_candidates=sum(x['status']=='CANDIDATE_ONLY' for x in qout),top_tied=sum(x['top_tied'] for x in qout),max_shortlist=max(x['selected'] for x in qout),
               p95_host_ms=sorted(x['elapsed_ms'] for x in qout)[math_ceil(.95*len(qout))-1],
               dependent_rate_queries=len(sr),same_source_strict=sum(x['strict'] for x in sr),same_source_tie_included=sum(x['own_in_top_tie'] for x in sr),
               same_source_top5=sum(x['own_in_top5'] for x in sr),query_metrics=qout,dependent_metrics=sr)
    report['limits']='All IPA queries are out-of-domain against Korean WK15CAN2. No expected Korean labels, no acceptance test. Secondary same-source/rate retrieval only; not independent speaker or lexical test.'
    (D/'comparison.json').write_text(json.dumps(report,indent=2,sort_keys=True)+'\n')
    print({k:v for k,v in report.items() if k!='results'});print({k:{a:b for a,b in v.items() if a not in ('query_metrics','dependent_metrics')} for k,v in report['results'].items()})
def math_ceil(x):
    return int(x) if x==int(x) else int(x)+1
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:run()
    else:p.print_help()
