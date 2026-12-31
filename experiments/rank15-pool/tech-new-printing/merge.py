"""Verify fixed source receipts and emit only provisional four-rate Rank15 candidates."""
import argparse,pathlib,json,hashlib,collections
P=pathlib.Path(__file__).resolve().parent


def run(output,summary_output):
    import rank15_core as r
    P=pathlib.Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
    d=json.loads((P/'design.json').read_text());sha=H((P/'design.json').read_bytes());assert sha in ('5b13efe1f33303c07f4ae49d275459a5e952ef741e46a919df295b680da02c41','e1cf81d4557c25af6fe9bda46f1e499a0dd577fa52d16367d1d294c41dc45058')
    assert H((P/'deny.json').read_bytes())=='388352823e31c687e030dfa35ecb234ccf32d1c6b9e8b264b89cd9fb7a5b9e54';deny=json.loads((P/'deny.json').read_text());oldpcm=set(deny['pcm_sha']);oldsrc=set(deny['source_sha']);assert len(oldsrc)==9 and len(oldpcm)==1017
    srcs=[];h=[];seen=set();dups=0;missing=[]
    for n,meta in d['sources'].items():
     for off in d['segments']:
      f=P/'segments'/f'{n}-{off}.json'
      if not f.exists():missing.append(f.name);continue
      z=json.loads(f.read_text());s=z['source'];assert z['design_sha']==sha and z['model_sha']==d['model_sha'] and s['source']==n and s['segment_offset']==off and s['excerpt_samples']==1920000 and s['split']=='TRAIN_HINT'
      assert s['audio_sha'] not in oldsrc and s['license']=='CC BY 4.0' and s['author']==meta['author'] and s['source_url']==meta['url']
      assert s['audio_sha']==json.loads((P/'acquisition'/f'{n}.mp3.json').read_text())['sha256'] and s['caption_sha']==json.loads((P/'acquisition'/f'{n}.vtt.json').read_text())['sha256']
      for x in z['hints']:
       assert x['source']==n and x['split']=='TRAIN_HINT' and x['source_sha']==s['audio_sha'] and x['term'] in d['terms'] and x['confirmed_hits']==0 and not x['autoaccept']
       assert off*1000<=x['start_ms']<x['end_ms']<=(off+120)*1000 and [q['rate']for q in x['observations']]==[1,1.5,2,3]
       for q in x['observations']:
        assert H(r.pack_codes(q['codes']))==q['rank_sha'] and bool(r.valid_sequence(q['codes']))==q['valid']
        q['duplicate_pcm']=q['pcm_sha'] in seen or q['pcm_sha'] in oldpcm;dups+=q['duplicate_pcm'];seen.add(q['pcm_sha'])
        q['candidate_eligible']=q['valid'] and not q['duplicate_pcm'];q['confirmed_hits']=0;q['autoaccept']=False;q['standard']=False
       x['mode']='HUMAN_NORMAL_TECHNICAL_TALK';x['noise']='UNMEASURED';x['license']='CC BY 4.0';h.append(x)
      assert s['hint_count']==len(z['hints'])
      s['checkpoint_sha']=H(f.read_bytes());srcs.append(s)
    assert len({(x['source'],x['start_ms'],x['end_ms'])for x in h})==len(h)
    assert len({s['audio_sha']for s in srcs})==len({s['source']for s in srcs})
    rows=[(x,q)for x in h for q in x['observations']];labs={x['term']for x,q in rows if q['rate']==1 and q['candidate_eligible']}
    summary=dict(status='TRAIN_HINT_CANDIDATE_ONLY' if not missing else 'PARTIAL_TRAIN_HINT_CHECKPOINT',completed_segments=len(srcs),missing=missing,actual_source_seconds=sum(s['excerpt_samples']for s in srcs)/16000,hints=len(h),observations=len(rows),valid=sum(q['valid']for x,q in rows),duplicate_pcm=dups,candidate_eligible=sum(q['candidate_eligible']for x,q in rows),rank_code_count=sum(len(q['codes'])for x,q in rows if q['candidate_eligible']),unique_terms=len(labs),terms=sorted(labs),source_counts={s:dict(collections.Counter(x['term']for x in h if x['source']==s))for s in d['sources']},by_rate={str(rate):dict(observations=sum(q['rate']==rate for x,q in rows),valid=sum(q['rate']==rate and q['valid']for x,q in rows),eligible=sum(q['rate']==rate and q['candidate_eligible']for x,q in rows))for rate in [1,1.5,2,3]},eligible_sources=len({x['source_sha']for x,q in rows if q['candidate_eligible']}),confirmed_hits=0,score=None,qualification='Actual human normal technical speech, provisional interpreter+caption agreement only; no independent labels or word accuracy/autoaccept/active insertion. Existing canonical DB collision check additionally required before import.')
    output.write_text(json.dumps(dict(design_sha=sha,model_sha=d['model_sha'],sources=srcs,hints=h,summary=summary),indent=2));summary_output.write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary))


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true',help='verify and merge actual pre-existing checkpoint receipts')
    p.add_argument('--output',type=pathlib.Path,default=P/'rerun-candidates.json')
    p.add_argument('--summary',type=pathlib.Path,default=P/'rerun-summary.json')
    a=p.parse_args()
    if not a.run:
        p.print_help()
        print('Usage check only; merge NOT run.')
        return 0
    run(a.output,a.summary)
    return 0

if __name__=='__main__':
    raise SystemExit(main())
