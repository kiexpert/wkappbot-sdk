"""Map exact public technical advisory receipts into the nonlexical pool lane."""
import collections
import hashlib
import json
import pathlib
import re
import struct

import pool_ingest as pool
from pool_candidate_contract import TECH_ORIGIN, validate_row

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
LABEL_ROLE='INTERPRETER_AND_CAPTION_AGREEMENT_HINT'


def check(value,message):
    if not value: raise ValueError(message)


def load_rows(path,sha):
    raw=path.read_bytes();check(H(raw)==sha,'technical receipt SHA mismatch')
    p=json.loads(raw)
    check(p['model_sha']=='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498',
          'unexpected interpreter model')
    srcs=collections.defaultdict(list);source_roles={}
    for s in p['sources']:
        check(s['license']=='CC BY 4.0' and s['source_url'].startswith('https://media.ccc.de/v/')
              and s['author'] and s['split'] in ('TRAIN','TEST','TRAIN_HINT'),
              'unsupported source provenance')
        role=(s['source'],s['split'],s.get('previous_split'))
        check(source_roles.setdefault(s['audio_sha'],role)==role,'conflicting source role')
        if s['split']=='TRAIN_HINT':
            check(re.fullmatch(r'[0-9a-f]{64}',s.get('checkpoint_sha','')) is not None,
                  'new source missing segment checkpoint hash')
        srcs[s['source']].append(s)
    intervals=set();seen=set();counts=collections.Counter()
    for h in p['hints']:
        a,b=h['start_ms'],h['end_ms']
        found=[s for s in srcs[h['source']] if s['audio_sha']==h['source_sha']
               and s['split']==h['split'] and s.get('previous_split')==h.get('previous_split')
               and s.get('segment_offset',180)*1000<=a<b
               <=s.get('segment_offset',180)*1000+s['excerpt_samples']/16]
        check(len(found)==1,'missing or ambiguous source interval')
        s=found[0]; counts[(s['source'],s.get('segment_offset',180))]+=1
        k=(h['source_sha'],a,b);check(k not in intervals,'duplicate source interval');intervals.add(k)
        check(h['label_role']==LABEL_ROLE and h.get('confirmed_hits',0)==0
              and h.get('autoaccept',False) is False and [q['rate'] for q in h['observations']]==[1,1.5,2],
              'invalid hint flags or rates')
        for q in h['observations']:
            check(q['valid'] is True and q.get('candidate_eligible',True) is True
                  and q.get('duplicate_pcm',False) is False and q.get('confirmed_hits',0)==0
                  and q.get('autoaccept',False) is False,'unqualified technical observation')
            check(q['pcm_sha'] not in seen,'duplicate technical PCM');seen.add(q['pcm_sha'])
            codes=q['codes'];check(1<=len(codes)<=128 and all(type(v) is int and 0<=v<32768
                 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid rank sequence')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank hash mismatch')
            identity=dict(source_sha=h['source_sha'],start_ms=a,end_ms=b,term=h['term'],
                          rate=float(q['rate']),pcm_sha=q['pcm_sha'],rank_sha=q['rank_sha'],
                          source_split=h['split'],previous_source_split=h.get('previous_split'),receipt_sha=sha)
            cid=H(J(identity).encode());label='human:'+cid;ord_=int(cid[:15],16)
            speed=format(float(q['rate']),'g');kind='none' if speed=='1' else 'atempo'
            held=h['split']=='TEST' or h.get('previous_split')=='TEST'
            role='HISTORICAL_HELD_TECH_HINT' if held else 'TECH_REFERENCE_HINT_ONLY'
            extra=dict(candidate_sha256=cid,source_ref=h['source_sha'][:24],source_sha256=h['source_sha'],
                       source_provenance_manifest_sha256=sha,source_url=s['source_url'],attribution=s['author'],
                       license=s['license'],license_url='https://creativecommons.org/licenses/by/4.0/',
                       derivative_share_alike_required=False,
                       modification='16k mono PCM, actual ASR word interval, 10ms boundary pad, dependent atempo, packed Rank15 only',
                       label_hint_word=h['term'],label_hint_cp=None,label_hint_class='INTERPRETER_CAPTION_UNVERIFIED',
                       label_hint_provenance=LABEL_ROLE,role=role,noise_condition='UNMEASURED',
                       source_split=h['split'],previous_source_split=h.get('previous_split'),source_held=held,
                       confirmed=False,auto_accept=False,lexical_join_eligible=False,training_eligible=False,
                       verified_hit_increment=0,caption_sha256=s['caption_sha'],model_sha256=p['model_sha'],
                       source_excerpt_pcm_sha256=s['excerpt_pcm_sha'],source_checkpoint_sha256=s.get('checkpoint_sha'),
                       source_design_sha256=p['design_sha'],source_segment_offset=s.get('segment_offset',180),
                       start_ms=a,end_ms=b,asr_start_ms=h['asr_start_ms'],asr_end_ms=h['asr_end_ms'],
                       caption_start_ms=h['caption_start_ms'],caption_end_ms=h['caption_end_ms'],
                       confidence=h['confidence'],sample_count=q['samples'])
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('en-us',label,'normal','unknown',speed,kind,q['rank_sha'],TECH_ORIGIN,ord_),
                     lang='en-us',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,
                     stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-tech-review',
                     tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=TECH_ORIGIN,
                     origin_row=ord_,code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],
                     rate_requested=float(q['rate']),rate_observed=None,canonical_id=None,extra=J(extra))
            validate_row(row)
            yield row
    check(all(counts[(s['source'],s.get('segment_offset',180))]==s['hint_count']
              for ss in srcs.values() for s in ss),'source hint count mismatch')
