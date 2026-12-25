"""Non-destructive residual scoring on prior authorized anonymous 2-source fixtures."""
import argparse,hashlib,json,subprocess,time
from pathlib import Path
import numpy as np
import pyarrow.parquet as pq
from korean_overlap_separation import choose_overlap,pair,inference,sisdr,assignment,DATA_SHA,MODEL_SHA,asr,tokens,rms
from korean_overlap_calibrated import calibrate


def projection(ref,x):
    # Signed projection of candidate onto original reference, evaluation only.
    return float(np.dot(ref.astype('float64'),x.astype('float64'))/max(np.dot(ref.astype('float64'),ref.astype('float64')),1e-20))


def residual(mix,out):
    # Retain original separately; subtract only model estimates in memory; no hard deletion.
    return mix.astype('float64') - out.astype('float64')


def run(parquet,model,separator):
    import sherpa_onnx as so,onnxruntime as ort
    assert hashlib.sha256(parquet.read_bytes()).hexdigest()==DATA_SHA
    assert hashlib.sha256(separator.read_bytes()).hexdigest()=='22185d8e13bf5251c0eeab09e52099ac76c063cd9a5e5df1f5c242f535f6f151'
    files={k:next(model.glob(k+'*.int8.onnx')) for k in ('encoder','decoder','joiner')};files['tokens']=model/'tokens.txt';assert all(hashlib.sha256(f.read_bytes()).hexdigest()==MODEL_SHA[k] for k,f in files.items())
    rec=so.OfflineRecognizer.from_transducer(**{k:str(v) for k,v in files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
    opt=ort.SessionOptions();opt.intra_op_num_threads=2;opt.inter_op_num_threads=1;sess=ort.InferenceSession(str(separator),opt,providers=['CPUExecutionProvider'])
    table=pq.read_table(parquet,columns=['speaker_id','audio','text']);selected=choose_overlap(np.array(table.column('speaker_id').to_pylist()));source=[]
    for j in selected:
        b=table.column('audio')[j].as_py()['bytes'];p=subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=b,stdout=subprocess.PIPE,check=True,timeout=30);x=np.frombuffer(p.stdout,dtype='<f4');ref=tokens(table.column('text')[j].as_py());source.append((x,ref))
    rows=[];pairs=[]
    for i in range(0,8,2):
        (x,tx),(y,ty)=source[i:i+2];ref,mix=pair(x,y);original=mix.copy();out,t=inference(sess,mix);out,_=calibrate(mix,out);p,_=assignment(ref,out)
        rem=residual(mix,out.sum(0));closure=rms(mix.astype('float64')-(out.sum(0).astype('float64')+rem));pairs.append({'ordinal':i//2+1,'sum_mismatch_relative_rms':rms(rem)/max(rms(mix),1e-20),'closure_rms':closure,'separation_s':t})
        for k,text in enumerate((tx,ty)):
            c=out[p[k]];other=out[p[1-k]];r=residual(mix,other)
            rows.append({'ordinal':len(rows)+1,'reference_chars':len(''.join(text)),'mixed_si_sdr':sisdr(ref[k],mix),'direct_si_sdr':sisdr(ref[k],c),'residual_si_sdr':sisdr(ref[k],r),'direct_projection':projection(ref[k],c),'residual_projection':projection(ref[k],r),'direct':asr(rec,c,text),'residual':asr(rec,r,text),'original_unchanged':bool(np.array_equal(original,mix))})
        print('pair',i//2+1,[(round(z['direct_si_sdr'],2),round(z['residual_si_sdr'],2)) for z in rows[-2:]],flush=True)
    chars=sum(z['reference_chars'] for z in rows);metrics={k:{'mean_si_sdr':float(np.mean([z[k+'_si_sdr'] for z in rows])),'mean_projection':float(np.mean([z[k+'_projection'] for z in rows])),'char_edits':sum(z[k]['char_edits'] for z in rows),'CER':round(100*sum(z[k]['char_edits'] for z in rows)/chars,2)} for k in ('direct','residual')}
    return {'source_pins':{'dataset_revision':'1fe937899f828af822293d05e086200946088bdf','dataset_sha256':DATA_SHA,'separator_revision':'da50e0fa7789356790994bc898290134fef5d42d','separator_sha256':'22185d8e13bf5251c0eeab09e52099ac76c063cd9a5e5df1f5c242f535f6f151','asr_model_hashes':MODEL_SHA,'selection_seed':24016},'scope':'same 4 anonymous Korean NORMAL two-source offline mixes; no identity; no new audio; reference SI-SDR assignment strictly scoring, residual subtraction in memory only; preserve original','reference_chars':chars,'metrics':metrics,'mean_mixed_si_sdr':float(np.mean([z['mixed_si_sdr'] for z in rows])),'pairs':pairs,'rows':rows}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--parquet',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--separator',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();r=run(a.parquet,a.model,a.separator);a.output.write_text(json.dumps(r,indent=2,sort_keys=True)+'\n')
