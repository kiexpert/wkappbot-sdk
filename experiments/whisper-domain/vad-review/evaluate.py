"""Fixed real ASR VAD review experiment, no operational suppression."""
import argparse,csv,hashlib,json,re,time,wave
from pathlib import Path
import numpy as np

DANIEL_REV='8661332b248e58ac6c1e21e8e3e7da190a9692e2'
DANIEL_REFS='134868efa651e67549a3e073c879594808b43ee3'
MODEL_REV='3d3d5dee26484f91867d81cb899cfcf72b96be6c'
MODEL_FILES={'config.json':'f3bc3821e9fc76a27bae538e11ae5b677dcdd352b4600429ce7951d398569aeb','model.bin':'2a166925539a16005f14ff328359f9b9adb9dc4fb631bb3b227526862e93e2ef','tokenizer.json':'929c5252409436dce1b38a75d1abbcb5e132d170d8e324e4e04ed915fa2d22df','vocabulary.txt':'ff77588746d3a2595d32ab5b69ffd7b95ce2441ac57533cb66fc3eb575a115cf'}
DANIEL_REF_HASHES={'technology':'f5475b18b26325c986cab0c48d38a458a4a2d760bfd3125878b96d2f668ef7e1','nature':'b239cd68c118ca31d6ec319329cb0fec2e864a47c17bd65c53c4da77d2f643e6'}
DANIEL_FIXTURES=[
 ('c914','technology','whisper','normal','a72fe7124494213000cbadc565256c4aa60ec23344691b9200174b1e1fdc01cd'),
 ('ce51','technology','whisper','far','4a2b9a782515e562de4f7b59be83a62ad216b89d86ba7e4b9573cd36728bdb47'),
 ('7acb','nature','whisper','normal','d8c6041ca728c6e6a48b407d69af10f652b39b81bd7e35324a8550faf2ae1b81'),
 ('67bb','nature','normal','normal','e1136ca55f9c8aac2b701c944e162dc67ba78efb723048c3119c700ff2b66c27'),
 ('8769','nature','normal','normal','c149bafb81f7b948e40d3e1b0001b1ec25efcbc6a3d059f6aa6a54eb9820a26f')]
HEY_REV='1aa347ee84acd5f8c83e8d0e23532c2e170062b6'
META_SHA='0412d8c57f46e834c3ab83895a9c26c101e1fb2ec51cb9ce426b7cc1d2672488'
INVENTORY_SHA='055afc16794cca2bcb1bec38a102eafbe3ba3740fc9fad4f456d2e4c3f8138f2'
VAD_SHA='4cbf549b8326f60f80f2536d9eefeb450a9abe83365a098031c89719f1be17d2'
VAD_SETTINGS={'threshold':.5,'neg_threshold':None,'min_speech_duration_ms':0,'max_speech_duration_s':'infinity','min_silence_duration_ms':2000,'speech_pad_ms':400}
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def words(s):return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?",s.lower().replace('’',"'"))
def error_counts(ref,hyp):
    n,m=len(ref),len(hyp);dp=np.zeros((n+1,m+1),dtype=int)
    dp[0,:]=range(m+1);dp[:,0]=range(n+1)
    for i in range(1,n+1):
        for j in range(1,m+1):
            dp[i,j]=min(dp[i-1,j-1]+(ref[i-1]!=hyp[j-1]),dp[i-1,j]+1,dp[i,j-1]+1)
    i,j=n,m;s=d=ins=0
    while i or j:
        if i and j and dp[i,j]==dp[i-1,j-1]+(ref[i-1]!=hyp[j-1]):s+=ref[i-1]!=hyp[j-1];i-=1;j-=1
        elif i and dp[i,j]==dp[i-1,j]+1:d+=1;i-=1
        else:ins+=1;j-=1
    assert m==n-d+ins
    return dict(substitutions=s,deletions=d,insertions=ins,word_edits=s+d+ins,recognized_words=m)
def pcm(path,digest):
    if sha(path)!=digest:raise ValueError('audio hash')
    with wave.open(str(path),'rb') as w:
        if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('unexpected audio format')
        return np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype('float32')/32768
def fixtures(root,inventory,include_daniel=True):
    if sha(inventory)!=INVENTORY_SHA or sha(root/'metadata.csv')!=META_SHA:raise ValueError('fixture inventory/metadata mismatch')
    with (root/'metadata.csv').open() as f:metadata={r['file_name']:r for r in csv.DictReader(f)}
    for row in json.loads(inventory.read_text()):
        m=metadata[row['path']]
        if m['set']!=row['set'] or m['condition'] not in ('quiet','whispered','no speech'):raise ValueError('scope')
        kind={'en-dictation-whisper':'whisper','en-dictation':'normal','nonspeech':'nonspeech'}[row['set']]
        yield 'hey-lemon',row['ordinal'],kind,root/row['path'],row['sha256'],words(m['script']) if kind!='nonspeech' else []
    if include_daniel:
        root=root/'daniel';refs={}
        for group,digest in DANIEL_REF_HASHES.items():
            p=root/('sample_01_technology.txt' if group=='technology' else 'sample_02_nature.txt')
            if sha(p)!=digest:raise ValueError('reference hash')
            refs[group]=words(p.read_text())
        for i,(identifier,group,style,_,digest) in enumerate(DANIEL_FIXTURES,1):
            yield 'daniel',i,style,root/(identifier+'.wav'),digest,refs[group]
