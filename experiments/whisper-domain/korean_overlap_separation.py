"""Research-only anonymous two-source Korean public overlap: no tracking or persistent audio."""
import argparse,hashlib,json,subprocess,time
from pathlib import Path
import numpy as np
import pyarrow.parquet as pq
from korean_bus_asr_probe import choose,tokens,asr,DATA_SHA,MODEL_SHA
from whisper_bus_probe import rms,load_audio


def choose_overlap(labels):
    groups=np.unique(labels);np.random.default_rng(731).shuffle(groups);prior=set(choose(labels))
    for si in (0,1):
        rng=np.random.default_rng(982+si)
        for lab in groups[si*5:si*5+5]:prior.update(rng.choice(np.flatnonzero(labels==lab),12,replace=False).tolist())
    rng=np.random.default_rng(24016);selected=[]
    for lab in rng.permutation(groups)[:8]:
        pool=[i for i in np.flatnonzero(labels==lab) if i not in prior];selected.append(int(rng.choice(pool)))
    assert len(set(selected))==8 and len(set(labels[selected]))==8 and not prior&set(selected)
    return selected


def sisdr(s,y):
    s=s.astype('float64')-float(np.mean(s));y=y.astype('float64')-float(np.mean(y))
    ref=float(np.dot(s,s));proj=s*(np.dot(y,s)/max(ref,1e-20));e=y-proj
    return float(10*np.log10(max(float(np.dot(proj,proj)),1e-20)/max(float(np.dot(e,e)),1e-20)))


def assignment(ref,out):
    a=np.array([[sisdr(s,y) for y in out] for s in ref]);p=(0,1) if a[0,0]+a[1,1]>=a[0,1]+a[1,0] else (1,0)
    return p,[float(a[i,p[i]]) for i in range(2)]


def pair(x,y):
    n=max(len(x),len(y));ref=[]
    for z in (x,y):ref.append(np.pad(z,(0,n-len(z)))*(.03/max(rms(z),1e-8)))
    mix=ref[0]+ref[1];g=min(1.,.9/max(float(np.max(np.abs(mix))),1e-9));return [z*g for z in ref],(mix*g).astype('float32')


def inference(sess,x):
    t=time.monotonic();out=sess.run(None,{'mixture':x[np.newaxis].astype('float32')})[0];elapsed=time.monotonic()-t
    if out.ndim!=3 or out.shape[:2]!=(1,2) or out.shape[2]<len(x) or not np.isfinite(out).all():raise ValueError('unexpected separator output')
    return out[0,:,:len(x)].copy(),elapsed


