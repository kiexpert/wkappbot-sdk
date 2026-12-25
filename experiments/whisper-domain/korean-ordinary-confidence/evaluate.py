"""Bounded actual Korean read-speech pilot, no persisted speech or hypotheses."""
import argparse,csv,hashlib,io,json,pathlib,tarfile,time,unicodedata,statistics,os
from collections import Counter
DATA_REV='70bb2e84b976b7e960aa89f1c648e09c59f894dd'
MODEL_REV='ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66'
ARCHIVE_HASH='3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'
EXPECTED_TSV='cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'
EXPECTED_MODEL={
 'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a',
 'model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9',
 'tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab',
 'vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
SEED='wk-fleurs-ko-pilot-v1\0'
N=8
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def norm(s): return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if unicodedata.category(c)[0] in 'LN')
def ed(a,b):
    p=list(range(len(b)+1))
    for i,c in enumerate(a,1):
        q=[i]
        for j,d in enumerate(b,1):q.append(min(p[j]+1,q[-1]+1,p[j-1]+(c!=d)))
        p=q
    return p[-1]
def choose(rows):
    seen=set();out=[]
    for row in sorted(rows,key=lambda r:hashlib.sha256((SEED+r[1]).encode()).digest()):
        if row[0] in seen: continue
        seen.add(row[0]);out.append(row)
        if len(out)==N:break
    assert len(out)==N
    return out
def decode(model,pcm,beam):
    start=time.perf_counter()
    import av,numpy as np
    with av.open(io.BytesIO(pcm)) as container:
        stream=container.streams.audio[0]
        assert stream.codec_context.sample_rate==16000 and stream.codec_context.channels==1
        samples=np.concatenate([f.to_ndarray().reshape(-1) for f in container.decode(stream)])
    assert samples.dtype==np.float32 and np.isfinite(samples).all()
    segments,info=model.transcribe(samples,language='ko',beam_size=beam,temperature=0.0,word_timestamps=True,vad_filter=False,condition_on_previous_text=False)
    seg=list(segments)
    words=[w for s in seg for w in (s.words or [])]
    return norm(''.join(s.text for s in seg)),{
        'latency_s':round(time.perf_counter()-start,4),
        'segments':len(seg),'words':len(words),
        'mean_word_probability':round(statistics.mean(w.probability for w in words),6) if words else None,
        'mean_segment_avg_logprob':round(statistics.mean(s.avg_logprob for s in seg),6) if seg else None,
        'max_segment_no_speech_probability':round(max(s.no_speech_prob for s in seg),6) if seg else None}
def write_atomic(p, obj):
    t=p.with_suffix('.tmp');t.write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n');os.replace(t,p)
def main():
    from faster_whisper import WhisperModel
    import importlib.metadata as md
    a=argparse.ArgumentParser();a.add_argument('--assets',type=pathlib.Path,default=pathlib.Path('assets'));a.add_argument('--output',type=pathlib.Path,default=pathlib.Path('report.json'));args=a.parse_args()
    if args.output.exists(): raise FileExistsError(args.output)
    d=args.assets; archive=d/'test.tar.gz'; assert sha(archive)==ARCHIVE_HASH, 'archive integrity'
    assert sha(d/'test.tsv')==EXPECTED_TSV
    assert {p.name:sha(p) for p in (d/'model').iterdir() if p.is_file()}==EXPECTED_MODEL
    rows=list(csv.reader((d/'test.tsv').open(encoding='utf-8'),delimiter='\t',quoting=csv.QUOTE_NONE))
    assert len(rows)==382 and all(len(r)==7 for r in rows)
    selected=choose(rows); targets={r[1]:r for r in selected}; clips={}
    with tarfile.open(archive,'r:gz') as tf:
        for m in tf:
            name=pathlib.PurePosixPath(m.name).name
            if m.isfile() and name in targets:
                assert name not in clips;clips[name]=tf.extractfile(m).read()
    assert len(clips)==N
    start=time.perf_counter();model=WhisperModel(str(d/'model'),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True);setup=time.perf_counter()-start
    report={'dataset':'google/fleurs ko_kr test ordinary read-speech','dataset_revision':DATA_REV,'dataset_license':'CC BY 4.0','dataset_audio_archive_sha256':ARCHIVE_HASH,'test_tsv_sha256':sha(d/'test.tsv'),
            'selection':'first 8 unique sentence IDs by SHA256(seed+filename), fixed without ASR outcomes','selection_seed':SEED[:-1]+' + NUL','archive_rows':len(rows),'model':'Systran/faster-whisper-base','model_revision':MODEL_REV,'model_license':'MIT','model_sha256':{p.name:sha(p) for p in (d/'model').iterdir() if p.is_file()},
            'runtime':{x:md.version(x) for x in ['faster-whisper','ctranslate2','av','numpy']},'setup_s':round(setup,4),'device':'CPU int8 threads=4; no phone benchmark','rows':[],'status':'partial'}
    for i,row in enumerate(selected):
        pcm=clips[row[1]]
        import av
        with av.open(io.BytesIO(pcm)) as container:
            stream=container.streams.audio[0]
            duration=float(stream.duration * stream.time_base)
            assert stream.codec_context.sample_rate == 16000 and abs(duration-int(row[5])/16000)<0.05
        ref=norm(row[2]);assert ref
        h1,m1=decode(model,pcm,1);h5,m5=decode(model,pcm,5)
        for h,m in [(h1,m1),(h5,m5)]:m.update(hyp_chars=len(h),errors=ed(ref,h))
        diff=ed(h1,h5); denom=max(len(h1),len(h5),1)
        route='review' if not h1 or not h5 or diff/denom>0.1 or m1['mean_word_probability'] is None or m1['mean_word_probability']<0.6 else 'routine_candidate'
        report['rows'].append({'ordinal':i+1,'public_clip_id':row[1],'public_sentence_id':row[0],'pcm_sha256':hashlib.sha256(pcm).hexdigest(),'duration_s':duration,'ref_chars':len(ref),'greedy':m1,'beam5':m5,'disagreement_edits':diff,'disagreement_denom':denom,'route':route})
        write_atomic(args.output.with_name('checkpoint.json'),report)
        print(i+1,len(ref),m1['errors'],m5['errors'],diff,route,flush=True)
    report['status']='complete'; report['aggregate']={'n':N,'ref_chars':sum(r['ref_chars'] for r in report['rows']),'greedy_errors':sum(r['greedy']['errors'] for r in report['rows']),'beam5_errors':sum(r['beam5']['errors'] for r in report['rows']),'route_counts':dict(Counter(r['route'] for r in report['rows'])),'disagreement_rows':sum(r['disagreement_edits']>0 for r in report['rows']),'greedy_latency_median_s':statistics.median(r['greedy']['latency_s'] for r in report['rows']),'beam5_latency_median_s':statistics.median(r['beam5']['latency_s'] for r in report['rows'])}
    write_atomic(args.output,report)
if __name__=='__main__':main()
