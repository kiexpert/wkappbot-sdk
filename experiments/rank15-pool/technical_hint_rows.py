"""Map exact public technical advisory receipts into the nonlexical pool lane."""
import collections
import hashlib
import json
import math
import pathlib
import re
import struct

import pool_ingest as pool
from pool_candidate_contract import TECH_ORIGIN, TECH_RATE3_ORIGIN, validate_row

H=lambda b:hashlib.sha256(b).hexdigest()
J=lambda x:json.dumps(x,sort_keys=True,ensure_ascii=False,separators=(',',':'))
LABEL_ROLE='INTERPRETER_AND_CAPTION_AGREEMENT_HINT'
# Explicit fresh, licensed source whitelist; does not broaden historic parser.
FOUR_RATE_SOURCES={
    'pager': ('Max; Julian','https://media.ccc.de/v/39c3-chaospager-how-to-construct-an-open-pager-system-for-c3',
              '6d615b94cca1eb3a3deef768d8dc167c3f8ffe8bba366fdd3b9a935e04ca5646',
              '66a77da23493c7e279eae9c15804d84dfff366fbdad6b22ab13ebadb66217f48',
              '5b13efe1f33303c07f4ae49d275459a5e952ef741e46a919df295b680da02c41'),
    'printing': ('rahix','https://media.ccc.de/v/39c3-design-for-3d-printing',
                 '23681e466596cedab9a594c4314af23f914c0a24d0c20398909ec26181bc5cc5',
                 '859ffb01bddfbddba3d939ae16c942fd4ceff14bda0d574ec53a000869b07ae5',
                 'e1cf81d4557c25af6fe9bda46f1e499a0dd577fa52d16367d1d294c41dc45058'),
    'telephony': ('Harald "LaF0rge" Welte','https://media.ccc.de/v/39c3-isdn-pots-telephony-at-congress-and-camp',
                  'dfc189e8f39e540ceca0bdbc5558704fa2cccda00bcb11f6d8c64156d2dc1174',
                  '9a4cf0f6446b97560985fe07b2c7074699a322d96d508ae172783893831a4583',
                  '78fafeb6518fcbc223205bd90561a34aa4c3ea2a6b28e301ebd878baae1e0040'),
}
FOUR_RATES=(1.,1.5,2.,3.)
RECIPES={1.:'original',1.5:'atempo=1.5',2.:'atempo=2.0',3.:'atempo=1.5,atempo=2'}



def check(value,message):
    if not value: raise ValueError(message)


def load_rows(path,sha,*,four_rate=False):
    raw=path.read_bytes();check(H(raw)==sha,'technical receipt SHA mismatch')
    p=json.loads(raw)
    check(p['model_sha']=='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498',
          'unexpected interpreter model')
    if four_rate:
        summary=p.get('summary')
        check(isinstance(summary,dict) and summary.get('status')=='TRAIN_HINT_CANDIDATE_ONLY'
              and summary.get('missing')==[] and summary.get('completed_segments')==5
              and summary.get('confirmed_hits')==0 and 'score' in summary and summary['score'] is None,
              'incomplete or unsafe four-rate receipt')
    srcs=collections.defaultdict(list);source_roles={}
    for s in p['sources']:
        check(s['license']=='CC BY 4.0' and s['source_url'].startswith('https://media.ccc.de/v/')
              and s['author'] and s['split'] in ('TRAIN','TEST','TRAIN_HINT'),
              'unsupported source provenance')
        if four_rate:
            check(s['source'] in FOUR_RATE_SOURCES and
                  (s['author'],s['source_url'],s['audio_sha'],s['caption_sha'],p['design_sha'])==FOUR_RATE_SOURCES[s['source']]
                  and s['split']=='TRAIN_HINT' and s.get('previous_split') is None
                  and s['excerpt_samples']==1920000 and s['segment_offset'] in (180,300,420,540,660),
                  'unapproved four-rate source')
        role=(s['source'],s['split'],s.get('previous_split'))
        check(source_roles.setdefault(s['audio_sha'],role)==role,'conflicting source role')
        if s['split']=='TRAIN_HINT':
            check(re.fullmatch(r'[0-9a-f]{64}',s.get('checkpoint_sha','')) is not None,
                  'new source missing segment checkpoint hash')
        srcs[s['source']].append(s)
    if four_rate:
        check(len(srcs)==1 and len(p['sources'])==5 and
              {s['segment_offset'] for s in p['sources']}=={180,300,420,540,660},
              'incomplete or duplicate source checkpoints')
    intervals=set();seen=set();rank_seen=set();counts=collections.Counter()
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
              and h.get('autoaccept',False) is False and [q['rate'] for q in h['observations']]==([1,1.5,2,3] if four_rate else [1,1.5,2]),
              'invalid hint flags or rates')
        if four_rate:
            check(h['split']=='TRAIN_HINT' and h.get('previous_split') is None and h['mode']=='HUMAN_NORMAL_TECHNICAL_TALK'
                  and h['noise']=='UNMEASURED' and h['license']=='CC BY 4.0' and h['confirmed_hits']==0
                  and h['autoaccept'] is False,'unsafe four-rate hint')
            validate_four_rate(h['observations'])
        parent=None
        for q in h['observations']:
            check(q['valid'] is True and q.get('candidate_eligible',True) is True
                  and q.get('duplicate_pcm',False) is False and q.get('confirmed_hits',0)==0
                  and q.get('autoaccept',False) is False,'unqualified technical observation')
            check(q['pcm_sha'] not in seen,'duplicate technical PCM');seen.add(q['pcm_sha'])
            codes=q['codes'];check(1<=len(codes)<=128 and all(type(v) is int and 0<=v<32768
                 and len({(v>>j)&7 for j in range(0,13,3)})==5 for v in codes),'invalid rank sequence')
            blob=struct.pack('<'+'H'*len(codes),*codes);check(H(blob)==q['rank_sha'],'rank hash mismatch')
            if four_rate:
                check(q['rank_sha'] not in rank_seen,'duplicate four-rate rank');rank_seen.add(q['rank_sha'])
                if q['rate']==3:
                    check(parent is not None,'missing exact 1x parent')
                    yield map_rate3(parent,q,sha,blob)
                    continue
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
            if four_rate:
                extra.update(standard=False,recipe=q['recipe'],actual_duration_ratio=q['actual_duration_ratio'],
                             dependent_variant=q['rate']!=1.,independent_new_speaker=False,
                             source_mode='HUMAN_NORMAL_TECHNICAL_TALK')
            tags=pool.tags_for('unknown',['human','candidate-only','no-lexical-join','no-auto-accept','license:'+s['license']])
            row=dict(sha256=pool.sha_key('en-us',label,'normal','unknown',speed,kind,q['rank_sha'],TECH_ORIGIN,ord_),
                     lang='en-us',label=label,codepoint=None,mode='normal',noise='unknown',speed=speed,
                     stretch_kind=kind,source='human-public',synth_ver='none-human',round='human-public-tech-review',
                     tags=J(tags),frames_blob=blob,created_at='2026-12-30T00:00:00Z',origin=TECH_ORIGIN,
                     origin_row=ord_,code_count=len(codes),frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],
                     rate_requested=float(q['rate']),rate_observed=q['actual_duration_ratio'] if four_rate else None,canonical_id=None,extra=J(extra))
            validate_row(row)
            if four_rate and q['rate']==1: parent=row
            yield row
    check(all(counts[(s['source'],s.get('segment_offset',180))]==s['hint_count']
              for ss in srcs.values() for s in ss),'source hint count mismatch')


