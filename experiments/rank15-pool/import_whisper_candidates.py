"""Review-only append of source-described human whispered word hints."""
import argparse
import hashlib
import json
import pathlib
import sqlite3
import shutil
import struct

import pool_ingest as pool
from pool_candidate_contract import WHISPER_ORIGIN,validate_row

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
    rows=exact(receipt,receipt_sha);s=exact(source,source_sha)
    check(s['language']=='eng' and s['mode']=='HUMAN_WHISPER_ISOLATED'
          and s['license']=='CC0-1.0' and s['noise']=='UNMEASURED'
          and s['autoaccept'] is False and type(s['confirmed_hits']) is int and s['confirmed_hits']==0
          and s['acoustic_diagnostic']['not_classifier'] is True,'invalid source')
    check([r['rate'] for r in rows]==list(R),'rate set mismatch')
    pcm=set();frames=set()
    for q in rows:
        check(q['source']==s and q['candidate_eligible'] is True and q['autoaccept'] is False
              and q['standard'] is False and type(q['confirmed_hits']) is int and q['confirmed_hits']==0
              and q['role']=='PUBLIC_ADVISORY_ONLY' and q['sample_rate']==16000
              and q['atempo']==R[q['rate']],'invalid observation')
        blob=bytes.fromhex(q['rank_blob_hex']);codes=struct.unpack('<'+'H'*(len(blob)//2),blob)
        check(len(codes)==q['rank_count'] and 0<len(codes)<=128 and H(blob)==q['rank_sha']
              and all(v<32768 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid packed codes')
        check(q['pcm_sha'] not in pcm and q['rank_sha'] not in frames,'duplicate observation')
        pcm.add(q['pcm_sha']);frames.add(q['rank_sha'])
        rate=float(q['rate']);kind='none' if rate==1 else 'atempo:1.5+2' if rate==3 else 'atempo'
        identity=dict(source_sha=s['source_sha256'],revision=s['source_revision'],hint=s['label_hint'],
                      rate=rate,pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=receipt_sha)
        cid=H(J(identity).encode());label='human:'+cid;ordinal=int(cid[:15],16)
        extra=dict(candidate_sha256=cid,source_ref=s['source_sha256'][:24],source_sha256=s['source_sha256'],
                   source_provenance_manifest_sha256=receipt_sha,source_manifest_sha256=source_sha,
                   source_url=s['source_url'],attribution=s['author'],license=s['license'],license_url=s['license_url'],
                   modification='actual Ogg decoded mono16k PCM; dependent atempo variants; packed Rank15 only',
                   label_hint_word=s['label_hint'],label_hint_cp=None,label_hint_provenance='SOURCE_CAPTION_HINT_UNVERIFIED',
                   role='PUBLIC_ADVISORY_ONLY',mode_hint=s['mode'],mode_evidence='SOURCE_DESCRIPTION_NOT_CLASSIFIER',
                   source_held=False,noise_condition='UNMEASURED',confirmed=False,auto_accept=False,
                   lexical_join_eligible=False,training_eligible=False,verified_hit_increment=0,standard=False,
                   source_group=s['source_group'],source_revision=s['source_revision'],source_sha1=s['source_media_sha1'],
                   source_pcm_sha256=s['source_pcm_sha'],source_sample_count=s['source_samples'],
                   sample_count=q['samples'],sample_rate=16000,recipe=q['atempo'],dependent_variant=rate!=1.,
                   independent_new_speaker=False)
        tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
        row=dict(sha256=pool.sha_key('en-us',label,'whisper','unknown',q['rate'],kind,q['rank_sha'],WHISPER_ORIGIN,ordinal),
                 lang='en-us',label=label,codepoint=None,mode='whisper',noise='unknown',speed=q['rate'],stretch_kind=kind,
                 source='human-public',synth_ver='none-human',round='human-public-whisper-review',tags=J(tags),
                 frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=WHISPER_ORIGIN,origin_row=ordinal,
                 code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=rate,
                 rate_observed=q['actual_rate'],canonical_id=None,extra=J(extra))
        validate_row(row);yield row


def run(base,base_sha,output,*args):
    check(base.resolve()!=output.resolve() and not output.exists(),'new copy only')
    check(H(base.read_bytes())==base_sha,'base SHA mismatch')
    rows=list(load_rows(*args));s=read_db(base)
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
    finally:s.close()
    return dict(base_rows=n,inserted=len(rows),repeat_inserted=0,final_rows=final,actual_sources=1,
      known_pcm_overlap=0,known_source_overlap=0,frame_hash_overlap_retained=overlap,
      prior_rows_equal=True,prior_meta_equal=True,verified_hits=0,verified_lexical=0,production_safe=False,
      base_sha256=base_sha,copy_sha256=H(output.read_bytes()),receipt_sha256=args[1])


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output-copy','receipt','source'):
        p.add_argument('--'+n,required=True,type=pathlib.Path)
    for n in ('base-sha256','receipt-sha256','source-sha256'):
        p.add_argument('--'+n,required=True)
    a=p.parse_args();print(J(run(a.base,a.base_sha256,a.output_copy,a.receipt,a.receipt_sha256,a.source,a.source_sha256)))
