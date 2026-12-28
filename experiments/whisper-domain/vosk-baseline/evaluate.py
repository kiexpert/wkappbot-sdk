"""Independent official Vosk offline English baseline; no production routing or identity."""
import argparse,hashlib,importlib.util,importlib.metadata,json,math,tempfile,time,zipfile
from pathlib import Path
import numpy as np
BASE_SHA='55661112f0c6d5f53104426e98cfdb39736916faf3177f0a81f32fb1471d2c58'
FIXTURE_MODULE_SHA='60efe0bd0ca97ef38ec526e69ed7cdc8becefda4c1ffa92be81eeefecfb79cbe'
MODEL_SHA='30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498'
MODEL_NAME='vosk-model-small-en-us-0.15'
VOSK_FILES={'__init__.py':'8f9d782518fd7d3b042212b981f70c67f6ce6694302b9cc574a24ab00bbb60eb','libvosk.so':'85c4654de3acdeb99abab86eeb2a6e603927d37089597c0fcc33d8638dc2ccaf','vosk_cffi.py':'6fbb17ce6c450296af4de0eb805ba48c6052e04137f4eebebefea465f21a3cc0'}
BASE_MODEL_BYTES=147769510 # exact sum config/model/tokenizer/vocabulary sizes from prior pinned bundle
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def fixture_module():
    source=Path(__file__).resolve().parent.parent/'vad-review/evaluate.py'
    if sha(source)!=FIXTURE_MODULE_SHA:raise ValueError('fixture module mismatch')
    spec=importlib.util.spec_from_file_location('reviewed_fixture_evaluate',source)
    mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod);return mod
def summarize(rows):
    result={}
    for source,kind in sorted({(r['source'],r['kind']) for r in rows}):
        selected=[r for r in rows if (r['source'],r['kind'])==(source,kind)];n=sum(r['reference_words'] for r in selected);sec=sum(r['audio_seconds'] for r in selected)
        stats={'clips':len(selected),'reference_words':n,'audio_seconds':round(sec,4)}
        for engine in ('base_raw','vosk'):
            values=[r[engine] for r in selected]
            agg={k:sum(v[k] for v in values) for k in ('substitutions','deletions','insertions','word_edits','recognized_words')}
            elapsed=sum(v['decode_s'] for v in values)
            agg.update(nonempty_clips=sum(v['recognized_words']>0 for v in values),empty_clips=sum(v['recognized_words']==0 for v in values),decode_s=round(elapsed,4),rtf=round(elapsed/sec,6) if sec else None,wer=round(agg['word_edits']/n,6) if n else None)
            stats[engine]=agg
        # Relative error ratio only in same reference cohort, denominator must be positive.
        raw=stats['base_raw']['word_edits'];rival=stats['vosk']['word_edits']
        stats['vosk_to_base_word_error_ratio']=round(rival/raw,6) if n and raw>0 else None
        result[source+'/'+kind]=stats
    return result
def valid(row,expected):
    if set(row)!={'source','ordinal','kind','audio_sha256','reference_words','audio_seconds','base_raw','vosk'}:raise ValueError('row fields')
    if any(row[k]!=v for k,v in expected.items()):raise ValueError('row mismatch')
    for k in ('base_raw','vosk'):
        r=row[k]
        fields={'substitutions','deletions','insertions','word_edits','recognized_words','decode_s'}
        if k=='vosk':fields|={'final_segments'}
        if set(r)!=fields:raise ValueError('metric fields')
        for f in fields-{'decode_s'}:
            if type(r[f])!=int or r[f]<0:raise ValueError('metric type')
        if type(r['decode_s']) not in (float,int) or not math.isfinite(r['decode_s']) or r['decode_s']<0:raise ValueError('time')
        if r['word_edits']!=sum(r[x] for x in ('substitutions','deletions','insertions')) or r['recognized_words']!=row['reference_words']-r['deletions']+r['insertions']:raise ValueError('metric arithmetic')
