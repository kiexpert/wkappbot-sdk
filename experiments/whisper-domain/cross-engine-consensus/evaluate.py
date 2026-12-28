"""Reference-free cross-engine review-priority experiment; no automatic selection."""
import argparse,hashlib,importlib.util,importlib.metadata,json,math,tempfile,time,zipfile
from pathlib import Path
from collections import Counter
import numpy as np
BASE_SHA='55661112f0c6d5f53104426e98cfdb39736916faf3177f0a81f32fb1471d2c58'
VOSK_REPORT_SHA='9b65ca9c9c29f1055c869391e5c5c442d91b0632b8c5546d793eef33e3d31a11'
FIXTURE_SHA='60efe0bd0ca97ef38ec526e69ed7cdc8becefda4c1ffa92be81eeefecfb79cbe'
MODEL_SHA='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498'
MODEL_NAME='vosk-model-small-en-us-0.15'
VOSK_FILES={'__init__.py':'8f9d782518fd7d3b042212b981f70c67f6ce6694302b9cc574a24ab00bbb60eb','libvosk.so':'85c4654de3acdeb99abab86eeb2a6e603927d37089597c0fcc33d8638dc2ccaf','vosk_cffi.py':'6fbb17ce6c450296af4de0eb805ba48c6052e04137f4eebebefea465f21a3cc0'}
RULE={'distance_ge':.35,'short_long_ratio_lt':.67,'repeat_excess_ge':1,'one_empty':'priority','both_empty':'unresolved_no_text'}
EDIT_KEYS=('substitutions','deletions','insertions','word_edits','recognized_words')
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def fixtures_module():
    p=Path(__file__).resolve().parent.parent/'vad-review/evaluate.py'
    if sha(p)!=FIXTURE_SHA:raise ValueError('fixture module hash')
    spec=importlib.util.spec_from_file_location('approved_fixture_evaluate',p)
    m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m);return m
def distance(a,b):
    cost=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        row=[i]
        for j,y in enumerate(b,1):row.append(min(cost[j]+1,row[-1]+1,cost[j-1]+(x!=y)))
        cost=row
    return cost[-1]
def repeat5(x):
    return sum(max(0,n-1) for n in Counter(tuple(x[i:i+5]) for i in range(len(x)-4)).values())
def features(a,b):
    n,m=len(a),len(b);maximum=max(n,m)
    edits=distance(a,b);norm=edits/maximum if maximum else None;ratio=min(n,m)/maximum if maximum else None
    return {'base_output_words':n,'vosk_output_words':m,'transcript_edit_distance':edits,'normalized_disagreement':round(norm,6) if norm is not None else None,'short_long_ratio':round(ratio,6) if ratio is not None else None,'base_repeat5_excess':repeat5(a),'vosk_repeat5_excess':repeat5(b)}
def priority(f):
    a,b=f['base_output_words'],f['vosk_output_words']
    if a==b==0:return 'UNRESOLVED_NO_TEXT'
    if min(a,b)==0:return 'PRIORITY_REVIEW'
    if (f['transcript_edit_distance']/max(a,b)>=RULE['distance_ge'] or min(a,b)/max(a,b)<RULE['short_long_ratio_lt'] or max(f['base_repeat5_excess'],f['vosk_repeat5_excess'])>=RULE['repeat_excess_ge']):return 'PRIORITY_REVIEW'
    return 'ROUTINE_REVIEW'
def summarize(rows):
    out={}
    for source,kind in sorted({(r['source'],r['kind']) for r in rows}):
        a=[r for r in rows if (r['source'],r['kind'])==(source,kind)]
        stats={'clips':len(a),'reference_words':sum(r['reference_words'] for r in a),'by_review':{}}
        for state in ('PRIORITY_REVIEW','ROUTINE_REVIEW','UNRESOLVED_NO_TEXT'):
            q=[r for r in a if r['review_priority']==state]
            block={'clips':len(q),'coverage':round(len(q)/len(a),6),'reference_words':sum(r['reference_words'] for r in q)}
            for engine in ('base','vosk'):
                z={k:sum(r[engine][k] for r in q) for k in EDIT_KEYS}
                z['empty_clips']=sum(r[engine]['recognized_words']==0 for r in q)
                z['wer']=round(z['word_edits']/block['reference_words'],6) if block['reference_words'] else None
                block[engine]=z
            stats['by_review'][state]=block
        out[source+'/'+kind]=stats
    return out
