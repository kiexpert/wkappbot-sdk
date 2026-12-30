"""Actual CC0 Korean isolated syllable acquisition audit; candidate-only, not live ASR."""
import hashlib, json, pathlib, subprocess, sys, time
D=pathlib.Path(__file__).resolve().parent
sys.path[:0]=[str(D.parent), str(D.parent.parent/'rank15-expansion')]
RATES={'1':'anull','1.5':'atempo=1.5','3':'atempo=1.5,atempo=2'}
def pcm(path,chain):
    return subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',path,'-af',chain,
                                    '-ar','16000','-ac','1','-f','s16le','pipe:1'],timeout=15)
def stats(rows,arm):
    n=len(rows)
    ok=[r[arm] for r in rows if r[arm]['status']=='CANDIDATE_ONLY']
    return {'n':n,'top1':sum(r[arm]['top1'] for r in rows),'top1_tied':sum(r[arm]['top1_tied'] for r in rows),
            'top5':sum(r[arm]['top5'] for r in rows),'overflow':sum(r[arm]['status']=='SHORTLIST_OVERFLOW' for r in rows),
            'invalid':sum(r[arm]['status']=='INVALID_SEQUENCE' for r in rows),
            'no_candidate':n-len(ok),'p95_ms':sorted(r[arm]['ms'] for r in rows)[round(.95*(n-1))] if n else None}
def main():
    import rank15_core as codec
    import band0_index as b2
    from overflow_review import ExpandedReview
    sources=json.load(open('sources.json'))
    bank=codec.parse_can2(pathlib.Path('bank.bin').read_bytes())
    labels={r['spelling'] for r in bank}
    obs=[(r['spelling'],r['codes']) for r in bank]
    old=b2.Rank15Band0Search(obs); old._ensure_rank()
    extended=ExpandedReview(obs,96);extended._ensure_rank()
    arms=[('full8_40',old,False),('B2_40',old,True),('B2_96',extended,True)]
    rows=[]; seen=set()
    for src in sources:
        if src['sha256'] in seen:continue
        seen.add(src['sha256'])
        actual=pathlib.Path(src['path']).read_bytes()
        if hashlib.sha256(actual).hexdigest()!=src['sha256']:raise ValueError('wrong source')
        for rate,chain in RATES.items():
            raw=pcm(src['path'],chain)
            if len(raw)<1024:continue
            codes=codec.sketch(raw)
            r={k:src[k] for k in ('pageid','label','source','license','sha256','speaker')}
            r.update(rate=rate,pcm_sha256=hashlib.sha256(raw).hexdigest(),samples=len(raw)//2,codes=codes,
                     token_status='candidate_only',phonation='pronunciation_not_whisper_labeled',noise='unknown',role='source_labeled_candidate',
                     verified_hits=0,canonical_id=None,autoaccept=False,training=False,standard=False,
                     non_t0_resonance='UNKNOWN',bank_label_present=src['label'] in labels)
            for name,search,drop in arms:
                t=time.perf_counter_ns();ans=search.query(codes,drop_band0=drop);ms=(time.perf_counter_ns()-t)/1e6
                if ans['status']=='CANDIDATE_ONLY':
                    hits=ans['top1_labels'];cand=ans['candidates']
                    r[name]={'status':ans['status'],'top1':cand[0]['label']==src['label'],'top1_tied':src['label'] in hits,
                        'top5':src['label'] in [c['label'] for c in cand],'top_tied':ans['top_tied'],'candidate_count':len(cand),'ms':round(ms,4)}
                else:r[name]={'status':ans['status'],'top1':False,'top1_tied':False,'top5':False,'ms':round(ms,4)}
            if r['B2_40']['status']!='SHORTLIST_OVERFLOW':
                left={k:v for k,v in r['B2_40'].items() if k!='ms'}
                right={k:v for k,v in r['B2_96'].items() if k!='ms'}
                if left!=right:raise AssertionError('nonoverflow evidence drift')
            rows.append(r)
    summary={'scope':'actual isolated Korean normal speech vs pinned synthetic candidate bank; no live/whisper/lexical claim beyond isolated label',
             'source_count':len(seen),'unique_labels':len({r['label'] for r in rows}),'bank_labels':len(labels),'bank_observations':len(obs),
             'total_codes':sum(len(r['codes']) for r in rows),'rate_results':{},'covered_label_results':{}}
    for rate in RATES:
        allrows=[r for r in rows if r['rate']==rate]
        covered=[r for r in allrows if r['bank_label_present']]
        summary['rate_results'][rate]={n:stats(allrows,n) for n,_,_ in arms}
        summary['covered_label_results'][rate]={n:stats(covered,n) for n,_,_ in arms}
    pathlib.Path('human-observations.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2)+'\n')
    pathlib.Path('human-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps(summary,ensure_ascii=False))
if __name__=='__main__':
 import argparse
 parser=argparse.ArgumentParser(description=__doc__)
 parser.add_argument('--run',action='store_true')
 if parser.parse_args().run:main()
 else:parser.print_help()
