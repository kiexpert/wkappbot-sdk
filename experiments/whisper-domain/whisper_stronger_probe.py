"""English-only stronger model comparison; fixed alternatives, no held-out selection."""
import argparse,csv,hashlib,json,subprocess,time,wave
from pathlib import Path
import numpy as np
from whisper_asr_probe import words,edit


def level(x):
    rms=float(np.sqrt(np.mean(x*x))); peak=float(np.max(np.abs(x)))
    if rms==0:return x.copy()
    # Target -23 dBFS; positive gain at most 6 dB and no peak clipping.
    gain=max(1.0,min(10**(6/20),10**(-23/20)/rms,10**(-1/20)/peak))
    return x*gain


def tempo(x):
    # Change pace without pitch transposition, never new speech.
    out=subprocess.run(['ffmpeg','-nostdin','-v','error','-f','f32le','-ar','16000','-ac','1','-i','pipe:0',
        '-af','atempo=0.9','-f','f32le','pipe:1'],input=x.astype('<f4').tobytes(),stdout=subprocess.PIPE,check=True,timeout=30)
    y=np.frombuffer(out.stdout,dtype='<f4');
    if not .95<=len(y)/(len(x)/.9)<=1.05:raise ValueError('unexpected tempo duration')
    return y


def run(root,meta,manifest,model_dir):
    import faster_whisper,ctranslate2
    model=faster_whisper.WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    known={r['file_name']:r['sha256'] for r in json.loads(manifest.read_text())};rows=list(csv.DictReader(meta.open()));selected=[]
    for m,n in [('en-dictation-whisper',4),('en-dictation',4),('nonspeech',4)]:selected+=sorted([r for r in rows if r['set']==m],key=lambda r:float(r['duration_s']))[:n]
    result=[]; modes=('raw','bounded_level','tempo0.9_pitch_preserved')
    for r in selected:
        p=root/r['file_name'];sha=hashlib.sha256(p.read_bytes()).hexdigest()
        if known[r['file_name']]!=sha:raise ValueError('input changed')
        with wave.open(str(p),'rb') as w:
            if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('format')
            x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype('float32')/32768
            if len(x)!=w.getnframes():raise ValueError('truncated')
        ref=words(r['script']);res={'file':r['file_name'],'set':r['set'],'sha256':sha,'reference_words':len(ref)}
        for m in modes:
            start=time.monotonic(); y=x if m=='raw' else level(x) if m=='bounded_level' else tempo(x)
            segments,_=model.transcribe(y,language='en',beam_size=5,temperature=0,vad_filter=False,condition_on_previous_text=False)
            hyp=words(' '.join(s.text for s in segments));res[m]={'edits':edit(ref,hyp),'recognized_words':len(hyp),'elapsed_s':round(time.monotonic()-start,3),'sample_count':len(y)}
        result.append(res);print(res['file'],[res[m]['edits'] for m in modes],flush=True)
    agg={}
    for s in sorted(set(r['set'] for r in result)):
        rs=[r for r in result if r['set']==s];n=sum(r['reference_words'] for r in rs)
        agg[s]={'clips':len(rs),'words':n,**{m:{'word_edits':sum(r[m]['edits'] for r in rs),'wer_percent':round(100*sum(r[m]['edits'] for r in rs)/n,2) if n else None,'elapsed_s':round(sum(r[m]['elapsed_s'] for r in rs),3)} for m in modes}}
    return {'model':'Systran/faster-whisper-tiny.en','revision':'0d3d19a32d3338f10357c0889762bd8d64bbdeba','engine':faster_whisper.__version__,'ctranslate2':ctranslate2.__version__,'device':'CPU int8,2 threads','language':'English','reference':'dataset script WER, no independent verbatim adjudication','clips':result,'aggregates':agg}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--meta',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();result=run(a.root,a.meta,a.manifest,a.model);a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