def validate(row,expected):
    if set(row)!={'source','ordinal','kind','audio_sha256','reference_words','agreement','review_priority','base','vosk','matches_prior_error_counts'}:raise ValueError('row fields')
    if any(row[k]!=v for k,v in expected.items()):raise ValueError('row identity')
    f=row['agreement']
    if set(f)!={'base_output_words','vosk_output_words','transcript_edit_distance','normalized_disagreement','short_long_ratio','base_repeat5_excess','vosk_repeat5_excess'} or row['review_priority']!=priority(f):raise ValueError('rule schema')
    for key in ('base_output_words','vosk_output_words','transcript_edit_distance','base_repeat5_excess','vosk_repeat5_excess'):
        if type(f[key])!=int or f[key]<0:raise ValueError('agreement type')
    a,b=f['base_output_words'],f['vosk_output_words'];n=max(a,b)
    if not abs(a-b)<=f['transcript_edit_distance']<=n:raise ValueError('distance bounds')
    if f['normalized_disagreement']!=(round(f['transcript_edit_distance']/n,6) if n else None) or f['short_long_ratio']!=(round(min(a,b)/n,6) if n else None):raise ValueError('agreement arithmetic')
    for name in ('base','vosk'):
        q=row[name]
        allowed=set(EDIT_KEYS)|{'decode_s','segment_count'}
        if name=='base':allowed|={'avg_logprob_mean','no_speech_prob_max'}
        if set(q)!=allowed:raise ValueError('metric schema')
        for k in set(EDIT_KEYS)|{'segment_count'}:
            if type(q[k])!=int or q[k]<0:raise ValueError('metric type')
        if not math.isfinite(q['decode_s']) or q['decode_s']<0:raise ValueError('time')
        if q['word_edits']!=sum(q[k] for k in ('substitutions','deletions','insertions')) or q['recognized_words']!=row['reference_words']-q['deletions']+q['insertions'] or q['recognized_words']!=f[name+'_output_words']:raise ValueError('metric arithmetic')
        if name=='base':
            for k in ('avg_logprob_mean','no_speech_prob_max'):
                if q[k] is not None and not math.isfinite(q[k]):raise ValueError('score')
            if q['no_speech_prob_max'] is not None and not 0<=q['no_speech_prob_max']<=1:raise ValueError('probability')
    if set(row['matches_prior_error_counts'])!={'base','vosk'} or not all(type(v)==bool for v in row['matches_prior_error_counts'].values()):raise ValueError('prior parity')
