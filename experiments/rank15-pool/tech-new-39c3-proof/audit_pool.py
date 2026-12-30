"""Read-only exact pool overlap audit; no rows inserted or updated."""
import argparse,pathlib,sqlite3,json,hashlib,collections
P=pathlib.Path(__file__).resolve().parent;ROOT=P.parent;H=lambda b:hashlib.sha256(b).hexdigest()


def run(db,output):
    pin='22b2f439e891cf7dfb9499051d3804777a01692a7dba6a92bce42f4416c17cb4';assert H(db.read_bytes())==pin
    c=sqlite3.connect(db.resolve().as_uri()+'?mode=ro&immutable=1',uri=True);assert c.execute('select count(*) from tokens').fetchone()[0]==118082
    pcm=set();rank=set();src=set();urls=set();terms=set();origin=collections.Counter()
    for a,b,blob,ex,o,l in c.execute('select pcm_sha256,frames_sha256,frames_blob,extra,origin,label from tokens'):
     if a:pcm.add(a)
     actual=H(blob);rank.add(actual)
     if b:assert b==actual
     origin[o]+=1
     if o=='EN_R1_ESPEAK':terms.add(l)
     try:obj=json.loads(ex or '{}')
     except json.JSONDecodeError:continue
     if not isinstance(obj,dict):continue
     for k,v in obj.items():
      if not isinstance(v,str):continue
      if k in ('source_sha256','source_audio_sha256','source_file_sha256','source_pcm_sha256','source_sha','source_wav_sha256','origin_audio_sha256','source_media_sha256'):src.add(v)
      if k in ('source_url','source_page','source_media_url','source_page_url'):urls.add(v)
     if obj.get('label_hint_word'):terms.add(obj['label_hint_word'])
    c.close()
    results={};allrows=[];allterms=set();allsource=set();allurls=set()
    for n in ('pager','printing'):
     f=ROOT/f'tech-new-{n}'/'candidates.json';x=json.loads(f.read_text());assert not x['summary']['missing'] and x['summary']['status']=='TRAIN_HINT_CANDIDATE_ONLY'
     ss={a['audio_sha']for a in x['sources']};uu={a['source_url']for a in x['sources']};assert len(ss)==len(uu)==1
     rr=[(h,q) for h in x['hints']for q in h['observations'] if q['candidate_eligible']];ts={h['term']for h,q in rr};rpcm={q['pcm_sha']for h,q in rr};rrank={q['rank_sha']for h,q in rr};assert len(rpcm)==len(rr)
     results[n]=dict(receipt_sha256=H(f.read_bytes()),sources=len(ss),rows=len(rr),source_overlap=sorted(ss&src),url_overlap=sorted(uu&urls),pcm_overlap=sum(q['pcm_sha']in pcm for h,q in rr),frame_overlap=sum(q['rank_sha']in rank for h,q in rr),distinct_rank_sha=len(rrank),new_terms=sorted(ts-terms),terms=sorted(ts))
     assert not allsource&ss and not allurls&uu;allsource|=ss;allurls|=uu;allrows+=rr;allterms|=ts
    rp=[q['pcm_sha']for h,q in allrows];rq=[q['rank_sha']for h,q in allrows];assert len(rp)==len(set(rp))
    res=dict(pool_rows=118082,pool_sha256=pin,pool_distinct_pcm=len(pcm),pool_distinct_rank=len(rank),pool_known_source_hashes=len(src),pool_known_urls=len(urls),source_results=results,total_candidates=len(allrows),distinct_pcm=len(set(rp)),distinct_rank_sha=len(set(rq)),within_batch_duplicate_rank=len(rq)-len(set(rq)),total_terms=len(allterms),new_vs_pool_terms=sorted(allterms-terms),pool_unchanged=H(db.read_bytes())==pin,no_insert=True)
    output.write_text(json.dumps(res,indent=2)+'\n');print(json.dumps(res,indent=2))


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',action='store_true',help='actual audit of an explicitly provided immutable pool and local source receipts')
    p.add_argument('--base',type=pathlib.Path)
    p.add_argument('--output',type=pathlib.Path,default=P/'rerun-pool-audit.json')
    a=p.parse_args()
    if not a.run:
        p.print_help()
        print('Usage check only; pool audit NOT run.')
        return 0
    if a.base is None:
        p.error('--run requires --base')
    run(a.base,a.output)
    return 0

if __name__=='__main__':
    raise SystemExit(main())