def summary(rows):
    result={}
    for source,kind in sorted({(r['source'],r['kind']) for r in rows}):
        selected=[r for r in rows if (r['source'],r['kind'])==(source,kind)]
        out={'clips':len(selected),'reference_words':sum(r['reference_words'] for r in selected),'vad_empty_clips':sum(r['vad_window_count']==0 for r in selected),'vad_retained_seconds':round(sum(r['vad_retained_seconds'] for r in selected),4),'total_seconds':round(sum(r['audio_seconds'] for r in selected),4)}
        for mode in ('raw','vad'):
            v=[r[mode] for r in selected];m={k:sum(x[k] for x in v) for k in ('substitutions','deletions','insertions','word_edits','recognized_words')}
            m.update(nonempty_clips=sum(x['recognized_words']>0 for x in v),segment_count=sum(x['segment_count'] for x in v),decode_s=round(sum(x['decode_s'] for x in v),4),wer=round(m['word_edits']/out['reference_words'],6) if out['reference_words'] else None)
            out[mode]=m
        result[source+'/'+kind]=out
    return result
def validate_row(row):
    """Reject malformed local checkpoint records rather than publish unknown fields."""
    if type(row) is not dict or set(row)!={'source','ordinal','kind','audio_sha256','reference_words','audio_seconds','vad_window_count','vad_retained_seconds','vad_probe_s','raw','vad'}:
        raise ValueError('invalid aggregate row fields')
    def count(n):
        return type(n) is int and n>=0
    def number(n):
        return type(n) in (int,float) and np.isfinite(n)
    if row['source'] not in ('hey-lemon','daniel') or row['kind'] not in ('whisper','normal','nonspeech') or not isinstance(row['audio_sha256'],str) or not re.fullmatch(r'[0-9a-f]{64}',row['audio_sha256']):
        raise ValueError('invalid aggregate source')
    if not all(count(row[k]) for k in ('ordinal','reference_words','vad_window_count')) or row['ordinal']==0:
        raise ValueError('invalid aggregate counts')
    if not all(number(row[k]) and row[k]>=0 for k in ('audio_seconds','vad_retained_seconds','vad_probe_s')) or row['vad_retained_seconds']>row['audio_seconds']:
        raise ValueError('invalid aggregate duration')
    for mode in ('raw','vad'):
        q=row[mode]
        if type(q) is not dict or set(q)!={'substitutions','deletions','insertions','word_edits','recognized_words','segment_count','emitted_segment_scores','decode_s'}:
            raise ValueError('invalid mode fields')
        if not all(count(q[k]) for k in ('substitutions','deletions','insertions','word_edits','recognized_words','segment_count')):
            raise ValueError('invalid mode count')
        if q['substitutions']+q['deletions']>row['reference_words'] or q['recognized_words']!=row['reference_words']-q['deletions']+q['insertions'] or q['word_edits']!=q['substitutions']+q['deletions']+q['insertions']:
            raise ValueError('inconsistent mode edits')
        if not number(q['decode_s']) or q['decode_s']<0 or type(q['emitted_segment_scores']) is not list or len(q['emitted_segment_scores'])!=q['segment_count']:
            raise ValueError('invalid mode segment metadata')
        for scores in q['emitted_segment_scores']:
            if type(scores) is not dict or set(scores)!={'avg_logprob','no_speech_prob'} or not all(number(v) for v in scores.values()) or not 0<=scores['no_speech_prob']<=1:
                raise ValueError('invalid segment scores')
