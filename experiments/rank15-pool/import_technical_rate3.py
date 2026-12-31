"""Copy-only append of dependent 3x observations, linked to each exact parent 1x token."""
import argparse
import collections
import hashlib
import json
import pathlib
import shutil
import sqlite3
import struct

import pool_ingest as pool
from pool_candidate_contract import TECH_RATE3_ORIGIN,validate_row
from import_korean_word_candidates import read_db,check

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
PINS=('544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7',
      'bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1')


def exact(path,sha):
    raw=path.read_bytes();check(H(raw)==sha,'SHA mismatch: '+path.name);return json.loads(raw)


def load_rows(db,receipt,sha,attribution,attribution_sha,prior,growth):
    r=exact(receipt,sha);attrib=exact(attribution,attribution_sha)
    check(r['scope']=='TRAIN_HINT dependent variations only' and r['confirmed_hits']==0 and r['autoaccept'] is False,'unsafe receipt scope')
    source_receipts={};intervals={};prior_pcm=set();prior_rank=set()
    for path,pin in zip((prior,growth),PINS,strict=True):
        v=exact(path,pin)
        for s in v['sources']:
            if s['split']=='TEST':continue
            key=(s['source'],s.get('segment_offset',180))
            check(key not in source_receipts,'duplicate excerpt')
            source_receipts[key]=dict(source=s['source'],source_audio_sha=s['audio_sha'],
               excerpt_offset=s.get('segment_offset',180),excerpt_samples=s['excerpt_samples'],
               excerpt_pcm_sha=s['excerpt_pcm_sha'],verified_interval_count=s['hint_count'])
            a=attrib[s['source']]
            check((a['author'],a['source_url'],a['license'],a['source_audio_sha'])==
                 (s['author'],s['source_url'],s['license'],s['audio_sha']),'attribution mismatch')
        for h in v['hints']:
            if h['split']=='TEST':continue
            obs=h['observations'];check([q['rate'] for q in obs]==[1,1.5,2],'parent rates mismatch')
            q=obs[0];check(q['pcm_sha'] not in intervals,'duplicate parent PCM')
            intervals[q['pcm_sha']]=(h,q,pin)
            prior_pcm.update(k['pcm_sha'] for k in obs);prior_rank.update(k['rank_sha'] for k in obs)
    actual={(s['source'],s['excerpt_offset']):s for s in r['source_receipts']}
    check(len(actual)==len(r['source_receipts']) and actual==source_receipts,'excerpt receipt mismatch')
    check(len(attrib)==len({k[0] for k in source_receipts}),'extraneous attribution')
    db.row_factory=sqlite3.Row
    parents={p['pcm_sha256']:dict(p) for p in db.execute(
        "select * from tokens where origin='HUMAN_PUBLIC_TECH_HINT_V1' and rate_requested=1")}
    eligible={k for k,p in parents.items() if json.loads(p['extra'])['source_split']!='TEST'}
    check(set(intervals)==eligible,'prior pool parent coverage mismatch')
    seen=set();pcm_seen=set();rank_seen=set()
    for q in r['candidates']:
        k=q['parent_pcm_sha'];check(k in intervals and k not in seen,'missing or duplicate parent')
        seen.add(k);h,old,pin=intervals[k];parent=parents[k];e=json.loads(parent['extra'])
        check((q['source'],q['source_sha'],q['start_ms'],q['end_ms'],q['term'],q['parent_rank_sha'])==
              (h['source'],h['source_sha'],h['start_ms'],h['end_ms'],h['term'],old['rank_sha']),'interval identity mismatch')
        check((parent['frames_sha256'],parent['code_count'],e['sample_count'],e['source_sha256'],
               e['label_hint_word'],e['start_ms'],e['end_ms'],e['source_split'],e['previous_source_split'],
               e['source_provenance_manifest_sha256'])==
              (old['rank_sha'],len(old['codes']),old['samples'],h['source_sha'],
               h['term'],h['start_ms'],h['end_ms'],h['split'],h.get('previous_split'),pin),'pool parent metadata mismatch')
        check(H(parent['frames_blob'])==old['rank_sha'],'parent stored rank mismatch')
        validate_row(parent)
        check(q['rate']==3 and q['recipe']=='atempo=1.5,atempo=2' and q['valid'] is True
              and q['confirmed_hits']==0 and q['autoaccept'] is False and q['standard'] is False
              and q['role']=='TRAIN_HINT_DEPENDENT_RATE_VARIANT'
              and q['label_role']==e['label_hint_provenance'] and q['mode']=='HUMAN_NORMAL_TECHNICAL_TALK'
              and q['noise']=='UNMEASURED' and q['license']==e['license']
              and all(q[x] is True for x in ('pcm_novel_same_interval','rank_novel_same_interval',
                  'pcm_novel_prior_global','rank_novel_prior_global')),'invalid rate variant flags')
        check(q['pcm_sha'] not in pcm_seen|prior_pcm and q['rank_sha'] not in rank_seen|prior_rank,'prior or internal alias')
        pcm_seen.add(q['pcm_sha']);rank_seen.add(q['rank_sha'])
        codes=q['codes'];check(1<=len(codes)<=128 and all(type(v) is int and 0<=v<32768
                  and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid code sequence')
        blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank SHA mismatch')
        identity=dict(parent_row_sha=parent['sha256'],rate=3.,receipt_sha=sha,pcm_sha=q['pcm_sha'],
                      rank_sha=q['rank_sha'],recipe=q['recipe'])
        cid=H(J(identity).encode());ordinal=int(cid[:15],16);label='human:'+cid
        e.update(parent_candidate_sha256=e['candidate_sha256'],parent_receipt_sha256=e['source_provenance_manifest_sha256'],
                 parent_sample_count=e['sample_count'],parent_role=e['role'],parent_row_sha256=parent['sha256'],
                 parent_pcm_sha256=k,parent_rank_sha256=old['rank_sha'],candidate_sha256=cid,
                 source_provenance_manifest_sha256=sha,sample_count=q['samples'],rate_variant_role=q['role'],
                 source_mode=q['mode'],recipe=q['recipe'],actual_duration_ratio=q['actual_duration_ratio'],
                 dependent_variant=True,independent_new_speaker=False,standard=False,
                 modification=e['modification']+'; chained atempo=1.5,atempo=2',
                 role='HISTORICAL_HELD_TECH_RATE_VARIANT' if e['source_held'] else 'TECH_DEPENDENT_RATE_HINT_ONLY')
        row=dict(parent,sha256=pool.sha_key('en-us',label,'normal','unknown','3','atempo:1.5+2',
             q['rank_sha'],TECH_RATE3_ORIGIN,ordinal),label=label,speed='3',stretch_kind='atempo:1.5+2',
             origin=TECH_RATE3_ORIGIN,origin_row=ordinal,code_count=len(codes),frames_blob=blob,
             frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=3.,
             rate_observed=q['actual_duration_ratio'],round='human-public-tech-rate3-review',extra=J(e))
        row.pop('id');validate_row(row);yield row
    check(seen==set(intervals),'incomplete parent coverage')


def run(base,base_sha,output,receipt,sha,attribution,attribution_sha,prior,growth):
    check(base.resolve()!=output.resolve() and not output.exists(),'new copy only')
    check(H(base.read_bytes())==base_sha,'base SHA mismatch')
    s=read_db(base);check(s.execute('pragma integrity_check').fetchone()==('ok',),'corrupt base')
    check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'wrong schema')
    rows=list(load_rows(s,receipt,sha,attribution,attribution_sha,prior,growth))
    s.row_factory=None
    n=s.execute('select count(*) from tokens').fetchone()[0]
    pcm={v for v, in s.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
    frames={v for v, in s.execute('select frames_sha256 from tokens where frames_sha256 is not null')}
    ids={v for v, in s.execute('select sha256 from tokens')}
    check(len({r['origin_row'] for r in rows})==len(rows)==len({r['sha256'] for r in rows}),'candidate key collision')
    check(not any(r['pcm_sha256'] in pcm or r['frames_sha256'] in frames or r['sha256'] in ids for r in rows),'existing PCM/rank/key alias')
    owned=False;c=None
    try:
        with output.open('xb') as f:
            owned=True
            with base.open('rb') as src:shutil.copyfileobj(src,f)
        c=sqlite3.connect(output)
        check(pool.insert_rows(c,rows)==(len(rows),0),'unexpected insertion conflict')
        check(pool.insert_rows(c,rows)==(0,len(rows)),'replay not idempotent')
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
        check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
             c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior tuple modified')
        check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior meta modified')
        check(c.execute('pragma integrity_check').fetchone()==('ok',) and c.execute('pragma foreign_key_check').fetchall()==[],'copy invalid')
        final=c.execute('select count(*) from tokens').fetchone()[0];check(final==n+len(rows),'count mismatch')
        c.close();c=None;check(H(base.read_bytes())==base_sha,'base modified')
    except BaseException:
        if c is not None:c.close()
        if owned:output.unlink(missing_ok=True)
        raise
    finally:s.close()
    e=[json.loads(r['extra']) for r in rows]
    return dict(base_rows=n,inserted=len(rows),repeat_inserted=0,final_rows=final,
         dependent_parent_intervals=len({x['parent_row_sha256'] for x in e}),
         source_groups=len({x['source_sha256'] for x in e}),independent_new_speakers=0,
         roles=dict(collections.Counter(x['role'] for x in e)),terms=len({x['label_hint_word'] for x in e}),
         known_pcm_overlap=0,known_rank_overlap=0,all_prior_rows_equal=True,prior_meta_equal=True,
         verified_lexical=0,verified_hits=0,production_safe=False,base_sha256=base_sha,
         copy_sha256=H(output.read_bytes()),receipt_sha256=sha)


if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output-copy','receipt','attribution','prior','growth'):
        ap.add_argument('--'+n,type=pathlib.Path,required=True)
    for n in ('base-sha256','receipt-sha256','attribution-sha256'):
        ap.add_argument('--'+n,required=True)
    a=ap.parse_args()
    print(J(run(a.base,a.base_sha256,a.output_copy,a.receipt,a.receipt_sha256,
                a.attribution,a.attribution_sha256,a.prior,a.growth)))
