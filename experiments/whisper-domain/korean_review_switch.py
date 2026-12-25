"""Fresh same-corpus holdout, fixed reference-free conservative review candidate routing."""
import argparse,hashlib,json,subprocess,time
from pathlib import Path
import numpy as np
from whisper_bus_probe import rms,noise_reduce,load_audio,mix
from whisper_asr_probe import edit
FAN_SHA='56ff952080024302f66b1ddd91128c298dd85fbe27ad08f2ce1a5f1274f6ab96'
FAN_ORIGINAL_SHA='58110cf52a407132d732cdb48d6cc99352c2d9128c5d39496b17dc088331020d'

def route(mixture,prior,outputs,fit,raw,fft,sep):
    """Return review priority only; no reference, true SNR, source count, or automated accept."""
    en=rms(mixture); pr=rms(prior)
    rel=[rms(x)/max(en,1e-9) for x in outputs]
    # Observed mixture/profile ratio, not true SNR. Independent noise-only prefix required.
    contrast=en/max(pr,1e-9)
    a,b=(''.join(x) for x in sep); overlap=1-edit(list(a),list(b))/max(len(a),len(b),1)
    rawtxt=''.join(raw); ffttxt=''.join(fft)
    fit_ok=fit.get('accepted',False) and fit.get('post_mismatch_relative',1.)<=.05
    if pr>1e-7 and contrast>=2.2 and fit_ok and min(rel)>=.22 and max(rel)<=1.2 and min(len(a),len(b))>=4 and overlap<.65:
        return 'temporal_review'
    if rawtxt and rawtxt==ffttxt and (not fit_ok or min(rel)<.22 or min(len(a),len(b))<4):
        return 'raw_review'
    return 'unresolved'

def decode(rec,x):
    from korean_overlap_separation import tokens
    s=rec.create_stream();t=time.monotonic();s.accept_waveform(16000,x.astype('float32'));rec.decode_stream(s)
    return tokens(s.result.text),time.monotonic()-t

def metric(ref,hyp,elapsed):
    return {'char_edits':edit(list(''.join(ref)),list(''.join(hyp))),'output_chars':len(''.join(hyp)),'elapsed_s':elapsed}

def selection(labels,table):
    from korean_overlap_separation import choose_overlap,choose,tokens
    groups=np.unique(labels);np.random.default_rng(731).shuffle(groups)
    excluded=set(choose(labels))|set(choose_overlap(labels))
    for si in (0,1):
        rng=np.random.default_rng(982+si)
        for lab in groups[si*5:si*5+5]:excluded.update(rng.choice(np.flatnonzero(labels==lab),12,replace=False).tolist())
    rng=np.random.default_rng(453811);selected=[]
    for label in rng.permutation(groups):
        for j in rng.permutation([int(i) for i in np.flatnonzero(labels==label) if i not in excluded]):
            b=table.column('audio')[int(j)].as_py()['bytes'];out=subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=b,stdout=subprocess.PIPE,check=True,timeout=30)
            x=np.frombuffer(out.stdout,dtype='<f4');ref=tokens(table.column('text')[int(j)].as_py())
            if 2*16000<=len(x)<=8*16000 and ref:
                selected.append((int(j),x,ref));break
        if len(selected)==8:break
    assert len(selected)==8 and not excluded&{r[0] for r in selected}
    assert len(set(labels[[r[0] for r in selected]]))==8
    return [(x,ref) for _,x,ref in selected]

