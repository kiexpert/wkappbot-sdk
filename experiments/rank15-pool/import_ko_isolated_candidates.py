"""Append licensed isolated CC0 word/coda metadata hints to a pinned review copy only."""
import argparse
import collections
import hashlib
import json
import pathlib
import shutil
import sqlite3
import struct

import pool_ingest as pool
from pool_candidate_contract import KO_ISOLATED_ORIGIN,validate_row
from import_korean_word_candidates import read_db,check

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
ROLE='SOURCE_STRUCTURED_TRANSCRIPTION_HINT'


def exact(p,h):
    b=p.read_bytes();check(H(b)==h,'SHA mismatch: '+p.name);return json.loads(b)


def load_rows(receipt,sha,manifest,manifest_sha,correction,correction_sha,design,design_sha):
    r=exact(receipt,sha);m=exact(manifest,manifest_sha);z=exact(correction,correction_sha);d=exact(design,design_sha)
    check(r['design_sha']==m['design_sha']==design_sha and z['corrected_manifest_sha']==manifest_sha,
          'design or corrected manifest mismatch')
    check(d['license_allowed']==['CC0-1.0'] and d['rate']==[1,1.5,2,3],'unsupported design')
    planned={x['title']:x['label'] for x in d['sources']}
    sources={s['source_media_id']:s for s in m['sources']}
    corrected={s['source_media_id']:s for s in z['corrections']}
    check(len(sources)==len(m['sources'])==m['eligible'] and set(sources)==set(corrected),
          'source/correction coverage mismatch')
    seen=set();source_seen=set();pcm_sources=set();media_seen=set();count=0;groups=set();matches=0
    for block in r['sources']:
        s=block['source'];mid=s['source_media_id'];original=sources[mid];fix=corrected[mid]
        check(mid not in media_seen and s['source_sha'] not in source_seen and s['pcm_sha'] not in pcm_sources,
              'duplicate source')
        media_seen.add(mid);source_seen.add(s['source_sha']);pcm_sources.add(s['pcm_sha'])
        check(all(s[k]==v for k,v in original.items()),'source metadata mismatch')
        check(s['label']==planned[s['title']] and s['source_group']==fix['speaker_group']
              and s['source_record_id']==fix['record_id'] and s['checkpoint_sha']==fix['corrected_checkpoint_sha'],
              'corrected speaker/record metadata mismatch')
        check(block['design_sha']==design_sha and block['model_sha']=='eea36124087fed26c59996a4761519458e3bd185e8ea9d9865ad8760c4a1d989'
              and s['historical_source_overlap'] is False and s['license']=='CC0-1.0'
              and s['mode']=='HUMAN_NORMAL_ISOLATED' and s['noise']=='UNMEASURED'
              and s['label_role']==ROLE and s['confirmed_hits']==0 and s['autoaccept'] is False,
              'invalid source role or metadata')
        groups.add(s['source_group']);o=block['interpreter'];matches+=o['exact_label_match']
        check([q['rate'] for q in block['observations']]==d['rate'],'missing rate')
        for q in block['observations']:
            check(q['valid'] is True and q['candidate_eligible'] is True and q['duplicate_pcm'] is False
                  and q['confirmed_hits']==0 and q['autoaccept'] is False,'ineligible observation')
            check(q['pcm_sha'] not in seen,'duplicate candidate PCM');seen.add(q['pcm_sha'])
            codes=q['codes'];check(1<=len(codes)<=128 and all(type(v) is int and 0<=v<32768
                 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid rank code')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank hash mismatch')
            rate=float(q['rate']);speed=format(rate,'g');kind='none' if rate==1 else 'atempo:1.5+2' if rate==3 else 'atempo'
            identity=dict(source_sha=s['source_sha'],source_media_id=mid,label_hint=s['label'],
                          rate=rate,pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],receipt_sha=sha)
            cid=H(J(identity).encode());ordinal=int(cid[:15],16);label='human:'+cid
            extra=dict(candidate_sha256=cid,source_ref=s['source_sha'][:24],source_sha256=s['source_sha'],
                       source_provenance_manifest_sha256=sha,source_url=s['source_url'],attribution=s['attribution'],
                       license=s['license'],license_url='https://creativecommons.org/publicdomain/zero/1.0/',
                       derivative_share_alike_required=False,
                       modification='actual isolated WAV to mono16k PCM, dependent atempo (3x chained), packed Rank15 only',
                       label_hint_word=s['label'],label_hint_cp=None,label_hint_class='SOURCE_ISOLATED_METADATA_UNVERIFIED',
                       label_hint_provenance=ROLE,role='KO_ISOLATED_SOURCE_HINT_ONLY',mode_hint=s['mode'],
                       source_split='SOURCE_HINT',source_held=False,noise_condition=s['noise'],
                       confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,
                       verified_hit_increment=0,historical_source_overlap=False,source_group=s['source_group'],
                       source_record_id=s['source_record_id'],source_media_id=mid,source_revision=s['source_revision'],
                       source_sha1=s['source_sha1'],source_pcm_sha256=s['pcm_sha'],
                       source_manifest_sha256=manifest_sha,metadata_correction_sha256=correction_sha,
                       source_checkpoint_sha256=s['checkpoint_sha'],source_design_sha256=design_sha,
                       model_sha256=block['model_sha'],source_sample_count=s['samples'],sample_count=q['samples'],
                       interpreter_exact_label_match=o['exact_label_match'],interpreter_confidence=o['confidence'],
                       interpreter_word_count=o['asr_word_count'],dependent_variant=rate!=1.,
                       independent_new_speaker=False)
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('ko',label,'normal','unknown',speed,kind,q['rank_sha'],KO_ISOLATED_ORIGIN,ordinal),
                     lang='ko',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,
                     stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-ko-isolated-review',
                     tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=KO_ISOLATED_ORIGIN,
                     origin_row=ordinal,code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],
                     rate_requested=rate,rate_observed=None,canonical_id=None,extra=J(extra))
            validate_row(row);count+=1;yield row
    s=r['summary']
    check(media_seen==set(sources) and len(media_seen)==s['actual_source_recordings']
          and len(groups)==s['source_groups'] and count==s['eligible']==s['actual_rate_observations']
          and matches==s['audio_only_exact_label_matches'] and s['confirmed_hits']==0,'summary mismatch')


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
        maxid=s.execute('select max(id) from tokens').fetchone()[0]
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
    return dict(base_rows=n,inserted=len(rows),repeat_inserted=0,final_rows=final,
      actual_sources=len({x['source_sha256'] for x in e}),source_groups=len({x['source_group'] for x in e}),
      distinct_labels=len({x['label_hint_word'] for x in e}),
      supplemental_exact_matches=len({x['source_sha256'] for x in e if x['interpreter_exact_label_match']}),
      known_pcm_overlap=0,known_source_overlap=0,frame_hash_overlap_retained=overlap,
      prior_rows_equal=True,prior_meta_equal=True,verified_hits=0,verified_lexical=0,production_safe=False,
      base_sha256=base_sha,copy_sha256=H(output.read_bytes()),receipt_sha256=args[1])


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    for n in ('base','output-copy','receipt','manifest','correction','design'):
        p.add_argument('--'+n,required=True,type=pathlib.Path)
    for n in ('base-sha256','receipt-sha256','manifest-sha256','correction-sha256','design-sha256'):
        p.add_argument('--'+n,required=True)
    a=p.parse_args();print(J(run(a.base,a.base_sha256,a.output_copy,a.receipt,a.receipt_sha256,a.manifest,
        a.manifest_sha256,a.correction,a.correction_sha256,a.design,a.design_sha256)))
