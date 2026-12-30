"""Review-only human candidate contract for the shared one-table pool."""
import hashlib
import json
import re
from urllib.parse import urlsplit

ORIGIN = 'HUMAN_PUBLIC_CANDIDATE_V1'
TECH_ORIGIN = 'HUMAN_PUBLIC_TECH_HINT_V1'
KO_WORD_ORIGIN = 'HUMAN_PUBLIC_KO_WORD_HINT_V1'
TECH_RATE3_ORIGIN = 'HUMAN_PUBLIC_TECH_RATE3_HINT_V1'
KO_ISOLATED_ORIGIN = 'HUMAN_PUBLIC_KO_ISOLATED_HINT_V1'
WHISPER_ORIGIN = 'HUMAN_PUBLIC_WHISPER_HINT_V1'
WHISPER_UTTERANCE_ORIGIN = 'HUMAN_PUBLIC_WHISPER_UTTERANCE_V1'
OPAQUE = re.compile(r'human:[0-9a-f]{64}\Z')
DIGEST = re.compile(r'[0-9a-f]{64}\Z')
MARKER = 'candidate-only'
UNMEASURED = 'noise:unmeasured'
REQUIRED_TAGS = {MARKER, UNMEASURED, 'human', 'no-lexical-join', 'no-auto-accept'}
LICENSE_URLS = {
    'CC BY-SA 4.0': 'https://creativecommons.org/licenses/by-sa/4.0/',
    'CC-BY-SA-4.0': 'https://creativecommons.org/licenses/by-sa/4.0/',
    'CC-BY-3.0': 'https://creativecommons.org/licenses/by/3.0/',
    'CC BY 4.0': 'https://creativecommons.org/licenses/by/4.0/',
    'CC-BY-4.0': 'https://creativecommons.org/licenses/by/4.0/',
    'CC0': 'https://creativecommons.org/publicdomain/zero/1.0/',
    'CC0-1.0': 'https://creativecommons.org/publicdomain/zero/1.0/',
    'US-government-public-domain': 'https://www.fsi-language-courses.org/fsi-korean-basic-course-original/',
    'US-government-public-domain-original-not-2009-revision': 'https://www.fsi-language-courses.org/fsi-korean-basic-course-original/',
}


def validate_technical(row, extra):
    import math
    split = extra['source_split']
    previous = extra['previous_source_split']
    held = split == 'TEST' or previous == 'TEST'
    expected_role = 'HISTORICAL_HELD_TECH_HINT' if held else 'TECH_REFERENCE_HINT_ONLY'
    values = [extra[k] for k in ('start_ms','end_ms','asr_start_ms','asr_end_ms',
                                  'caption_start_ms','caption_end_ms','confidence')]
    if any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file')):
        return False
    if not all(type(x) in (int,float) and math.isfinite(x) for x in values):
        return False
    a,b,x,y,c,d,conf = values
    identity=dict(source_sha=extra['source_sha256'],start_ms=a,end_ms=b,
                  term=extra['label_hint_word'],rate=row['rate_requested'],
                  pcm_sha=row['pcm_sha256'],rank_sha=row['frames_sha256'],
                  source_split=split,previous_source_split=previous,
                  receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(identity,sort_keys=True,ensure_ascii=False,
                   separators=(',',':')).encode()).hexdigest()
    return (extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and row['lang'] == 'en-us' and row['origin'] == TECH_ORIGIN
            and extra['label_hint_cp'] is None
            and re.fullmatch(r"[a-z]+(?:'[a-z]+)?",extra['label_hint_word'])
            and split in ('TRAIN_HINT','TRAIN','TEST') and previous in (None,'TRAIN','TEST')
            and not (split == 'TRAIN_HINT' and previous is not None)
            and extra['role'] == expected_role and extra['source_held'] is held
            and extra['training_eligible'] is False
            and extra['label_hint_provenance'] == 'INTERPRETER_AND_CAPTION_AGREEMENT_HINT'
            and extra['license'] == 'CC BY 4.0'
            and extra['noise_condition'] == 'UNMEASURED'
            and extra['source_ref'] == extra['source_sha256'][:24]
            and DIGEST.fullmatch(extra['source_excerpt_pcm_sha256'])
            and DIGEST.fullmatch(extra['source_design_sha256'])
            and (extra['source_checkpoint_sha256'] is None or DIGEST.fullmatch(extra['source_checkpoint_sha256']))
            and DIGEST.fullmatch(extra['caption_sha256'])
            and DIGEST.fullmatch(extra['model_sha256'])
            and 0 <= a <= x < y <= b and .12-1e-6 <= (y-x)/1000 <= 1.5+1e-6
            and 0 <= c <= (x+y)/2 <= d and min(y,d)-max(x,c) >= .7*(y-x)-1e-6
            and .8 <= conf <= 1.
            and row['rate_requested'] in (1.,1.5,2.)
            and type(extra['sample_count']) is int and extra['sample_count'] > 0
            and (row['rate_requested'] != 1. or abs(extra['sample_count']-(b-a)*16)<=1)
            and row['speed']==format(float(row['rate_requested']),'g')
            and row['stretch_kind']==('none' if row['rate_requested']==1. else 'atempo'))