def run(root,inventory,model_dir,include_daniel=True,checkpoint=None):
    import faster_whisper,ctranslate2,onnxruntime
    from faster_whisper import WhisperModel
    from faster_whisper.vad import VadOptions,get_speech_timestamps
    from faster_whisper.utils import get_assets_path
    if faster_whisper.__version__!='1.2.1' or ctranslate2.__version__!='4.9.5':raise ValueError('backend')
    if sha(Path(get_assets_path())/'silero_vad_v6.onnx')!=VAD_SHA:raise ValueError('VAD model mismatch')
    for name,digest in MODEL_FILES.items():
        if sha(model_dir/name)!=digest:raise ValueError('model file hash')
    options=VadOptions()
    for key,value in VAD_SETTINGS.items():
        v=getattr(options,key);a='infinity' if key=='max_speech_duration_s' and np.isinf(v) else v
        if a!=value:raise ValueError('unexpected VAD default')
    model=WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    inputs=list(fixtures(root,inventory,include_daniel))
    contract={'source_code_sha256':sha(Path(__file__)), 'model':MODEL_FILES,
              'vad':VAD_SHA, 'settings':VAD_SETTINGS,
              'fixtures':[[source,ordinal,kind,digest,len(ref)] for source,ordinal,kind,path,digest,ref in inputs],
              'runtime':[faster_whisper.__version__,ctranslate2.__version__,onnxruntime.__version__]}
    rows=[]
    if checkpoint is not None and checkpoint.exists():
        saved=json.loads(checkpoint.read_text())
        if saved['contract']!=contract or not isinstance(saved['rows'],list) or len(saved['rows'])>len(inputs):
            raise ValueError('checkpoint contract mismatch')
        rows=saved['rows']
        for row,(source,ordinal,kind,path,digest,ref) in zip(rows,inputs):
            validate_row(row)
            if [row['source'],row['ordinal'],row['kind'],row['audio_sha256'],row['reference_words']]!=[source,ordinal,kind,digest,len(ref)]:
                raise ValueError('checkpoint row mismatch')
            if sha(path)!=digest:raise ValueError('resumed audio hash mismatch')
    for source,ordinal,kind,path,digest,ref in inputs[len(rows):]:
        x=pcm(path,digest);t=time.monotonic();chunks=get_speech_timestamps(x,options);vad_probe_s=time.monotonic()-t
        kept=sum(c['end']-c['start'] for c in chunks)/16000
        row={'source':source,'ordinal':ordinal,'kind':kind,'audio_sha256':digest,'reference_words':len(ref),'audio_seconds':round(len(x)/16000,4),'vad_window_count':len(chunks),'vad_retained_seconds':round(kept,4),'vad_probe_s':round(vad_probe_s,4)}
        for mode in ('raw','vad'):
            t=time.monotonic()
            seg,info=model.transcribe(x,language='en',beam_size=5,temperature=0,vad_filter=mode=='vad',condition_on_previous_text=False,repetition_penalty=1.0,no_repeat_ngram_size=0)
            ss=list(seg);hyp=words(' '.join(s.text for s in ss))
            elapsed=time.monotonic()-t
            if mode=='vad' and abs(info.duration_after_vad-kept)>1/16000:raise ValueError('VAD retained-duration mismatch')
            # Segment-level diagnostics for emitted segments only. No-speech discarded windows aren't observable here.
            scores=[{'avg_logprob':round(float(s.avg_logprob),6),'no_speech_prob':round(float(s.no_speech_prob),6)} for s in ss]
            row[mode]={**error_counts(ref,hyp),'segment_count':len(ss),'emitted_segment_scores':scores,'decode_s':round(elapsed,4)}
        validate_row(row)
        rows.append(row)
        if checkpoint is not None:
            temporary=checkpoint.with_suffix(checkpoint.suffix+'.tmp')
            temporary.write_text(json.dumps({'contract':contract,'rows':rows},indent=2,allow_nan=False)+'\n')
            temporary.replace(checkpoint)
        print(source,ordinal,kind,'vad',len(chunks),round(kept,2),'raw/vad edits',row['raw']['word_edits'],row['vad']['word_edits'],'recognized',row['raw']['recognized_words'],row['vad']['recognized_words'],flush=True)
    return {'method':'Fixed raw versus actual stock faster-whisper Silero VAD threshold0.5; same exact existing public clips, no calibration or post-tuning. Default decoder no-speech rule unchanged in both. VAD windows and kept duration are model predictions (not annotated speech boundaries). Segment diagnostics only for emitted ASR segments; dropped decoder segment probabilities are not exposed. No automatic suppression. Existing author-generated nonspeech controls are not independent field noise. Actual English speech two public sources, each one speaker; same-source scripts are not independent verbatim adjudication. No Korean/Fold5/generalization claim, audio/text never persisted.','hey_lemon_revision':HEY_REV,'hey_lemon_license':'CC BY4.0','hey_lemon_metadata_sha256':META_SHA,'hey_lemon_inventory_sha256':INVENTORY_SHA,'daniel_revision':DANIEL_REV,'daniel_license':'MIT','daniel_reference_revision':DANIEL_REFS,'daniel_reference_sha256':DANIEL_REF_HASHES,'model_revision':MODEL_REV,'model_sha256':MODEL_FILES,'vad_model_sha256':VAD_SHA,'vad_settings':VAD_SETTINGS,'engine':faster_whisper.__version__,'ctranslate2':ctranslate2.__version__,'onnxruntime':onnxruntime.__version__,'rows':rows,'summary':summary(rows),'accepted':0}
if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--root',type=Path,required=True);p.add_argument('--inventory',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--hey-only',action='store_true');p.add_argument('--checkpoint',type=Path)
    a=p.parse_args();r=run(a.root,a.inventory,a.model,not a.hey_only,a.checkpoint);a.output.write_text(json.dumps(r,indent=2,allow_nan=False)+'\n')
