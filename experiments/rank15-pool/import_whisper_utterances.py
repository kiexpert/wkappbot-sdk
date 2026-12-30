"""Review-only append of source-described unaligned human whisper utterances."""
import argparse
from contextlib import closing
import hashlib
import json
import pathlib
import sqlite3
import shutil
import struct
import sys

import pool_ingest as pool
from pool_candidate_contract import WHISPER_UTTERANCE_ORIGIN,validate_row

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda o:json.dumps(o,sort_keys=True,ensure_ascii=False,separators=(',',':'))
R={'1':'','1.5':'atempo=1.5','2':'atempo=2','3':'atempo=1.5,atempo=2'}


def check(condition,message):
    if not condition:raise ValueError(message)


def exact(path,sha):
    b=path.read_bytes();check(H(b)==sha,'SHA mismatch');return json.loads(b)


def read_db(path):
    return sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True)


def load_rows(receipt,receipt_sha,source,source_sha):
    r=exact(receipt,receipt_sha);s=exact(source,source_sha)
    if s.get('dataset')=='hey-lemon/streaming-dictation-asr':
        yield from load_lemon_rows(r,s,receipt_sha,source_sha);return
    check(s['dataset']=='danielrosehill/ASR-Eval-Bench' and s['revision']=='3f37d946a6240b948c1861fc8766282bd2e98802'
          and s['license']=='CC BY 4.0' and s['raw_available'] is False
          and s['source_kind']=='author-labelled actual human whispered style','invalid source')
    check(r['lexical_accuracy'] is None and r['confirmed_hits']==0 and r['independent_new_speakers']==0,'invalid summary')
    pins={p['row_idx']:p for p in s['verified_source_pins']};groups={}
    check(len(pins)==len(s['verified_source_pins'])==r['source_count'],'source count mismatch')
    for q in r['candidates']:groups.setdefault(q['source_row'],[]).append(q)
    check(set(pins)==set(groups),'source rows mismatch')
    pcm=set();frames=set();source_ids=set();old_pins=0
    recipe={1:None,1.5:'atempo=1.5',2:'atempo=2',3:'atempo=1.5,atempo=2'}
    for idx,qs in groups.items():
        p=pins[idx];check([q['rate'] for q in qs]==list(recipe),'rate set mismatch')
        parent=qs[0];count=len(parent['codes']);known='original_pcm_sha' in p
        check(p['source_sha'] not in source_ids,'duplicate source')
        source_ids.add(p['source_sha'])
        if known:
            check(parent['pcm_sha']==p['original_pcm_sha'] and parent['rank_sha']==p['original_rank_sha']
                  and parent['samples']==p['samples'] and count==p['original_rank_count'],'prior original mismatch')
            old_pins+=1
        for q in qs:
            check(q['source_sha']==p['source_sha'] and q['parent_pcm_sha']==parent['pcm_sha']
                  and q['valid'] is True and q['label'] is None and q['standard'] is False and q['autoaccept'] is False
                  and type(q['confirmed_hits']) is int and q['confirmed_hits']==0
                  and q['role']=='ARCHIVE_ONLY_DEPENDENT_RATE_VARIANT' and q['mode']=='ACTUAL_HUMAN_WHISPER_STYLE'
                  and q['scope']=='UTTERANCE_ONLY_UNALIGNED' and q['recipe']==recipe[q['rate']],'invalid observation')
            codes=q['codes'];check(0<len(codes)<=128 and all(type(v) is int and 0<=v<32768
                 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid rank')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank SHA mismatch')
            check(q['pcm_sha'] not in pcm and q['rank_sha'] not in frames,'duplicate observation')
            pcm.add(q['pcm_sha']);frames.add(q['rank_sha'])
            rate=float(q['rate']);speed=format(rate,'g');kind='none' if rate==1 else 'atempo:1.5+2' if rate==3 else 'atempo'
            identity=dict(source_sha=p['source_sha'],source_row=idx,revision=s['revision'],rate=rate,
                          pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=receipt_sha)
            cid=H(J(identity).encode());label='human:'+cid;ordinal=int(cid[:15],16)
            extra=dict(candidate_sha256=cid,source_ref=p['source_sha'][:24],source_sha256=p['source_sha'],
                       source_provenance_manifest_sha256=receipt_sha,source_manifest_sha256=source_sha,
                       source_url=s['source_card'],attribution=s['creator'],license=s['license'],
                       license_url='https://creativecommons.org/licenses/by/4.0/',
                       modification='actual WAV to mono16k PCM; dependent atempo variants; packed Rank15 only',
                       label_hint_word=None,label_hint_cp=None,label_hint_provenance='UNALIGNED_NO_LEXICAL_LABEL',
                       role=q['role'],mode_hint=q['mode'],mode_evidence='SOURCE_DESCRIPTION_NOT_CLASSIFIER',
                       source_scope=q['scope'],source_held=True,noise_condition='UNMEASURED',confirmed=False,
                       auto_accept=False,lexical_join_eligible=False,training_eligible=False,verified_hit_increment=0,
                       standard=False,source_row=idx,source_revision=s['revision'],source_pcm_sha256=parent['pcm_sha'],
                       source_sample_count=parent['samples'],parent_rank_sha256=parent['rank_sha'],
                       prior_original_exact_pin=known,sample_count=q['samples'],sample_rate=16000,
                       recipe=q['recipe'],dependent_variant=rate!=1.,independent_new_speaker=False)
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('en-us',label,'whisper','unknown',speed,kind,q['rank_sha'],WHISPER_UTTERANCE_ORIGIN,ordinal),
                     lang='en-us',label=label,codepoint=None,mode='whisper',noise='unknown',speed=speed,stretch_kind=kind,
                     source='human-public',synth_ver='none-human',round='human-public-whisper-utterance-review',tags=J(tags),
                     frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=WHISPER_UTTERANCE_ORIGIN,origin_row=ordinal,
                     code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=rate,
                     rate_observed=parent['samples']/q['samples'],canonical_id=None,extra=J(extra))
            validate_row(row);yield row
    check(len(pcm)==len(frames)==r['valid']==r['unique_rank']==r['unique_pcm']
          and old_pins==r['previously_verified_original_rank_rows'],'summary mismatch')