def validate_ko_word(row, extra):
    import math
    a,b,n = (extra[k] for k in ('start_sample','end_sample_exclusive','source_sample_count'))
    x,y,conf = (extra[k] for k in ('asr_start','asr_end','confidence'))
    if any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file')):
        return False
    if not (all(type(v) is int for v in (a,b,n)) and 0<=a<b<=n
            and all(type(v) in (int,float) and math.isfinite(v) for v in (x,y,conf))):
        return False
    ident=dict(source_sha=extra['source_sha256'],start_sample=a,end_sample=b,
               term=extra['label_hint_word'],rate=row['rate_requested'],
               pcm_sha=row['pcm_sha256'],rank_sha=row['frames_sha256'],
               source_split=extra['source_split'],receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(ident,sort_keys=True,ensure_ascii=False,
                   separators=(',',':')).encode()).hexdigest()
    return (extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and row['lang']=='ko' and row['origin']==KO_WORD_ORIGIN
            and extra['label_hint_cp'] is None and re.fullmatch(r'[가-힣]{2,12}',extra['label_hint_word'])
            and extra['source_split']=='TRAIN_HINT' and extra['source_held'] is False
            and extra['training_eligible'] is False
            and extra['role']=='KO_READ_WORD_HINT_ONLY' and extra['mode_hint']=='HUMAN_NORMAL_READ'
            and extra['label_hint_provenance']=='CORPUS_TRANSCRIPT_AND_UNCONDITIONED_INTERPRETER_AGREEMENT_HINT'
            and extra['label_hint_class']=='CORPUS_INTERPRETER_UNVERIFIED'
            and extra['license']=='CC BY 4.0' and extra['noise_condition']=='UNMEASURED'
            and extra['source_url']=='https://huggingface.co/datasets/kresnik/zeroth_korean'
            and extra['source_ref']==extra['source_sha256'][:24]
            and all(DIGEST.fullmatch(extra[k]) for k in ('source_id_sha','source_group_sha','transcript_sha256',
                   'source_pcm_sha256','source_checkpoint_sha256','source_design_sha256','model_sha256'))
            and re.fullmatch(r'[0-9a-f]{40}',extra['source_revision'])
            and type(extra['source_row']) is int and extra['source_row']>=0
            and extra['historical_source_overlap'] is False and extra['sample_rate']==16000
            and 0<=x<y<=n/16000 and .12-1e-6<=y-x<=1.5+1e-6 and .8<=conf<=1
            and abs(a/16000-max(0,x-.01))<=1/16000+1e-6
            and abs(b/16000-min(n/16000,y+.01))<=1/16000+1e-6
            and row['rate_requested'] in (1.,1.5,2.)
            and type(extra['sample_count']) is int and extra['sample_count']>0
            and (row['rate_requested']!=1. or extra['sample_count']==b-a)
            and row['speed']==format(float(row['rate_requested']),'g')
            and row['stretch_kind']==('none' if row['rate_requested']==1. else 'atempo'))


