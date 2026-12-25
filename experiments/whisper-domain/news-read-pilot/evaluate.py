"""Licensed Zeroth news-script volunteer read-speech; no voice ID or transcripts in output."""
import argparse, base64, hashlib, json, os, pathlib, statistics, subprocess, sys, time, unicodedata
DATA_REV='1fe937899f828af822293d05e086200946088bdf'
DATA_SHA='2f6382b902622ede1bf35e5a167a9b06b0f1b8c896e1947324b8b5180fca7502'
MODEL_REV='ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66'
MODEL_SHA={'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a','model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9','tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab','vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
SEED=150823
MARKER=b"WK_AGGREGATE_JSON:"
N=8
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def norm(s):
    return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if unicodedata.category(c)[0] in 'LN')
def old_norm(s):
    return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if c.isalnum())
def edits(a,b):
    prev=list(range(len(b)+1))
    for i,c in enumerate(a,1):
        nxt=[i]
        for j,d in enumerate(b,1):nxt.append(min(prev[j]+1,nxt[-1]+1,prev[j-1]+(c!=d)))
        prev=nxt
    return prev[-1]
def pcm(encoded,rate):
    import numpy as np
    cmd=['ffmpeg','-nostdin','-v','error','-i','pipe:0','-map','0:a:0','-ac','1','-ar','16000']
    if rate!=1:cmd+=['-af',f'atempo={rate}']
    cmd+=['-f','f32le','pipe:1']
    out=subprocess.run(cmd,input=encoded,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,check=True,timeout=30).stdout
    x=np.frombuffer(out,dtype='<f4')
    if not len(x) or not np.isfinite(x).all():raise ValueError('invalid PCM')
    return x
def select(table):
    """Recreate prior published selections in memory; no labels/row indices printed."""
    import numpy as np
    labels=np.array(table.column('speaker_id').to_pylist());groups=np.unique(labels)
    if len(labels)!=457 or len(groups)!=10:raise ValueError('unexpected corpus')
    np.random.default_rng(731).shuffle(groups)
    speaker=set();continuity=set()
    for si in (0,1):
        old=np.random.default_rng(982+si);fresh=np.random.default_rng(47020+si)
        for lab in groups[si*5:si*5+5]:
            allrows=np.flatnonzero(labels==lab);used=old.choice(allrows,12,replace=False)
            speaker.update(map(int,used));continuity.update(map(int,fresh.choice(np.setdiff1d(allrows,used),10,replace=False)))
    def random_prior(seed,excluded):
        rng=np.random.default_rng(seed);result=set()
        for lab in rng.permutation(groups)[:8]:
            pool=[i for i in np.flatnonzero(labels==lab) if i not in excluded];result.add(int(rng.choice(pool)))
        return result
    bus=random_prior(20261225,speaker);overlap=random_prior(24016,speaker|bus)
    older=speaker|bus|overlap
    get=lambda j:table.column('audio')[int(j)].as_py()['bytes']
    ref=lambda j:table.column('text')[int(j)].as_py()
    decoded={}
    def x(j):
        if j not in decoded:decoded[j]=pcm(get(j),1)
        return decoded[j]
    review=set();rr=np.random.default_rng(453811)
    for lab in rr.permutation(groups):
        for j in rr.permutation([int(i) for i in np.flatnonzero(labels==lab) if i not in older]):
            if 32000<=len(x(int(j)))<=128000 and old_norm(ref(j)):
                review.add(int(j));break
        if len(review)==8:break
    assert len(review)==8
    # Earlier duration observation used audio-hash exclusion for review/duration rows.
    used={hashlib.sha256(x(j).tobytes()).digest() for j in review}
    duration=set();rr=np.random.default_rng(639277)
    for lab in rr.permutation(groups):
        for j in rr.permutation([int(i) for i in np.flatnonzero(labels==lab) if i not in older]):
            j=int(j);h=hashlib.sha256(x(j).tobytes()).digest()
            if h not in used and len(x(j))>0 and old_norm(ref(j)):
                used.add(h);duration.add(j);break
    excluded=older|continuity|review|duration
    # Avoid exact source recording duplicates too, not merely corpus row differences.
    prior_audio={hashlib.sha256(get(j)).digest() for j in excluded}
    selected=[];seen_text=set();rr=np.random.default_rng(SEED)
    for lab in rr.permutation(groups):
        for j in rr.permutation([int(i) for i in np.flatnonzero(labels==lab) if i not in excluded]):
            j=int(j);text=norm(ref(j));raw=get(j)
            if not text or text in seen_text or hashlib.sha256(raw).digest() in prior_audio:continue
            if not 32000<=len(x(j))<=192000:continue
            selected.append(j);seen_text.add(text);prior_audio.add(hashlib.sha256(raw).digest());break
        if len(selected)==N:break
    if len(selected)!=N or len(set(labels[selected]))!=N or set(selected)&excluded:
        raise ValueError('insufficient fresh eligible clips')
    stats={'speaker_study':len(speaker),'continuity':len(continuity),'bus':len(bus),'overlap':len(overlap),
           'review':len(review),'duration':len(duration),'unique_excluded_rows':len(excluded),
           'selected_clips':N,'selected_corpus_groups':N,'prior_row_overlap':0}
    payload=[{'encoded':base64.b64encode(get(j)).decode('ascii'),'reference':norm(ref(j))} for j in selected]
    return payload,stats
