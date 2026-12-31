"""Append Korean real-read word hints to an explicitly pinned review copy only."""
import argparse
import collections
import hashlib
import json
import pathlib
import shutil
import sqlite3
import struct

import pool_ingest as pool
from pool_candidate_contract import KO_WORD_ORIGIN, validate_row

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
ROLE='CORPUS_TRANSCRIPT_AND_UNCONDITIONED_INTERPRETER_AGREEMENT_HINT'


def check(ok,message):
    if not ok: raise ValueError(message)


def load_rows(path,sha,design_path):
    raw=path.read_bytes();check(H(raw)==sha,'receipt SHA mismatch')
    p=json.loads(raw);design_raw=design_path.read_bytes();d=json.loads(design_raw)
    check(H(design_raw)==p['design_sha'],'design SHA mismatch')
    check(d['dataset']=='kresnik/zeroth_korean' and d['split']=='train'
          and d['license']=='CC BY 4.0' and d['mirror']=='https://huggingface.co/datasets/kresnik/zeroth_korean'
          and d['authors']=='Zeroth Project; Lucas Jo and Wonkyum Lee'
          and p['model_sha']=='eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989',
          'unsupported corpus or model')
    sources={s['row_idx']:s for s in p['sources']}
    check(len(sources)==len(p['sources']),'duplicate corpus row')
    check(len({s['source_sha'] for s in sources.values()})==len(sources),'duplicate source file')
    for s in sources.values():
        check(s['role']=='TRAIN_HINT' and s['historical_source_overlap'] is False
              and s['license']==d['license'] and s['source_revision']==d['revision']
              and s['sample_rate']==16000 and s['mode']=='HUMAN_NORMAL_READ' and s['noise']=='UNMEASURED',
              'source role or metadata conflict')
    seen=set();intervals=set();count=0
    for h in p['hints']:
        s=sources[h['source_row']];a,b=h['start_sample'],h['end_sample']
        check(h['source_sha']==s['source_sha'] and h['source_id_sha']==s['source_id_sha']
              and h['source_group_sha']==s['source_group_sha']
              and h['term'] in s['eligible_terms'] and h['term'] in d['terms']
              and h['label_role']==ROLE and h['confirmed_hits']==0 and h['autoaccept'] is False
              and 0<=a<b<=s['samples'] and [q['rate'] for q in h['observations']]==[1,1.5,2],
              'hint source, role, or span mismatch')
        key=(s['source_sha'],a,b);check(key not in intervals,'duplicate interval');intervals.add(key)
        for q in h['observations']:
            check(q['valid'] is True and q['candidate_eligible'] is True and q['duplicate_pcm'] is False
                  and q['confirmed_hits']==0 and q['autoaccept'] is False,'ineligible observation')
            check(q['pcm_sha'] not in seen,'duplicate candidate PCM');seen.add(q['pcm_sha'])
            codes=q['codes'];check(1<=len(codes)<=128 and all(type(v) is int and 0<=v<32768
                  and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'bad rank sequence')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank SHA mismatch')
            ident=dict(source_sha=s['source_sha'],start_sample=a,end_sample=b,term=h['term'],
                       rate=float(q['rate']),pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],
                       source_split=s['role'],receipt_sha=sha)
            cid=H(J(ident).encode());label='human:'+cid;ordinal=int(cid[:15],16)
            speed=format(float(q['rate']),'g');kind='none' if speed=='1' else 'atempo'
            extra=dict(candidate_sha256=cid,source_ref=s['source_sha'][:24],source_sha256=s['source_sha'],
                       source_provenance_manifest_sha256=sha,source_url=d['mirror'],attribution=d['authors'],
                       license=s['license'],license_url='https://creativecommons.org/licenses/by/4.0/',
                       derivative_share_alike_required=False,
                       modification='16k mono PCM, corpus/interpreter agreement interval, 10ms pad, dependent atempo, packed Rank15 only',
                       label_hint_word=h['term'],label_hint_cp=None,label_hint_class='CORPUS_INTERPRETER_UNVERIFIED',
                       label_hint_provenance=ROLE,role='KO_READ_WORD_HINT_ONLY',mode_hint=s['mode'],
                       noise_condition=s['noise'],source_split=s['role'],source_held=False,training_eligible=False,
                       confirmed=False,auto_accept=False,lexical_join_eligible=False,verified_hit_increment=0,
                       source_id_sha=s['source_id_sha'],source_group_sha=s['source_group_sha'],
                       source_row=s['row_idx'],source_revision=s['source_revision'],transcript_sha256=s['transcript_sha'],
                       source_pcm_sha256=s['pcm_sha'],source_checkpoint_sha256=s['checkpoint_sha'],
                       source_design_sha256=p['design_sha'],model_sha256=p['model_sha'],
                       historical_source_overlap=False,sample_rate=16000,source_sample_count=s['samples'],
                       start_sample=a,end_sample_exclusive=b,asr_start=h['asr_start'],asr_end=h['asr_end'],
                       confidence=h['confidence'],sample_count=q['samples'])
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('ko',label,'normal','unknown',speed,kind,q['rank_sha'],KO_WORD_ORIGIN,ordinal),
                     lang='ko',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,
                     stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-ko-word-review',
                     tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=KO_WORD_ORIGIN,
                     origin_row=ordinal,code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],
                     rate_requested=float(q['rate']),rate_observed=None,canonical_id=None,extra=J(extra))
            validate_row(row);count+=1;yield row
    summary=p['summary']
    check(summary['actual_word_hints']==len(intervals) and summary['eligible']==count
          and summary['actual_rate_observations']==count and summary['confirmed_hits']==0
          and summary['actual_source_clips']==len(sources),'summary count mismatch')