def validate_technical_rate3(row, extra):
    import math
    old=dict(extra,candidate_sha256=extra['parent_candidate_sha256'],
             source_provenance_manifest_sha256=extra['parent_receipt_sha256'],
             sample_count=extra['parent_sample_count'],role=extra['parent_role'])
    parent=dict(row,origin=TECH_ORIGIN,origin_row=int(old['candidate_sha256'][:15],16),
                rate_requested=1.,speed='1',stretch_kind='none',
                pcm_sha256=extra['parent_pcm_sha256'],frames_sha256=extra['parent_rank_sha256'])
    parent_fields=('en-us','human:'+old['candidate_sha256'],'normal','unknown','1','none',
                   parent['frames_sha256'],TECH_ORIGIN,parent['origin_row'])
    parent_key=hashlib.sha256('\x1f'.join(map(str,parent_fields)).encode()).hexdigest()
    identity=dict(parent_row_sha=extra['parent_row_sha256'],rate=3.,
                  receipt_sha=extra['source_provenance_manifest_sha256'],
                  pcm_sha=row['pcm_sha256'],rank_sha=row['frames_sha256'],
                  recipe=extra['recipe'])
    digest=hashlib.sha256(json.dumps(identity,sort_keys=True,ensure_ascii=False,
                   separators=(',',':')).encode()).hexdigest()
    held=extra['source_held']
    ratio=extra['actual_duration_ratio']
    return (validate_technical(parent,old) and old['source_split'] in ('TRAIN','TRAIN_HINT')
            and extra['parent_row_sha256']==parent_key
            and extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and extra['role']==('HISTORICAL_HELD_TECH_RATE_VARIANT' if held else 'TECH_DEPENDENT_RATE_HINT_ONLY')
            and extra['rate_variant_role']=='TRAIN_HINT_DEPENDENT_RATE_VARIANT'
            and extra['source_mode']=='HUMAN_NORMAL_TECHNICAL_TALK'
            and extra['dependent_variant'] is True and extra['independent_new_speaker'] is False
            and extra['training_eligible'] is False and extra['standard'] is False
            and row['rate_requested']==3. and row['speed']=='3' and row['stretch_kind']=='atempo:1.5+2'
            and extra['recipe']=='atempo=1.5,atempo=2'
            and type(extra['sample_count']) is int and 0<extra['sample_count']<old['sample_count']
            and type(ratio) in (int,float) and math.isfinite(ratio)
            and abs(ratio-old['sample_count']/extra['sample_count'])<1e-9
            and row['rate_observed']==ratio and DIGEST.fullmatch(extra['parent_receipt_sha256'])
            and DIGEST.fullmatch(extra['parent_pcm_sha256']) and DIGEST.fullmatch(extra['parent_rank_sha256'])
            and row['pcm_sha256']!=extra['parent_pcm_sha256'] and row['frames_sha256']!=extra['parent_rank_sha256'])