def load_lemon_rows(r,s,receipt_sha,source_sha):
    """Pinned historic source population, no prior exact original pin claim."""
    check(s['dataset']=='hey-lemon/streaming-dictation-asr'
          and s['revision']=='1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
          and s['license']=='CC BY 4.0' and s['source_card']=='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr'
          and s['metadata_sha']=='0412d8c57f46e834c3ab83895a9c26c101e1fb2ec51cb9ce426b7cc1d2672488'
          and s['extractor_sha']=='b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a'
          and s['total_whisper_count']==16 and s['raw_retained'] is False and s['script_retained'] is False
          and s['source_group']=='Hey-Lemon author-team single consenting study speaker'
          and s['rates']==R,'invalid pinned design')
    check(r['design_sha']==source_sha and r['status']=='complete' and r['no_raw'] is True
          and r['lexical_accuracy'] is None and r['verified_hits']==0
          and r['new_independent_sources']==r['new_independent_speakers']==0,'invalid receipt role')
    planned={x['file']:x['duration_s'] for x in s['chosen']};sources={x['file']:x for x in r['sources']}
    check(len(planned)==len(sources)==len(s['chosen'])==len(r['sources'])==r['actual_sources']==4
          and set(planned)==set(sources),'source coverage mismatch')
    check(len({x['source_sha'] for x in sources.values()})==4
          and len({x['source_pcm_sha'] for x in sources.values()})==4,'duplicate source')
    groups={};pcm=set();frames=set();codes_n=0;variants=0
    for q in r['candidates']:groups.setdefault(q['source_file'],[]).append(q)
    check(set(groups)==set(sources),'candidate source coverage mismatch')
    for name,src in sources.items():
        qs=groups[name];p=qs[0];n=src['samples'];idx=int(name.split('/')[1][:3])
        check([q['rate'] for q in qs]==[1,1.5,2,3]
              and src['source_group']==s['source_group'] and src['mode']=='SOURCE_LABELLED_HUMAN_WHISPER'
              and src['source_role']=='HISTORICAL_RESEARCH_ARCHIVE_ONLY' and src['noise']=='UNMEASURED'
              and src['label_hint'] is None and src['autoaccept'] is False and src['confirmed_hits']==0
              and p['pcm_sha']==src['source_pcm_sha'] and p['samples']==n and abs(n/16000-planned[name])<.05
              and src['duration_s']==n/16000,'source/parent mismatch')
        for q in qs:
            rate=float(q['rate']);speed=format(rate,'g');recipe=R[speed] or None
            check(q['source_sha']==src['source_sha'] and q['parent_pcm_sha']==src['source_pcm_sha']
                  and q['valid'] is True and q['distinct_in_batch'] is True
                  and q['label'] is None and q['role']=='HISTORICAL_ARCHIVE_ONLY'
                  and q['mode']==src['mode'] and q['scope']=='WHOLE_UTTERANCE_UNALIGNED'
                  and q['standard'] is False and q['autoaccept'] is False and q['confirmed_hits']==0
                  and q['training_eligible'] is False and q['independent_new_speaker'] is False
                  and q['dependent_variant'] is (rate!=1.) and q['recipe']==R[speed]
                  and type(q['samples']) is int and 0<q['samples']<=n
                  and abs(q['actual_rate']-n/q['samples'])<1e-9,'invalid rate/source role')
            codes=q['codes'];check(0<len(codes)<=128 and all(type(v) is int and 0<=v<32768
                 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid rank')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank SHA mismatch')
            check(q['pcm_sha'] not in pcm and q['rank_sha'] not in frames,'duplicate observation')
            pcm.add(q['pcm_sha']);frames.add(q['rank_sha']);codes_n+=len(codes);variants+=rate!=1.
            kind='none' if rate==1 else 'atempo:1.5+2' if rate==3 else 'atempo'
            identity=dict(source_sha=src['source_sha'],source_row=idx,revision=s['revision'],rate=rate,
                          pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=receipt_sha)
            cid=H(J(identity).encode());label='human:'+cid;ordinal=int(cid[:15],16)
            extra=dict(candidate_sha256=cid,source_ref=src['source_sha'][:24],source_sha256=src['source_sha'],
                       source_provenance_manifest_sha256=receipt_sha,source_manifest_sha256=source_sha,
                       source_url=s['source_card'],attribution=s['attribution'],license=s['license'],
                       license_url='https://creativecommons.org/licenses/by/4.0/',
                       modification='actual mono16k WAV; dependent atempo variants; packed Rank15 only',
                       label_hint_word=None,label_hint_cp=None,label_hint_provenance='UNALIGNED_NO_LEXICAL_LABEL',
                       role=q['role'],mode_hint=q['mode'],mode_evidence='SOURCE_DESCRIPTION_NOT_CLASSIFIER',
                       source_scope='UTTERANCE_ONLY_UNALIGNED',source_held=True,noise_condition='UNMEASURED',
                       confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,
                       verified_hit_increment=0,standard=False,source_row=idx,source_revision=s['revision'],
                       source_pcm_sha256=src['source_pcm_sha'],source_sample_count=n,parent_rank_sha256=p['rank_sha'],
                       prior_original_exact_pin=False,prior_source_population=True,source_group=s['source_group'],
                       source_file=name,source_metadata_sha256=s['metadata_sha'],sample_count=q['samples'],
                       sample_rate=16000,recipe=recipe,dependent_variant=rate!=1.,independent_new_speaker=False)
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('en-us',label,'whisper','unknown',speed,kind,q['rank_sha'],WHISPER_UTTERANCE_ORIGIN,ordinal),
                     lang='en-us',label=label,codepoint=None,mode='whisper',noise='unknown',speed=speed,stretch_kind=kind,
                     source='human-public',synth_ver='none-human',round='human-public-whisper-utterance-review',tags=J(tags),
                     frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=WHISPER_UTTERANCE_ORIGIN,origin_row=ordinal,
                     code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=rate,
                     rate_observed=n/q['samples'],canonical_id=None,extra=J(extra))
            validate_row(row);yield row
    check(len(pcm)==len(frames)==r['valid_distinct']==len(r['candidates'])==16
          and variants==r['dependent_valid']==12 and codes_n==r['rank_codes'],'summary mismatch')