def worker(model_dir):
    from faster_whisper import WhisperModel
    import importlib.metadata as md
    if {p.name:sha(p) for p in model_dir.iterdir() if p.is_file()}!=MODEL_SHA:raise ValueError('model pin mismatch')
    clips=json.load(sys.stdin)
    if len(clips)!=N:raise ValueError('clip count')
    start=time.perf_counter();model=WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True)
    setup=time.perf_counter()-start
    rows=[]
    for i,clip in enumerate(clips):
        encoded=base64.b64decode(clip['encoded'],validate=True);ref=clip['reference']
        if not ref or len(ref)>1000 or norm(ref)!=ref or len(encoded)>4*1024*1024:raise ValueError('clip input')
        row={'ordinal':i+1,'reference_chars':len(ref),'conditions':{}}
        for rate in (1.,1.5):
            x=pcm(encoded,rate)
            if not 10000<=len(x)<=192000:raise ValueError('input duration')
            result={'samples':len(x),'duration_s':len(x)/16000}
            for beam in (1,5):
                start=time.perf_counter()
                seg,_=model.transcribe(x,language='ko',beam_size=beam,temperature=0.,word_timestamps=True,
                                       vad_filter=False,condition_on_previous_text=False)
                seg=list(seg);hyp=norm(''.join(s.text for s in seg));words=[w for s in seg for w in (s.words or [])]
                result[str(beam)]={'errors':edits(ref,hyp),'hyp_chars':len(hyp),'empty':not bool(hyp),
                    'decode_s':round(time.perf_counter()-start,5),
                    'mean_word_score':round(statistics.mean(w.probability for w in words),6) if words else None}
            row['conditions'][str(rate)]=result
        rows.append(row)
    agg={}
    chars=sum(r['reference_chars'] for r in rows)
    for rate in ('1.0','1.5'):
        agg[rate]={}
        for beam in ('1','5'):
            values=[r['conditions'][rate][beam] for r in rows];err=sum(v['errors'] for v in values)
            agg[rate][beam]={'n':len(values),'reference_chars':chars,'errors':err,'cer':err/chars,
                           'empty':sum(v['empty'] for v in values),'median_decode_s':statistics.median(v['decode_s'] for v in values)}
    return {'setup_s':round(setup,5),'runtime':{k:md.version(k) for k in ('faster-whisper','ctranslate2','av','numpy')},
            'model_revision':MODEL_REV,'model_sha256':MODEL_SHA,'rows':rows,'aggregate':agg}
def main():
    import pyarrow.parquet as pq
    a=argparse.ArgumentParser();a.add_argument('--parquet',type=pathlib.Path,required=True)
    a.add_argument('--model',type=pathlib.Path,required=True);a.add_argument('--worker-python',type=pathlib.Path,required=True)
    a.add_argument('--output',type=pathlib.Path,required=True);q=a.parse_args()
    if q.output.exists():raise FileExistsError(q.output)
    if sha(q.parquet)!=DATA_SHA:raise ValueError('dataset hash mismatch')
    table=pq.read_table(q.parquet,columns=['speaker_id','audio','text'])
    clips,selection=select(table)
    proc=subprocess.run([str(q.worker_python),str(pathlib.Path(__file__).resolve()),'--worker',str(q.model.resolve())],
                        input=json.dumps(clips,ensure_ascii=False).encode(),stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=240,check=True)
    # Native library initialization may emit a diagnostic line to stdout.
    # Only our single framed aggregate is accepted; never print other payload.
    framed=[line[len(MARKER):] for line in proc.stdout.splitlines() if line.startswith(MARKER)]
    if len(framed)!=1:raise ValueError('missing/duplicate aggregate frame')
    report=json.loads(framed[0])
    report.update(dataset='Zeroth-Korean SLR40 volunteer read speech, news/newspaper script analogue',
                  dataset_revision=DATA_REV,dataset_sha256=DATA_SHA,dataset_license='CC BY 4.0',
                  selection_seed=SEED,selection_summary=selection,scope='No professional anchor proof; no ASR training, no identity, no user audio; natural read speech and same-recording simulated speed; no raw audio/refs/hypotheses or person/clip IDs in report',
                  ffmpeg_version=subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0],status='complete')
    q.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':
    if len(sys.argv)==3 and sys.argv[1]=='--worker':
        print(MARKER.decode()+json.dumps(worker(pathlib.Path(sys.argv[2])),ensure_ascii=False))
    else:main()