def run(parquet,model,separator,controls,manifest):
    import sherpa_onnx as so,onnxruntime as ort
    assert hashlib.sha256(parquet.read_bytes()).hexdigest()==DATA_SHA
    files={k:next(model.glob(k+'*.int8.onnx')) for k in ('encoder','decoder','joiner')};files['tokens']=model/'tokens.txt'
    assert all(hashlib.sha256(f.read_bytes()).hexdigest()==MODEL_SHA[k] for k,f in files.items())
    rec=so.OfflineRecognizer.from_transducer(**{k:str(v) for k,v in files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
    assert hashlib.sha256(separator.read_bytes()).hexdigest()=='22185d8e13bf5251c0eeab09e52099ac76c063cd9a5e5df1f5c242f535f6f151'
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1;sess=ort.InferenceSession(str(separator),opt,providers=['CPUExecutionProvider'])
    table=pq.read_table(parquet,columns=['speaker_id','audio','text']); labels=np.array(table.column('speaker_id').to_pylist());selected=choose_overlap(labels);source=[]
    for j in selected:
        b=table.column('audio')[j].as_py()['bytes'];p=subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=b,stdout=subprocess.PIPE,check=True,timeout=30)
        x=np.frombuffer(p.stdout,dtype='<f4');ref=tokens(table.column('text')[j].as_py());assert len(x)>0 and ref;source.append((x,ref))
    results=[]
    for i in range(0,8,2):
        (x,tx),(y,ty)=source[i:i+2];ref,mix=pair(x,y);out,elapsed=inference(sess,mix);p,scores=assignment(ref,out)
        r={'ordinal':i//2+1,'duration_s':len(mix)/16000,'separation_s':elapsed,'source_results':[]}
        for k,text in enumerate((tx,ty)):
            b=sisdr(ref[k],mix);a=scores[k]
            r['source_results'].append({'reference_chars':len(''.join(text)),'reference_words':len(text),'mixture_si_sdr':b,'separated_si_sdr':a,'si_sdr_improvement':a-b,'clean':asr(rec,ref[k],text),'mixed':asr(rec,mix,text),'separated':asr(rec,out[p[k]],text)})
        results.append(r);print('pair',i//2+1,[round(z['si_sdr_improvement'],2) for z in r['source_results']],flush=True)
    # Single-source controls: use both outputs to count splitting artifacts. Best SI-SDR chosen only for offline evaluation.
    single=[]
    for i,(x,text) in enumerate(source[:4]):
        x=x*(.03/max(rms(x),1e-8));out,t=inference(sess,x);k=int(np.argmax([sisdr(x,z) for z in out]));single.append({'ordinal':i+1,'reference_chars':len(''.join(text)),'raw':asr(rec,x,text),'best_source':asr(rec,out[k],text),'other_stream':asr(rec,out[1-k],[]),'other_rms_relative':rms(out[1-k])/max(rms(x),1e-9),'separation_s':t})
    negative=[]
    rows=json.loads(manifest.read_text())
    for r in sorted([r for r in rows if r['set']=='nonspeech'],key=lambda r:float(r['duration_s']))[:4]:
        x=load_audio(controls/r['file_name'],r['sha256']);out,t=inference(sess,x);negative.append({'file':r['file_name'],'raw':asr(rec,x,[]),'streams':[asr(rec,z,[]) for z in out],'stream_rms':[rms(z) for z in out],'separation_s':t})
    rows=[z for r in results for z in r['source_results']];chars=sum(z['reference_chars'] for z in rows);words=sum(z['reference_words'] for z in rows)
    agg={k:{'char_edits':sum(z[k]['char_edits'] for z in rows),'CER':round(100*sum(z[k]['char_edits'] for z in rows)/chars,2),'word_edits':sum(z[k]['word_edits'] for z in rows),'WER':round(100*sum(z[k]['word_edits'] for z in rows)/words,2)} for k in ('clean','mixed','separated')}
    return {'source':'Zeroth Korean NORMAL read-speech CC BY4; no genuine whisper here','dataset_sha256':DATA_SHA,'selection':'8 distinct anonymous corpus groups fixed seed24016; excludes prior 120 speaker study and 8 ASR noise control rows; no corpus IDs/output transcripts','separator':'welcomyou/convtasnet-libri2mix-16k-onnx FP32 English-trained Libri2Mix sepclean','separator_revision':'da50e0fa7789356790994bc898290134fef5d42d','separator_sha256':hashlib.sha256(separator.read_bytes()).hexdigest(),'separator_version':ort.__version__,'asr_model_hashes':MODEL_SHA,'asr_runtime':so.__version__,'scope':'Known 2-source equal unpadded source RMS (then zero pad to longest and shared peak cap) monaural full-utterance perfect start overlap; permutation chosen by reference SI-SDR offline, not real runtime speaker identity; no new generation, no recording persisted','chars':chars,'words':words,'mean_si_sdr_improvement':float(np.mean([z['si_sdr_improvement'] for z in rows])),'median_si_sdr_improvement':float(np.median([z['si_sdr_improvement'] for z in rows])),'separation_seconds_total':sum(r['separation_s'] for r in results),'audio_seconds_total':sum(r['duration_s'] for r in results),'aggregates':agg,'pairs':results,'single_source_controls':single,'nonspeech_controls':negative}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--separator',type=Path,required=True);p.add_argument('--controls',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();result=run(a.parquet,a.model,a.separator,a.controls,a.manifest);a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