def run(base,base_sha,output,*args):
    check(base.resolve()!=output.resolve() and not output.exists(),'new copy only')
    check(H(base.read_bytes())==base_sha,'base SHA mismatch')
    rows=list(load_rows(*args))
    with closing(read_db(base)) as s:
        check(s.execute('pragma integrity_check').fetchone()==('ok',),'corrupt base')
        check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'wrong schema')
        n=s.execute('select count(*) from tokens').fetchone()[0]
        pcm={v for v, in s.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
        src={v for v, in s.execute("select json_extract(extra,'$.source_sha256') from tokens where json_valid(extra)=1") if v}
        spcm={v for v, in s.execute("select json_extract(extra,'$.source_pcm_sha256') from tokens where json_valid(extra)=1") if v}
        frames={v for v, in s.execute('select frames_sha256 from tokens where frames_sha256 is not null')}
        ids={v for v, in s.execute('select sha256 from tokens')}
        e=[json.loads(r['extra']) for r in rows]
        check(not any(r['pcm_sha256'] in pcm|spcm or r['sha256'] in ids for r in rows),'existing PCM/key alias')
        check(not any(x['source_sha256'] in src or x['source_pcm_sha256'] in pcm|spcm for x in e),'existing source alias')
        check(len({r['origin_row'] for r in rows})==len(rows)==len({r['sha256'] for r in rows}),'candidate key collision')
        overlap=sum(r['frames_sha256'] in frames for r in rows)
        if any(x['source_url']=='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr' for x in e):
            check(overlap==0,'existing frame alias')
        owned=False;c=None
        try:
            with output.open('xb') as f:
                owned=True
                with base.open('rb') as b:shutil.copyfileobj(b,f)
            c=sqlite3.connect(output)
            check(pool.insert_rows(c,rows)==(len(rows),0),'unexpected conflict')
            check(pool.insert_rows(c,rows)==(0,len(rows)),'replay not idempotent')
            maxid=s.execute('select max(id) from tokens').fetchone()[0] or 0
            check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
                 c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior row changed')
            check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior metadata changed')
            check(c.execute('pragma integrity_check').fetchone()==('ok',) and c.execute('pragma foreign_key_check').fetchall()==[],'copy invalid')
            final=c.execute('select count(*) from tokens').fetchone()[0];check(final==n+len(rows),'count mismatch')
            c.close();c=None;check(H(base.read_bytes())==base_sha,'base modified')
        except BaseException:
            if c is not None:c.close()
            if owned:output.unlink(missing_ok=True)
            raise
        return dict(base_rows=n,inserted=len(rows),repeat_inserted=0,final_rows=final,actual_sources=len({x['source_sha256'] for x in e}),
          known_pcm_overlap=0,known_source_overlap=0,frame_hash_overlap_retained=overlap,
          prior_rows_equal=True,prior_meta_equal=True,verified_hits=0,verified_lexical=0,production_safe=False,
          base_sha256=base_sha,copy_sha256=H(output.read_bytes()),receipt_sha256=args[1])


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output-copy','receipt','source'):
        p.add_argument('--'+n,required=True,type=pathlib.Path)
    for n in ('base-sha256','receipt-sha256','source-sha256'):
        p.add_argument('--'+n,required=True)
    if len(sys.argv)==1:
        p.print_help();raise SystemExit(0)
    a=p.parse_args();print(J(run(a.base,a.base_sha256,a.output_copy,a.receipt,a.receipt_sha256,a.source,a.source_sha256)))