def run(parquet,model,separator,fan):
    import sherpa_onnx as so,onnxruntime as ort
    import pyarrow.parquet as pq
    from korean_overlap_separation import pair,inference,assignment,sisdr,DATA_SHA,MODEL_SHA
    from korean_overlap_signed import signed_fit
    from korean_overlap_frequency_ab import SEP_SHA
    assert hashlib.sha256(parquet.read_bytes()).hexdigest()==DATA_SHA and hashlib.sha256(separator.read_bytes()).hexdigest()==SEP_SHA
    files={k:next(model.glob(k+'*.int8.onnx')) for k in ('encoder','decoder','joiner')};files['tokens']=model/'tokens.txt';assert all(hashlib.sha256(f.read_bytes()).hexdigest()==MODEL_SHA[k] for k,f in files.items())
    rec=so.OfflineRecognizer.from_transducer(**{k:str(v) for k,v in files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1;sess=ort.InferenceSession(str(separator),opt,providers=['CPUExecutionProvider'])
    t=pq.read_table(parquet,columns=['speaker_id','audio','text']);sources=selection(np.array(t.column('speaker_id').to_pylist()),t)
    y=load_audio(fan,FAN_SHA);profile=y[:24000];noise=y[32000:];results=[];singles=[];neg=[]
    def evaluate(observed,prior):
        a,at=decode(rec,observed);tick=time.monotonic();fft= noise_reduce(observed,prior);ft=time.monotonic()-tick;b,bt=decode(rec,fft)
        z,st=inference(sess,observed);z,fit=signed_fit(observed,z);d=[decode(rec,x) for x in z];h=[r[0] for r in d]
        decision=route(observed,prior,z,fit,a,b,h)
        return a,at,b,bt,z,d,decision,ft,st
    for i in range(4):
        (x,tx),(v,tv)=sources[2*i:2*i+2];ref,sm=pair(x,v);n=noise[:len(sm)]
        for snr in (10,0):
            observed,prior,_,achieved=mix(sm,n,profile,snr)
            a,at,b,bt,z,d,decision,ft,st=evaluate(observed,prior);p,ss=assignment(ref,z)
            rows=[]
            for k,txt in enumerate((tx,tv)):
                row={'reference_chars':len(''.join(txt)),'clean':metric(txt,*decode(rec,ref[k])),'raw':metric(txt,a,at),'fft':metric(txt,b,bt),'temporal':metric(txt,*d[p[k]]),'raw_si_sdr':sisdr(ref[k],observed),'temporal_si_sdr':ss[k]}
                row['routing_fallback']=row['temporal' if decision=='temporal_review' else 'raw'];rows.append(row)
            results.append({'condition':snr,'route':decision,'sources':rows,'fft_s':ft,'separator_s':st});print(i,snr,decision,flush=True)
    for i,(x,txt) in enumerate(sources[:2]):
        x=x*.03/max(rms(x),1e-9);obs,pr,_,_=mix(x,noise[:len(x)],profile,10)
        a,at,b,bt,z,d,decision,ft,st=evaluate(obs,pr);k=int(np.argmax([sisdr(x,v) for v in z]));singles.append({'route':decision,'chars':len(''.join(txt)),'raw':metric(txt,a,at),'fft':metric(txt,b,bt),'temporal_target':metric(txt,*d[k]),'temporal_other':metric([],*d[1-k])})
    for scale in (.025,.08):
        obs=noise[:64000]*scale/max(rms(noise[:64000]),1e-9);pr=profile*scale/max(rms(noise[:64000]),1e-9)
        a,at,b,bt,z,d,decision,ft,st=evaluate(obs,pr);neg.append({'route':decision,'raw_inserted_chars':len(''.join(a)),'fft_inserted_chars':len(''.join(b)),'temporal_inserted_chars':sum(len(''.join(x[0])) for x in d)})
    agg={}
    for snr in (10,0):
        rows=[r for r in results if r['condition']==snr];src=[x for r in rows for x in r['sources']];n=sum(x['reference_chars'] for x in src)
        agg[str(snr)]={'pairs':len(rows),'chars':n,'routes':{k:sum(r['route']==k for r in rows) for k in ('raw_review','temporal_review','unresolved')},'covered_chars':sum(x['reference_chars'] for r in rows if r['route']!='unresolved' for x in r['sources']), 'fft_s':sum(r['fft_s'] for r in rows),'separator_s':sum(r['separator_s'] for r in rows)}
        for m in ('clean','raw','fft','temporal','routing_fallback'):
            e=sum(x[m]['char_edits'] for x in src);agg[str(snr)][m]={'edits':e,'cer':round(100*e/n,2)}
    return {'scope':'8 fresh distinct rows (anonymous groups, reused corpus not new speakers guaranteed), disjoint from own prior 120+8+8; Korean NORMAL only. Existing CC0 fan recording prefix0–1.5s independent profile, test from2s; same noise reused across pairs; simulation profile gain equals known added noise gain, not field proof. Route never receives true SNR, reference or assignment; raw fallback used solely for evaluation of unresolved; no acceptance, no hard deletion. Pair evaluation assignment references only offline. No audio or text/IDs persisted.', 'pins':{'dataset_sha':DATA_SHA,'separator_sha':SEP_SHA,'asr_hashes':MODEL_SHA,'fan_wav_sha':FAN_SHA,'fan_original_sha':FAN_ORIGINAL_SHA,'fan_url':'https://commons.wikimedia.org/wiki/File:AT%26T_copper_fan_small_box.ogg','fan_license':'CC0 Ranch9613','seed':453811},'aggregates':agg,'rows':results,'single_controls':singles,'noise_controls':neg}
if __name__=='__main__':
    p=argparse.ArgumentParser()
    for k in ('parquet','model','separator','fan','out'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args();a.out.write_text(json.dumps(run(a.parquet,a.model,a.separator,a.fan),indent=2,sort_keys=True)+'\n')
