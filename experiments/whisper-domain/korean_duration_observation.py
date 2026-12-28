"""Descriptive duration evidence from public Korean NORMAL read-speech, not phoneme alignment."""
import argparse,hashlib,json,subprocess
from pathlib import Path
import numpy as np
from whisper_asr_probe import edit
from duration_prior import quantiles

def audio(table,i):
    b=table.column('audio')[i].as_py()['bytes']
    y=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ac','1','-ar','16000','-f','f32le','pipe:1'],input=b,timeout=30)
    return np.frombuffer(y,dtype='<f4')

def active(x,db):
    """25ms frame RMS, 10ms hop, p90-relative threshold; occupancy not true speech."""
    if len(x)<400:return {'span_ms':0.,'occupancy_ms':0.,'first_ms':None,'last_ms':None}
    f=np.lib.stride_tricks.sliding_window_view(x,400)[::160]
    energy=np.sqrt(np.mean(f.astype('float64')**2,axis=1));p90=float(np.quantile(energy,.9))
    ix=np.flatnonzero((energy>=p90*10**(-db/20))&(energy>1e-7))
    if len(ix)==0:return {'span_ms':0.,'occupancy_ms':0.,'first_ms':None,'last_ms':None}
    # Union of half-open active windows, not count*frame size; count gaps correctly.
    spans=[]
    for i in ix:
        a=int(i)*160;b=a+400
        if spans and a<=spans[-1][1]:spans[-1][1]=max(b,spans[-1][1])
        else:spans.append([a,b])
    return {'span_ms':(spans[-1][1]-spans[0][0])/16,'occupancy_ms':sum(b-a for a,b in spans)/16,'first_ms':spans[0][0]/16,'last_ms':spans[-1][1]/16}

def timestamps(result,n):
    starts=np.asarray(result.timestamps,dtype=float);duration=np.asarray(result.durations,dtype=float);logp=np.asarray(result.ys_log_probs,dtype=float)
    valid=len(starts)==len(result.tokens)>0 and np.isfinite(starts).all() and np.all(np.diff(starts)>=-1e-7) and starts[0]>=0 and starts[-1]<=n/16000+.001
    return {'token_count':len(result.tokens),'start_count':len(starts),'duration_count':len(duration),'logprob_count':len(logp),'usable_start_sequence':bool(valid),'first_ms':float(starts[0]*1000) if valid else None,'last_ms':float(starts[-1]*1000) if valid else None,'inter_token_start_intervals_ms':(np.diff(starts)*1000).tolist() if valid else [],'duplicate_start_count':int(np.count_nonzero(np.diff(starts)==0)) if valid else None}