def validate_ko_isolated_metadata_v2(row, extra):
    rate=row['rate_requested']
    identity=dict(source_sha=extra['source_sha256'],source_media_id=extra['source_media_id'],
                  label_hint=extra['label_hint_word'],rate=rate,pcm_sha=row['pcm_sha256'],
                  rank_sha=row['frames_sha256'],receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(identity,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()
    n=extra['sample_count'];total=extra['source_sample_count']
    return (not any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
            and extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and row['lang']=='ko' and row['origin']==KO_ISOLATED_ORIGIN
            and extra['label_hint_cp'] is None and re.fullmatch(r'[가-힣]{1,12}',extra['label_hint_word'])
            and extra['label_hint_class']=='SOURCE_ISOLATED_METADATA_UNVERIFIED'
            and extra['label_hint_provenance']=='SOURCE_STRUCTURED_TRANSCRIPTION_HINT'
            and extra['role']=='KO_ISOLATED_SOURCE_HINT_ONLY' and extra['mode_hint']=='HUMAN_NORMAL_ISOLATED'
            and extra['source_split']=='SOURCE_HINT' and extra['source_held'] is False
            and extra['training_eligible'] is False and extra['historical_source_overlap'] is False
            and extra['standard'] is False and extra['license']=='CC0-1.0' and extra['noise_condition']=='UNMEASURED'
            and extra['source_url'].startswith('https://commons.wikimedia.org/wiki/File:')
            and extra['source_ref']==extra['source_sha256'][:24]
            and re.fullmatch(r'Q[1-9][0-9]*',extra['source_group'])
            and re.fullmatch(r'Q[1-9][0-9]*',extra['source_record_id'])
            and extra['source_group']!=extra['source_record_id']
            and re.fullmatch(r'M[1-9][0-9]*',extra['source_media_id'])
            and re.fullmatch(r'[0-9a-f]{40}',extra['source_sha1'])
            and type(extra['source_revision']) is int and extra['source_revision']>0
            and all(DIGEST.fullmatch(extra[k]) for k in ('source_manifest_sha256','record_proof_sha256',
                  'speaker_proof_sha256','source_pcm_sha256','source_checkpoint_sha256'))
            and extra['interpreter_status']=='NOT_RUN' and not any(k.startswith('interpreter_') and k!='interpreter_status' or k=='model_sha256' for k in extra)
            and type(total) is int and total>0 and type(n) is int and 0<n<=total
            and rate in (1.,1.5,2.,3.) and row['speed']==format(float(rate),'g')
            and row['stretch_kind']==('none' if rate==1. else 'atempo:1.5+2' if rate==3. else 'atempo')
            and extra['dependent_variant'] is (rate!=1.) and extra['independent_new_speaker'] is False
            and row['rate_observed']==total/n
            and (rate!=1. or (n==total and row['pcm_sha256']==extra['source_pcm_sha256'])))


def validate_ko_isolated(row, extra):
    if extra.get('source_metadata_version')=='commons-metadata-only-v2':
        return validate_ko_isolated_metadata_v2(row,extra)
    import math
    rate=row['rate_requested']
    identity=dict(source_sha=extra['source_sha256'],source_media_id=extra['source_media_id'],
                  label_hint=extra['label_hint_word'],rate=rate,pcm_sha=row['pcm_sha256'],
                  rank_sha=row['frames_sha256'],receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(identity,sort_keys=True,ensure_ascii=False,
                 separators=(',',':')).encode()).hexdigest()
    match=extra['interpreter_exact_label_match'];conf=extra['interpreter_confidence']
    return (not any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
            and extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and row['lang']=='ko' and row['origin']==KO_ISOLATED_ORIGIN
            and extra['label_hint_cp'] is None and re.fullmatch(r'[가-힣]{1,12}',extra['label_hint_word'])
            and extra['label_hint_class']=='SOURCE_ISOLATED_METADATA_UNVERIFIED'
            and extra['label_hint_provenance']=='SOURCE_STRUCTURED_TRANSCRIPTION_HINT'
            and extra['role']=='KO_ISOLATED_SOURCE_HINT_ONLY' and extra['mode_hint']=='HUMAN_NORMAL_ISOLATED'
            and extra['source_split']=='SOURCE_HINT' and extra['source_held'] is False
            and extra['training_eligible'] is False and extra['historical_source_overlap'] is False
            and extra['license']=='CC0-1.0' and extra['noise_condition']=='UNMEASURED'
            and extra['source_url'].startswith('https://commons.wikimedia.org/wiki/File:')
            and extra['source_ref']==extra['source_sha256'][:24]
            and re.fullmatch(r'Q[1-9][0-9]*',extra['source_group'])
            and re.fullmatch(r'Q[1-9][0-9]*',extra['source_record_id'])
            and extra['source_group']!=extra['source_record_id']
            and re.fullmatch(r'M[1-9][0-9]*',extra['source_media_id'])
            and re.fullmatch(r'[0-9a-f]{40}',extra['source_sha1'])
            and type(extra['source_revision']) is int and extra['source_revision']>0
            and all(DIGEST.fullmatch(extra[k]) for k in ('source_manifest_sha256','metadata_correction_sha256',
                  'source_checkpoint_sha256','source_design_sha256','model_sha256','source_pcm_sha256'))
            and type(extra['source_sample_count']) is int and extra['source_sample_count']>0
            and type(extra['sample_count']) is int and extra['sample_count']>0
            and type(match) is bool and ((match and type(conf) in (int,float) and math.isfinite(conf)
                  and 0<=conf<=1) or (not match and conf is None))
            and type(extra['interpreter_word_count']) is int and extra['interpreter_word_count']>=0
            and rate in (1.,1.5,2.,3.) and row['speed']==format(float(rate),'g')
            and row['stretch_kind']==('none' if rate==1. else 'atempo:1.5+2' if rate==3. else 'atempo')
            and extra['dependent_variant'] is (rate!=1.)
            and extra['independent_new_speaker'] is False
            and (rate!=1. or (extra['sample_count']==extra['source_sample_count']
                  and row['pcm_sha256']==extra['source_pcm_sha256'])))


def validate_whisper(row, extra):
    import math
    rate=row['rate_requested']
    recipe={1.:'',1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}
    identity=dict(source_sha=extra['source_sha256'],revision=extra['source_revision'],
                  hint=extra['label_hint_word'],rate=rate,pcm_sha=row['pcm_sha256'],
                  rank_sha=row['frames_sha256'],receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(identity,sort_keys=True,ensure_ascii=False,
                 separators=(',',':')).encode()).hexdigest()
    n=extra['sample_count'];total=extra['source_sample_count'];observed=row['rate_observed']
    return (not any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
            and extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and extra['label_hint_cp'] is None and re.fullmatch(r"[a-z]+(?:'[a-z]+)?",extra['label_hint_word'])
            and extra['role']=='PUBLIC_ADVISORY_ONLY' and extra['label_hint_provenance']=='SOURCE_CAPTION_HINT_UNVERIFIED'
            and extra['mode_hint']=='HUMAN_WHISPER_ISOLATED' and extra['mode_evidence']=='SOURCE_DESCRIPTION_NOT_CLASSIFIER'
            and extra['training_eligible'] is False and extra['standard'] is False
            and extra['source_held'] is False and extra['independent_new_speaker'] is False
            and extra['license']=='CC0-1.0' and extra['noise_condition']=='UNMEASURED'
            and extra['source_ref']==extra['source_sha256'][:24]
            and extra['source_url'].startswith('https://upload.wikimedia.org/wikipedia/commons/')
            and extra['source_group'].startswith('Commons:author:') and len(extra['source_group'])>15
            and type(extra['source_revision']) is int and extra['source_revision']>0
            and re.fullmatch(r'[0-9a-f]{40}',extra['source_sha1'])
            and all(DIGEST.fullmatch(extra[k]) for k in ('source_pcm_sha256','source_manifest_sha256'))
            and type(n) is int and type(total) is int and 0<n<=total and extra['sample_rate']==16000
            and rate in recipe and extra['recipe']==recipe[rate] and row['speed']==format(rate,'g')
            and row['stretch_kind']==('none' if rate==1. else 'atempo:1.5+2' if rate==3. else 'atempo')
            and extra['dependent_variant'] is (rate!=1.) and type(observed) in (float,int)
            and math.isfinite(observed) and abs(observed-total/n)<1e-9
            and (rate!=1. or (n==total and row['pcm_sha256']==extra['source_pcm_sha256'])))

def validate_whisper_utterance(row, extra):
    from whisper_preview_contract import SITES, validate_preview
    if extra.get("source_url") in SITES:
        return validate_preview(row)
    import math
    rate=row['rate_requested']
    recipe={1.:None,1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}
    ident=dict(source_sha=extra['source_sha256'],source_row=extra['source_row'],
               revision=extra['source_revision'],rate=rate,pcm_sha=row['pcm_sha256'],
               rank_sha=row['frames_sha256'],receipt_sha=extra['source_provenance_manifest_sha256'])
    digest=hashlib.sha256(json.dumps(ident,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()
    n=extra['sample_count'];total=extra['source_sample_count'];observed=row['rate_observed']
    return (not any(t in str(extra) for t in ('libfile_', '/workspace/', '/tmp/', 'origin_library_file'))
            and extra['candidate_sha256']==digest and row['origin_row']==int(digest[:15],16)
            and extra['label_hint_cp'] is None and extra['label_hint_word'] is None
            and extra['label_hint_provenance']=='UNALIGNED_NO_LEXICAL_LABEL'
            and extra['mode_evidence']=='SOURCE_DESCRIPTION_NOT_CLASSIFIER'
            and extra['source_scope']=='UTTERANCE_ONLY_UNALIGNED'
            and ((extra['source_url']=='https://huggingface.co/datasets/danielrosehill/ASR-Eval-Bench'
                  and extra['source_revision']=='3f37d946a6240b948c1861fc8766282bd2e98802'
                  and extra['role']=='ARCHIVE_ONLY_DEPENDENT_RATE_VARIANT'
                  and extra['mode_hint']=='ACTUAL_HUMAN_WHISPER_STYLE')
                 or (extra['source_url']=='https://huggingface.co/datasets/hey-lemon/streaming-dictation-asr'
                  and extra['source_revision']=='1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
                  and extra['role']=='HISTORICAL_ARCHIVE_ONLY'
                  and extra['mode_hint']=='SOURCE_LABELLED_HUMAN_WHISPER'
                  and extra['prior_source_population'] is True and extra['prior_original_exact_pin'] is False
                  and extra['source_group']=='Hey-Lemon author-team single consenting study speaker'
                  and extra['source_file'] in ('en-dictation-whisper/043-slack-whisper.wav',
                    'en-dictation-whisper/041-slack-whisper.wav','en-dictation-whisper/055-google-docs-whisper.wav',
                    'en-dictation-whisper/046-slack-whisper.wav')
                  and int(extra['source_file'].split('/')[1][:3])==extra['source_row']
                  and DIGEST.fullmatch(extra['source_metadata_sha256'])))
            and extra['license']=='CC BY 4.0' and extra['noise_condition']=='UNMEASURED'
            and extra['source_ref']==extra['source_sha256'][:24]
            and type(extra['source_row']) is int and extra['source_row']>=0
            and type(extra['prior_original_exact_pin']) is bool
            and all(DIGEST.fullmatch(extra[k]) for k in ('source_pcm_sha256','source_manifest_sha256','parent_rank_sha256'))
            and extra['training_eligible'] is False and extra['standard'] is False
            and extra['source_held'] is True and extra['independent_new_speaker'] is False
            and type(n) is int and type(total) is int and 0<n<=total and extra['sample_rate']==16000
            and rate in recipe and extra['recipe']==recipe[rate] and row['speed']==format(rate,'g')
            and row['stretch_kind']==('none' if rate==1. else 'atempo:1.5+2' if rate==3. else 'atempo')
            and extra['dependent_variant'] is (rate!=1.) and type(observed) in (float,int)
            and math.isfinite(observed) and abs(observed-total/n)<1e-9
            and (rate!=1. or (n==total and row['pcm_sha256']==extra['source_pcm_sha256']
                    and row['frames_sha256']==extra['parent_rank_sha256'])))

def validate_row(row):
    """Validate new candidate lane; do not reinterpret historic clean/noisy rows."""
    noise = row.get('noise')
    label = row.get('label', '')
    candidate = (noise == 'unknown' or row.get('origin') in (ORIGIN,TECH_ORIGIN,KO_WORD_ORIGIN,TECH_RATE3_ORIGIN,KO_ISOLATED_ORIGIN,WHISPER_ORIGIN,WHISPER_UTTERANCE_ORIGIN)
                 or isinstance(label, str) and label.startswith('human:'))
    if not candidate:
        if noise not in ('clean', 'noisy'):
            raise ValueError('unsupported noise value')
        return
    try:
        tags = json.loads(row['tags'])
        extra = json.loads(row['extra'])
        digest = extra['candidate_sha256']
        license_name = extra['license']
        source_url = urlsplit(extra['source_url'])
        valid = (
            noise == 'unknown'
            and (row['origin'],row['lang']) in ((ORIGIN,'ko'),(TECH_ORIGIN,'en-us'),(KO_WORD_ORIGIN,'ko'),(TECH_RATE3_ORIGIN,'en-us'),(KO_ISOLATED_ORIGIN,'ko'),(WHISPER_ORIGIN,'en-us'),(WHISPER_UTTERANCE_ORIGIN,'en-us'))
            and row['source'] == 'human-public'
            and row['mode'] == ('whisper' if row['origin'] in (WHISPER_ORIGIN,WHISPER_UTTERANCE_ORIGIN) else 'normal') and OPAQUE.fullmatch(label)
            and label == 'human:' + digest
            and row['codepoint'] is None and row['canonical_id'] is None
            and isinstance(tags, list) and all(isinstance(t, str) for t in tags)
            and len(tags) == 6
            and set(tags) == REQUIRED_TAGS | {'license:' + license_name}
            and license_name in LICENSE_URLS
            and extra['license_url'] == LICENSE_URLS[license_name]
            and (license_name != 'CC BY 4.0' or row['origin'] in (TECH_ORIGIN,KO_WORD_ORIGIN,TECH_RATE3_ORIGIN,WHISPER_UTTERANCE_ORIGIN))
            and source_url.scheme == 'https' and bool(source_url.hostname)
            and not (source_url.username or source_url.password or source_url.query or source_url.fragment)
            and DIGEST.fullmatch(extra['source_sha256'])
            and all(isinstance(extra[k], str) and extra[k].strip() for k in
                    ('attribution', 'modification', 'role', 'label_hint_provenance'))
            and extra['noise_condition'] in ('UNMEASURED', 'UNMEASURED_ANALOG_TAPE')
            and all(extra[k] is False for k in (
                'confirmed', 'auto_accept', 'lexical_join_eligible'))
            and type(extra['verified_hit_increment']) is int
            and extra['verified_hit_increment'] == 0
            and DIGEST.fullmatch(row['pcm_sha256'])
            and DIGEST.fullmatch(extra['source_provenance_manifest_sha256'])
            and re.fullmatch(r'[0-9a-f]{24}', extra['source_ref'])
        )
        if row['origin'] == TECH_ORIGIN:
            valid = valid and validate_technical(row,extra)
        if row['origin'] == KO_WORD_ORIGIN:
            valid = valid and validate_ko_word(row,extra)
        if row['origin'] == TECH_RATE3_ORIGIN:
            valid = valid and validate_technical_rate3(row,extra)
        if row['origin'] == KO_ISOLATED_ORIGIN:
            valid = valid and validate_ko_isolated(row,extra)
        if row['origin'] == WHISPER_ORIGIN:
            valid = valid and validate_whisper(row,extra)
        if row['origin'] == WHISPER_UTTERANCE_ORIGIN:
            valid = valid and validate_whisper_utterance(row,extra)
        if not valid:
            raise ValueError('unconfirmed human candidate contract')
        blob = row['frames_blob']
        count = row['code_count']
        if not (isinstance(blob, bytes) and type(count) is int and 0 < count <= 128
                and len(blob) == count * 2 and not any(blob[i] & 128 for i in range(1, len(blob), 2))
                and hashlib.sha256(blob).hexdigest() == row['frames_sha256']):
            raise ValueError('invalid packed codes')
        fields = ('lang', 'label', 'mode', 'noise', 'speed', 'stretch_kind',
                  'frames_sha256', 'origin', 'origin_row')
        if hashlib.sha256('\x1f'.join(str(row[k]) for k in fields).encode()).hexdigest() != row['sha256']:
            raise ValueError('invalid stable key')
    except (AssertionError, KeyError, TypeError, ValueError) as exc:
        raise ValueError('unconfirmed human candidate contract') from exc