def run(root,inventory,archive,base_report,checkpoint):
    fixture=fixture_module()
    if sha(base_report)!=BASE_SHA or sha(archive)!=MODEL_SHA:raise ValueError('base/official model archive hash')
    spec=importlib.util.find_spec('vosk')
    if spec is None or importlib.metadata.version('vosk')!='0.3.45':raise ValueError('Vosk runtime')
    package=Path(spec.origin).parent
    if any(sha(package/k)!=v for k,v in VOSK_FILES.items()):raise ValueError('Vosk runtime bytes')
    import vosk
    vosk.SetLogLevel(-1)
    base=json.loads(base_report.read_text());inputs=list(fixture.fixtures(root,inventory));baseline={(r['source'],r['ordinal']):r for r in base['rows']}
    if len(inputs)!=24 or len(baseline)!=24:raise ValueError('fixture count')
    contract={'code_sha256':sha(Path(__file__)),'fixture_module_sha256':FIXTURE_MODULE_SHA,'base_report_sha256':BASE_SHA,'archive_sha256':MODEL_SHA,'vosk_files':VOSK_FILES,'fixture_inventory':[[x[0],x[1],x[2],x[4],len(x[5])] for x in inputs],'chunk_samples':4000}
    rows=[]
    if checkpoint.exists():
        stored=json.loads(checkpoint.read_text())
        if stored['contract']!=contract:raise ValueError('checkpoint contract')
        rows=stored['rows']
        if not isinstance(rows,list) or len(rows)>len(inputs):raise ValueError('checkpoint count')
    with tempfile.TemporaryDirectory(prefix='vosk-model-') as td:
        # Archive exact approved hash; never accept alternative files or model.
        with zipfile.ZipFile(archive) as z:
            if any(not p.filename.startswith(MODEL_NAME+'/') or '..' in Path(p.filename).parts for p in z.infolist()):raise ValueError('archive path')
            expanded_bytes=sum(p.file_size for p in z.infolist());z.extractall(td)
        t=time.monotonic();model=vosk.Model(str(Path(td)/MODEL_NAME));load_s=time.monotonic()-t
        for pos,(source,ordinal,kind,path,digest,ref) in enumerate(inputs):
            b=baseline[(source,ordinal)]
            if b['audio_sha256']!=digest or b['reference_words']!=len(ref) or b['kind']!=kind:raise ValueError('base fixture mismatch')
            x=fixture.pcm(path,digest)
            expected={'source':source,'ordinal':ordinal,'kind':kind,'audio_sha256':digest,'reference_words':len(ref),'audio_seconds':round(len(x)/16000,4),'base_raw':{k:b['raw'][k] for k in ('substitutions','deletions','insertions','word_edits','recognized_words','decode_s')}}
            if pos<len(rows):valid(rows[pos],expected);continue
            data=(x*32768).astype('<i2').tobytes()
            t=time.monotonic();rec=vosk.KaldiRecognizer(model,16000)
            fragments=[]
            for offset in range(0,len(data),8000):
                if rec.AcceptWaveform(data[offset:offset+8000]):
                    text=json.loads(rec.Result())['text']
                    if text:fragments.append(text)
            text=json.loads(rec.FinalResult())['text']
            if text:fragments.append(text)
            elapsed=time.monotonic()-t
            h=fixture.words(' '.join(fragments))
            row={**expected,'vosk':{**fixture.error_counts(ref,h),'decode_s':round(elapsed,4),'final_segments':len(fragments)}}
            valid(row,expected);rows.append(row)
            tmp=checkpoint.with_suffix(checkpoint.suffix+'.tmp');tmp.write_text(json.dumps({'contract':contract,'rows':rows},allow_nan=False)+'\n');tmp.replace(checkpoint)
            print(source,ordinal,kind,'base/vosk errors',row['base_raw']['word_edits'],row['vosk']['word_edits'],'vosk seconds',round(elapsed,3),flush=True)
        del model
    return {'scope':'Actual 24 existing English public fixtures, same normalization and unit edit distance as #1253. Vosk offline CPU, 250ms input chunks submitted without wall-clock pacing; base.en raw from actual prior host run, not rerun. Host times are not controlled same-session comparison or Fold5 latency. Source cohorts each one public speaker, generated controls not independent field noise; reused exploratory data, no Korean or product superiority claim. No speech generation, automatic routing, transcript, user data, speaker recognition or identification. All results review-only.',
        'contract':contract,'licenses':{'vosk_api':'Apache-2.0 official source COPYING','vosk_model':'Apache-2.0 official model list','hey_lemon':'CC BY4.0','daniel':'MIT'},'vosk_version':'0.3.45','archive_bytes':archive.stat().st_size,'expanded_model_bytes':expanded_bytes,'base_model_file_bytes':BASE_MODEL_BYTES,'vosk_model_load_s':round(load_s,4),'rows':rows,'summary':summarize(rows),'automatic_acceptance':False}
if __name__=='__main__':
    p=argparse.ArgumentParser()
    for k in ('root','inventory','archive','base-report','checkpoint','output'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args();r=run(a.root,a.inventory,a.archive,a.base_report,a.checkpoint);a.output.write_text(json.dumps(r,indent=2,allow_nan=False)+'\n')