def run(parquet,model):
    import sherpa_onnx as so
    import pyarrow.parquet as pq
    from korean_overlap_separation import choose_overlap,choose,DATA_SHA,MODEL_SHA,tokens
    from korean_review_switch import selection
    assert hashlib.sha256(parquet.read_bytes()).hexdigest()==DATA_SHA
    files={k:next(model.glob(k+'*.int8.onnx')) for k in ('encoder','decoder','joiner')};files['tokens']=model/'tokens.txt';assert all(hashlib.sha256(f.read_bytes()).hexdigest()==MODEL_SHA[k] for k,f in files.items())
    rec=so.OfflineRecognizer.from_transducer(**{k:str(v) for k,v in files.items()},num_threads=2,sample_rate=16000,feature_dim=80,decoding_method='greedy_search',provider='cpu',debug=False)
    t=pq.read_table(parquet,columns=['speaker_id','audio','text']);labels=np.array(t.column('speaker_id').to_pylist());groups=np.unique(labels);np.random.default_rng(731).shuffle(groups)
    excluded=set(choose(labels))|set(choose_overlap(labels))
    for k in (0,1):
        rng=np.random.default_rng(982+k)
        for lab in groups[k*5:k*5+5]:excluded.update(rng.choice(np.flatnonzero(labels==lab),12,replace=False).tolist())
    # Prior review routing selection has no persistent IDs. Recompute in memory and
    # compare decoded PCM hashes in memory only. No row/hash/voice labels persisted.
    used={hashlib.sha256(x.tobytes()).digest() for x,_ in selection(labels,t)}
    rng=np.random.default_rng(639277);rows=[]
    for lab in rng.permutation(groups):
        for j in rng.permutation([int(i) for i in np.flatnonzero(labels==lab) if i not in excluded]):
            x=audio(t,int(j));h=hashlib.sha256(x.tobytes()).digest()
            ref=tokens(t.column('text')[int(j)].as_py())
            if h not in used and len(x)>0 and ref:
                used.add(h);break
        else:continue
        s=rec.create_stream();s.accept_waveform(16000,x);rec.decode_stream(s);r=s.result
        hyp=tokens(r.text);ts=timestamps(r,len(x));total=len(x)/16
        obs={str(k):active(x,k) for k in (20,25,30)}
        rows.append({'ordinal':len(rows)+1,'total_ms':total,'alnum_reference_chars':len(''.join(ref)),'char_edits':edit(list(''.join(ref)),list(''.join(hyp))),'activity':obs,'timestamp_summary':{k:v for k,v in ts.items() if k!='inter_token_start_intervals_ms'},'inter_start_distribution_ms':quantiles(ts['inter_token_start_intervals_ms']) if ts['inter_token_start_intervals_ms'] else None,'inter_start_intervals_ms':ts['inter_token_start_intervals_ms']})
        if len(rows)==12:break
    assert len(rows)>=8
    # Only aggregate evidence leaves memory; ordinal is not persisted either.
    ds=lambda a:quantiles(a) if a else None
    intervals=[i for r in rows for i in r['inter_start_intervals_ms']]
    out={'scope':'Korean NORMAL read speech only; same corpus, 8–12 new clips each different anonymous corpus group; excludes prior 120+8+8 indexed and 8 review rows exact decoded PCM match. No ground-truth boundaries, no real whisper, no per-phoneme, no raw/audio/text/row IDs stored. Energy spans are threshold-dependent occupancy; token timestamp gaps not token durations. No external MFA download: model training-data restrictions and dependencies not fully resolved; existing pinned Zipformer recognition model only.',
         'pins':{'corpus':'OpenSLR40 CC BY4','parquet_sha':DATA_SHA,'revision':'1fe937899f828af822293d05e086200946088bdf','model_hashes':MODEL_SHA,'runtime':so.__version__,'seed':639277},
         'clips':len(rows),'reference_chars':sum(r['alnum_reference_chars'] for r in rows),'char_edits':sum(r['char_edits'] for r in rows),
         'total_ms':ds([r['total_ms'] for r in rows]),'total_per_alnum_character_ms':ds([r['total_ms']/r['alnum_reference_chars'] for r in rows]),
         'activity':{str(k):{'span_ms':ds([r['activity'][str(k)]['span_ms'] for r in rows]),'occupancy_ms':ds([r['activity'][str(k)]['occupancy_ms'] for r in rows]),'occupancy_fraction':ds([r['activity'][str(k)]['occupancy_ms']/r['total_ms'] for r in rows]),'occupancy_per_alnum_char_ms':ds([r['activity'][str(k)]['occupancy_ms']/r['alnum_reference_chars'] for r in rows])} for k in (20,25,30)},
         'timestamps':{'valid_clips':sum(r['timestamp_summary']['usable_start_sequence'] for r in rows),'tokens':sum(r['timestamp_summary']['token_count'] for r in rows),'starts':sum(r['timestamp_summary']['start_count'] for r in rows),'duration_fields_entries':sum(r['timestamp_summary']['duration_count'] for r in rows),'logprob_entries':sum(r['timestamp_summary']['logprob_count'] for r in rows),'duplicate_starts':sum(r['timestamp_summary']['duplicate_start_count'] or 0 for r in rows),'inter_start_gaps_ms':ds(intervals),'first_start_ms':ds([r['timestamp_summary']['first_ms'] for r in rows if r['timestamp_summary']['usable_start_sequence']]),'last_start_to_clip_end_ms':ds([r['total_ms']-r['timestamp_summary']['last_ms'] for r in rows if r['timestamp_summary']['usable_start_sequence']])}}
    return out
if __name__=='__main__':
    p=argparse.ArgumentParser()
    for k in ('parquet','model','out'):p.add_argument('--'+k,type=Path,required=True)
    a=p.parse_args();a.out.write_text(json.dumps(run(a.parquet,a.model),indent=2,sort_keys=True)+'\n')