def run(root,inventory,base_model,vosk_archive,base_report,vosk_report,checkpoint):
    fixture=fixtures_module()
    if sha(base_report)!=BASE_SHA or sha(vosk_report)!=VOSK_REPORT_SHA or sha(vosk_archive)!=MODEL_SHA:raise ValueError('asset/report hash')
    for k,v in fixture.MODEL_FILES.items():
        if sha(base_model/k)!=v:raise ValueError('base model hash')
    spec=importlib.util.find_spec('vosk')
    if spec is None or importlib.metadata.version('vosk')!='0.3.45':raise ValueError('vosk version')
    package=Path(spec.origin).parent
    if any(sha(package/k)!=v for k,v in VOSK_FILES.items()):raise ValueError('vosk runtime hash')
    import vosk,faster_whisper,ctranslate2
    from faster_whisper import WhisperModel
    if faster_whisper.__version__!='1.2.1' or ctranslate2.__version__!='4.9.5':raise ValueError('base runtime')
    vosk.SetLogLevel(-1)
    inputs=list(fixture.fixtures(root,inventory))
    base={(r['source'],r['ordinal']):r for r in json.loads(base_report.read_text())['rows']}
    rival={(r['source'],r['ordinal']):r for r in json.loads(vosk_report.read_text())['rows']}
    if len(inputs)!=24 or len(base)!=24 or len(rival)!=24:raise ValueError('inventory')
    contract={'code_sha256':sha(Path(__file__)),'fixture_module_sha256':FIXTURE_SHA,'base_report_sha256':BASE_SHA,'vosk_report_sha256':VOSK_REPORT_SHA,'vosk_archive_sha256':MODEL_SHA,'base_model_sha256':fixture.MODEL_FILES,'vosk_files_sha256':VOSK_FILES,'rule':RULE,'fixtures':[[x[0],x[1],x[2],x[4],len(x[5])] for x in inputs]}
    rows=[]
    if checkpoint.exists():
        stored=json.loads(checkpoint.read_text())
        if stored['contract']!=contract or not isinstance(stored['rows'],list) or len(stored['rows'])>len(inputs):raise ValueError('checkpoint contract')
        rows=stored['rows']
    bm=WhisperModel(str(base_model),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    with tempfile.TemporaryDirectory(prefix='consensus-vosk-') as td:
        with zipfile.ZipFile(vosk_archive) as z:
            if any(not p.filename.startswith(MODEL_NAME+'/') or '..' in Path(p.filename).parts for p in z.infolist()):raise ValueError('archive')
            z.extractall(td)
        vm=vosk.Model(str(Path(td)/MODEL_NAME))
        for i,(source,ordinal,kind,path,digest,ref) in enumerate(inputs):
            k=(source,ordinal);b=base[k];v=rival[k]
            expected={'source':source,'ordinal':ordinal,'kind':kind,'audio_sha256':digest,'reference_words':len(ref)}
            if any(b[x]!=value or v[x]!=value for x,value in expected.items()):raise ValueError('prior row mismatch')
            x=fixture.pcm(path,digest)
            if i<len(rows):validate(rows[i],expected);continue
            t=time.monotonic();seq,_=bm.transcribe(x,language='en',beam_size=5,temperature=0,vad_filter=False,condition_on_previous_text=False,repetition_penalty=1.0,no_repeat_ngram_size=0)
            base_segments=list(seq);a=fixture.words(' '.join(s.text for s in base_segments));base_s=time.monotonic()-t
            conf={'avg_logprob_mean':round(float(np.mean([s.avg_logprob for s in base_segments])),6) if base_segments else None,'no_speech_prob_max':round(max(s.no_speech_prob for s in base_segments),6) if base_segments else None}
            data=(x*32768).astype('<i2').tobytes();t=time.monotonic();rec=vosk.KaldiRecognizer(vm,16000);fragments=[]
            for offset in range(0,len(data),8000):
                if rec.AcceptWaveform(data[offset:offset+8000]):
                    s=json.loads(rec.Result())['text']
                    if s:fragments.append(s)
            s=json.loads(rec.FinalResult())['text']
            if s:fragments.append(s)
            c=fixture.words(' '.join(fragments));vosk_s=time.monotonic()-t
            f=features(a,c);state=priority(f) # Reference-free. Labels below are post-hoc only.
            base_ed=fixture.error_counts(ref,a);vosk_ed=fixture.error_counts(ref,c)
            row={**expected,'agreement':f,'review_priority':state,'base':{**base_ed,**conf,'segment_count':len(base_segments),'decode_s':round(base_s,4)},'vosk':{**vosk_ed,'segment_count':len(fragments),'decode_s':round(vosk_s,4)},'matches_prior_error_counts':{'base':base_ed=={k:b['raw'][k] for k in EDIT_KEYS},'vosk':vosk_ed=={k:v['vosk'][k] for k in EDIT_KEYS}}}
            validate(row,expected);rows.append(row)
            tmp=checkpoint.with_suffix(checkpoint.suffix+'.tmp');tmp.write_text(json.dumps({'contract':contract,'rows':rows},allow_nan=False)+'\n');tmp.replace(checkpoint)
            print(source,ordinal,kind,state,f['normalized_disagreement'],'prior parity',row['matches_prior_error_counts'],flush=True)
    return {'scope':'Actual 24 previously used public English clips, both engines rerun on same input. Runtime priority only depends on observed output disagreement, length and repeated word-5gram count, fixed before this rerun; reference used only post-hoc. No tuning or independent validation; source groups reported separately, each has one public speaker. Shared input means engine errors are not independent. Agreement is not correctness. Matching prior edit counts does not prove identical transcripts. Base segment-score mean/max is observable only for emitted segments; Vosk word confidence not requested to preserve exact prior config. No automatic routing/acceptance/deletion or Korean/Fold5/product superiority. No audio/transcript persisted.','contract':contract,'rows':rows,'summary':summarize(rows),'automatic_acceptance':False}
if __name__=='__main__':
    p=argparse.ArgumentParser()
    for k in ('root','inventory','base-model','vosk-archive','base-report','vosk-report','checkpoint','output'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args();r=run(a.root,a.inventory,a.base_model,a.vosk_archive,a.base_report,a.vosk_report,a.checkpoint);a.output.write_text(json.dumps(r,indent=2,allow_nan=False)+'\n')