def read_db(path):
    c=sqlite3.connect(path.resolve().as_uri()+'?mode=ro&immutable=1',uri=True)
    c.execute('pragma temp_store=memory');return c


def run(base,base_sha,output,receipt,receipt_sha,design_path):
    check(base.resolve()!=output.resolve() and not output.exists(),'output must be new copy')
    check(H(base.read_bytes())==base_sha,'base SHA mismatch')
    rows=list(load_rows(receipt,receipt_sha,design_path))
    s=read_db(base);check(s.execute('pragma integrity_check').fetchone()==('ok',),'corrupt base')
    check(s.execute("select value from pool_meta where key='schema_version'").fetchone()==('rank15-pool-v1',),'wrong schema')
    base_count=s.execute('select count(*) from tokens').fetchone()[0]
    known={v for v, in s.execute('select pcm_sha256 from tokens where pcm_sha256 is not null')}
    known_sources={v for v, in s.execute("select json_extract(extra,'$.source_sha256') from tokens where json_valid(extra)=1") if v}
    known_frames={v for v, in s.execute('select frames_sha256 from tokens where frames_sha256 is not null')}
    ids={v for v, in s.execute('select sha256 from tokens')}
    ords={v for v, in s.execute('select origin_row from tokens where origin=?',(KO_WORD_ORIGIN,))}
    e=[json.loads(r['extra']) for r in rows]
    check(not any(r['pcm_sha256'] in known or r['sha256'] in ids or r['origin_row'] in ords for r in rows),'existing candidate alias')
    check(not any(x['source_sha256'] in known_sources or x['source_pcm_sha256'] in known for x in e),'prior source overlap')
    check(len({r['sha256'] for r in rows})==len(rows)==len({r['origin_row'] for r in rows}),'candidate key collision')
    overlap=sum(r['frames_sha256'] in known_frames for r in rows)
    owned=False;c=None
    try:
        with output.open('xb') as f:
            owned=True
            with base.open('rb') as src: shutil.copyfileobj(src,f)
        c=sqlite3.connect(output);inserted,skipped=pool.insert_rows(c,rows)
        check((inserted,skipped)==(len(rows),0),'unexpected insertion conflict')
        check(pool.insert_rows(c,rows)==(0,len(rows)),'replay not idempotent')
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
        check(all(a==b for a,b in zip(s.execute('select * from tokens order by id'),
            c.execute('select * from tokens where id<=? order by id',(maxid,)),strict=True)),'prior rows changed')
        check(list(s.execute('select * from pool_meta order by key'))==list(c.execute('select * from pool_meta order by key')),'prior meta changed')
        check(c.execute('pragma integrity_check').fetchone()==('ok',) and c.execute('pragma foreign_key_check').fetchall()==[],'copy invalid')
        final=c.execute('select count(*) from tokens').fetchone()[0]
        check(final==base_count+inserted,'count mismatch')
        c.close();c=None;check(H(base.read_bytes())==base_sha,'base modified')
    except BaseException:
        if c is not None:c.close()
        if owned:output.unlink(missing_ok=True)
        raise
    finally:s.close()
    return dict(base_rows=base_count,inserted=len(rows),repeat_inserted=0,final_rows=final,
                source_count=len({x['source_sha256'] for x in e}),source_group_count=len({x['source_group_sha'] for x in e}),
                intervals=len({(x['source_sha256'],x['start_sample'],x['end_sample_exclusive']) for x in e}),
                terms=len({x['label_hint_word'] for x in e}),known_pcm_overlap=0,prior_source_overlap=0,
                frame_hash_overlap_retained=overlap,all_prior_rows_equal=True,prior_meta_equal=True,
                verified_lexical=0,verified_hit_increment=0,production_safe=False,base_sha256=base_sha,
                copy_sha256=H(output.read_bytes()),receipt_sha256=receipt_sha)


if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output-copy','receipt','design'):ap.add_argument('--'+n,type=pathlib.Path,required=True)
    ap.add_argument('--base-sha256',required=True);ap.add_argument('--receipt-sha256',required=True)
    a=ap.parse_args();print(J(run(a.base,a.base_sha256,a.output_copy,a.receipt,a.receipt_sha256,a.design)))