def validate_four_rate(obs):
    check(tuple(q['rate'] for q in obs)==FOUR_RATES,'four-rate order mismatch')
    n=obs[0]['samples'];check(type(n) is int and n>0,'invalid parent sample count')
    for q in obs:
        rate=q['rate'];m=q['samples'];ratio=q['actual_duration_ratio']
        check(type(rate) in (float,int) and rate in RECIPES and q['recipe']==RECIPES[rate]
              and type(m) is int and 0<m<=n and (rate==1 or m<n)
              and type(ratio) in (float,int) and math.isfinite(ratio) and abs(ratio-n/m)<1e-9
              and q['valid'] is True and q['candidate_eligible'] is True and q['duplicate_pcm'] is False
              and q['confirmed_hits']==0 and q['autoaccept'] is False and q['standard'] is False,
              'invalid actual four-rate recipe, sample ratio or flags')


def map_rate3(parent,q,sha,blob):
    # Reuse exact existing RATE3 contract and parent row identity, no new schema/origin.
    e=json.loads(parent['extra']);ratio=q['actual_duration_ratio']
    check(parent['origin']==TECH_ORIGIN and parent['rate_requested']==1. and
          e['source_split']=='TRAIN_HINT' and e['source_held'] is False and
          q['pcm_sha']!=parent['pcm_sha256'] and q['rank_sha']!=parent['frames_sha256'],
          'unsafe dependent-rate parent')
    identity=dict(parent_row_sha=parent['sha256'],rate=3.,receipt_sha=sha,pcm_sha=q['pcm_sha'],
                  rank_sha=q['rank_sha'],recipe=q['recipe'])
    cid=H(J(identity).encode());ordinal=int(cid[:15],16);label='human:'+cid
    e.update(parent_candidate_sha256=e['candidate_sha256'],parent_receipt_sha256=e['source_provenance_manifest_sha256'],
             parent_sample_count=e['sample_count'],parent_role=e['role'],parent_row_sha256=parent['sha256'],
             parent_pcm_sha256=parent['pcm_sha256'],parent_rank_sha256=parent['frames_sha256'],
             candidate_sha256=cid,source_provenance_manifest_sha256=sha,sample_count=q['samples'],
             rate_variant_role='TRAIN_HINT_DEPENDENT_RATE_VARIANT',source_mode='HUMAN_NORMAL_TECHNICAL_TALK',
             recipe=q['recipe'],actual_duration_ratio=ratio,dependent_variant=True,independent_new_speaker=False,
             standard=False,modification=e['modification']+'; chained atempo=1.5,atempo=2',
             role='TECH_DEPENDENT_RATE_HINT_ONLY')
    row=dict(parent,sha256=pool.sha_key('en-us',label,'normal','unknown','3','atempo:1.5+2',
             q['rank_sha'],TECH_RATE3_ORIGIN,ordinal),label=label,speed='3',stretch_kind='atempo:1.5+2',
             origin=TECH_RATE3_ORIGIN,origin_row=ordinal,code_count=len(q['codes']),frames_blob=blob,
             frames_sha256=q['rank_sha'],pcm_sha256=q['pcm_sha'],rate_requested=3.,rate_observed=ratio,
             round='human-public-tech-rate3-review',extra=J(e))
    validate_row(row);return row
