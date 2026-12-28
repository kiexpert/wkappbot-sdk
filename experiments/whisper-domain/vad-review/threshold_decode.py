"""Post-retention exploratory two fixed VAD candidates, not a production gate."""
import argparse, json, time
from pathlib import Path
from dataclasses import replace
import numpy as np
from evaluate import fixtures, pcm, sha, MODEL_FILES, VAD_SHA, VAD_SETTINGS, error_counts, words
from threshold_probe import THRESHOLDS

CANDIDATES=(0.05,0.10)

def summarize(rows):
    result={}
    for source,kind in sorted({(r['source'],r['kind']) for r in rows}):
        rs=[r for r in rows if (r['source'],r['kind'])==(source,kind)]
        n=sum(r['reference_words'] for r in rs)
        result[source+'/'+kind]={'clips':len(rs),'reference_words':n,'conditions':{}}
        for label in ['raw','stock']+[str(t) for t in CANDIDATES]:
            data=[r['conditions'][label] for r in rs]
            agg={k:sum(v[k] for v in data) for k in ('substitutions','deletions','insertions','word_edits','recognized_words')}
            agg['nonempty']=sum(v['recognized_words']>0 for v in data)
            agg['wer']=round(agg['word_edits']/n,6) if n else None
            result[source+'/'+kind]['conditions'][label]=agg
    return result

def run(root,inventory,model_dir,base_report,threshold_report,checkpoint):
    import faster_whisper,ctranslate2,onnxruntime
    from faster_whisper import WhisperModel
    from faster_whisper.vad import VadOptions
    from faster_whisper.utils import get_assets_path
    if [faster_whisper.__version__,ctranslate2.__version__,onnxruntime.__version__]!=['1.2.1','4.9.5','1.32.0']:raise ValueError('backend')
    if sha(Path(get_assets_path())/'silero_vad_v6.onnx')!=VAD_SHA:raise ValueError('VAD asset')
    for k,v in MODEL_FILES.items():
        if sha(model_dir/k)!=v:raise ValueError('model asset')
    if sha(base_report)!='55661112f0c6d5f53104426e98cfdb39736916faf3177f0a81f32fb1471d2c58':raise ValueError('base report provenance')
    if sha(threshold_report)!='6b19a4733228d7b3a9a06da269202860edfe8a1a440653b92e9a43bc3f862ccf':raise ValueError('retention report provenance')
    baseline={(r['source'],r['ordinal']):r for r in json.loads(base_report.read_text())['rows']}
    retention={(r['source'],r['ordinal']):r for r in json.loads(threshold_report.read_text())['rows']}
    model=WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    rows=[]
    for source,ordinal,kind,path,digest,ref in fixtures(root,inventory):
        key=(source,ordinal);b=baseline[key];r=retention[key]
        if b['audio_sha256']!=digest or r['audio_sha256']!=digest or b['reference_words']!=len(ref):raise ValueError('fixture inconsistency')
        x=pcm(path,digest)
        row={'source':source,'ordinal':ordinal,'kind':kind,'audio_sha256':digest,'reference_words':len(ref),'conditions':{}}
        for label,prior in [('raw','raw'),('stock','vad')]:
            row['conditions'][label]={k:b[prior][k] for k in ('substitutions','deletions','insertions','word_edits','recognized_words')}
        for threshold in CANDIDATES:
            t=time.monotonic()
            seg,info=model.transcribe(x,language='en',beam_size=5,temperature=0,vad_filter=True,vad_parameters=replace(VadOptions(),threshold=threshold),condition_on_previous_text=False,repetition_penalty=1.0,no_repeat_ngram_size=0)
            hyp=words(' '.join(s.text for s in seg));elapsed=time.monotonic()-t
            if abs(info.duration_after_vad*16000-r['thresholds'][str(threshold)]['kept_samples'])>1:raise ValueError('threshold duration mismatch')
            row['conditions'][str(threshold)]={**error_counts(ref,hyp),'host_s':round(elapsed,4)}
        rows.append(row);temporary=checkpoint.with_suffix('.tmp')
        temporary.write_text(json.dumps(rows,allow_nan=False)+'\n');temporary.replace(checkpoint)
        print(source,ordinal,kind,[(k,v['word_edits']) for k,v in row['conditions'].items()],flush=True)
    return {'scope':'Post-retention exploratory 0.05/0.10 candidate ASR comparison on same 24 public clips. Raw and stock .5 counts carried verbatim from pinned prior actual report, not rerun. No independent holdout or operational threshold selected.',
      'base_report_sha256':sha(base_report),'threshold_report_sha256':sha(threshold_report),'engine':faster_whisper.__version__,'ctranslate2':ctranslate2.__version__,'onnxruntime':onnxruntime.__version__,'model_files':MODEL_FILES,'vad_sha256':VAD_SHA,'stock_settings':VAD_SETTINGS,'candidate_thresholds':CANDIDATES,'rows':rows,'summary':summarize(rows),'automatic_gate':False}

if __name__=='__main__':
    p=argparse.ArgumentParser()
    for name in ('root','inventory','model','base-report','threshold-report','checkpoint','output'):p.add_argument('--'+name,type=Path,required=True)
    a=p.parse_args();r=run(a.root,a.inventory,a.model,a.base_report,a.threshold_report,a.checkpoint);a.output.write_text(json.dumps(r,indent=2,allow_nan=False)+'\n')
