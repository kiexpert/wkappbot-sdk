"""Fixed Fourier noise filter vs learned temporal separator, same anonymous Korean overlap.
No target oracle for either inference path; reference permutation used for scoring only.
"""
import argparse,hashlib,json,subprocess,time
from pathlib import Path
import numpy as np
import pyarrow.parquet as pq
from korean_overlap_separation import choose_overlap,pair,inference,sisdr,assignment,DATA_SHA,MODEL_SHA,asr,tokens
from korean_overlap_signed import signed_fit
from whisper_bus_probe import decode_bus,mix,noise_reduce,BUS_SHA
SEP_SHA='22185d8e13bf5251c0eeab09e52099ac76c063cd9a5e5df1f5c242f535f6f151'


def run(parquet,model,separator,bus):
    import sherpa_onnx as so,onnxruntime as ort
    assert hashlib.sha256(parquet.read_bytes()).hexdigest()==DATA_SHA
    assert hashlib.sha256(separator.read_bytes()).hexdigest()==SEP_SHA
    files={k:next(model.glob(k+'*.int8.onnx')) for k in ('encoder','decoder','joiner')};files['tokens']=model/'tokens.txt';assert all(hashlib.sha256(f.read_bytes()).hexdigest()==MODEL_SHA[k] for k,f in files.items())
    rec=so.OfflineRecognizer.from_transducer(**{k:str(v) for k,v in files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1;sess=ort.InferenceSession(str(separator),opt,providers=['CPUExecutionProvider'])
    table=pq.read_table(parquet,columns=['speaker_id','audio','text']);selected=choose_overlap(np.array(table.column('speaker_id').to_pylist()));sources=[]
    for j in selected:
        b=table.column('audio')[j].as_py()['bytes'];p=subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=b,stdout=subprocess.PIPE,check=True,timeout=30);sources.append((np.frombuffer(p.stdout,dtype='<f4'),tokens(table.column('text')[j].as_py())))
    y=decode_bus(bus);profile=y[:5*16000];results=[]
    for i in range(0,8,2):
        (x,tx),(z,tz)=sources[i:i+2];ref,clean_mix=pair(x,z);n=y[(10+3*(i//2))*16000:][:len(clean_mix)];assert len(n)==len(clean_mix)
        for snr in (10,0):
            observed,prior,noise,achieved=mix(clean_mix,n,profile,snr);tick=time.monotonic();fft=noise_reduce(observed,prior);fft_s=time.monotonic()-tick
            sep,sep_s=inference(sess,observed);sep,fit=signed_fit(observed,sep);label,scores=assignment(ref,sep)
            rows=[]
            for k,text in enumerate((tx,tz)):
                rows.append({'reference_chars':len(''.join(text)),'reference_words':len(text),'raw':asr(rec,observed,text),'fft':asr(rec,fft,text),'temporal':asr(rec,sep[label[k]],text),
                    'raw_si_sdr':sisdr(ref[k],observed),'fft_si_sdr':sisdr(ref[k],fft),'temporal_si_sdr':scores[k]})
            results.append({'pair_ordinal':i//2+1,'snr_db':snr,'actual_snr_db':float(achieved),'source_results':rows,'fft_elapsed_s':fft_s,'temporal_elapsed_s':sep_s,'fit_improved':bool(fit['accepted'])});print('pair',i//2+1,'snr',snr,[(r['raw']['char_edits'],r['fft']['char_edits'],r['temporal']['char_edits']) for r in rows],flush=True)
    agg={}
    for snr in (10,0):
        group=[r for r in results if r['snr_db']==snr];rows=[z for r in group for z in r['source_results']];n=sum(z['reference_chars'] for z in rows);agg[str(snr)]={'chars':n,'pairs':len(group),'fit_improved':sum(r['fit_improved'] for r in group),'fft_seconds':sum(r['fft_elapsed_s'] for r in group),'temporal_seconds':sum(r['temporal_elapsed_s'] for r in group)}
        for mode in ('raw','fft','temporal'):
            e=sum(z[mode]['char_edits'] for z in rows);agg[str(snr)][mode]={'char_edits':e,'CER':round(100*e/n,2),'mean_si_sdr':float(np.mean([z[mode+'_si_sdr'] for z in rows]))}
    return {'source_pins':{'dataset_revision':'1fe937899f828af822293d05e086200946088bdf','dataset_sha256':DATA_SHA,'separator_revision':'da50e0fa7789356790994bc898290134fef5d42d','separator_sha256':SEP_SHA,'asr_model_hashes':MODEL_SHA,'bus_sha256':BUS_SHA,'selection_seed':24016},'scope':'same 4 anonymous Korean NORMAL overlaps, plus separate public CC0 bus existing audio additive global RMS SNR; FFT subtracts only background prior at 0–5s with simulation gain, outputs same single mixture to both references (no target oracle); temporal Conv-TasNet predicts 2 streams and signed mixture fit; reference permutation only scores, not live assignment; fit_improved means numerical mixture mismatch improvement only. No audio, location, IDs or transcripts persisted.','aggregates':agg,'rows':results}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--separator',type=Path,required=True);p.add_argument('--bus',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();r=run(a.parquet,a.model,a.separator,a.bus);a.output.write_text(json.dumps(r,indent=2,sort_keys=True)+'\n')
