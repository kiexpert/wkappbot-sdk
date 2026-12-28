"""Actual licensed kitchen-environment recordings + public read speech; research only."""
import argparse,csv,hashlib,io,json,math,pathlib,statistics,subprocess,tarfile,time,unicodedata
DATA_REV='70bb2e84b976b7e960aa89f1c648e09c59f894dd'
ARCHIVE_SHA='3489e529f2aad18d3357b746c5f955941d258b79dc60d8a102d5bced2a223184'
TSV_SHA='cf2f7c8765f6203e3c46ef620d5e936d3f331b6e8865455557777dd1347517f5'
MODEL_REV='ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66'
MODEL_SHA={'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a','model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9','tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab','vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
NOISE_SHA={'faucet.ogg':'27f96eb4677dda993d66dc7b01f5fde99f76c0828e2484c265c198e71545c40f','clatter.ogg':'cce0ec794ef6acc376ded3052db5df3bcfb79024e2c5e49522c7c73a7fab159b'}
SEED='wk-fleurs-kitchen-v1\0';PREVIOUS_SEED='wk-fleurs-ko-pilot-v1\0';N=4
RATE=16000;FFT=512;HOP=160;FLOOR=.2
def sha(p):
    with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def norm(s):return ''.join(c for c in unicodedata.normalize('NFC',s).casefold() if unicodedata.category(c)[0] in 'LN')
def edits(a,b):
    p=list(range(len(b)+1))
    for i,c in enumerate(a,1):
        q=[i]
        for j,d in enumerate(b,1):q.append(min(p[j]+1,q[-1]+1,p[j-1]+(c!=d)))
        p=q
    return p[-1]
def chosen(rows):
    previous=[];seen=set()
    for row in sorted(rows,key=lambda r:hashlib.sha256((PREVIOUS_SEED+r[1]).encode()).digest()):
        if row[0] in seen:continue
        seen.add(row[0]);previous.append(row)
        if len(previous)==8:break
    assert len(previous)==8
    result=[]
    for row in sorted(rows,key=lambda r:hashlib.sha256((SEED+r[1]).encode()).digest()):
        if row[0] in seen or not 4*RATE<=int(row[5])<=8*RATE or not norm(row[2]):continue
        seen.add(row[0]);result.append(row)
        if len(result)==N:break
    if len(result)!=N:raise ValueError('insufficient new clips')
    return result,previous
def rms(x):
    import numpy as np
    return float(np.sqrt(np.mean(np.square(x,dtype=np.float64))))
def mix(s,n,profile,snr):
    import numpy as np
    if len(s)!=len(n) or rms(n)<1e-8 or rms(s)<1e-8:raise ValueError('invalid source')
    gain=rms(s)/(rms(n)*10**(snr/20))
    n=n*gain;profile=profile*gain
    z=s+n;common=min(1.,.95/max(float(np.max(np.abs(z))),float(np.max(np.abs(n))),float(np.max(np.abs(profile))),1e-8))
    return ((z*common).astype(np.float32),(n*common).astype(np.float32),(profile*common).astype(np.float32),
            20*math.log10(rms(s*common)/rms(n*common)))
def frames(x):
    import numpy as np
    left=FFT//2
    pad=np.pad(x,(left,left+HOP))
    return np.lib.stride_tricks.sliding_window_view(pad,FFT)[::HOP]
def wiener(x,profile):
    """Fixed prior from separate noise-only span; no clean speech, SNR label or ASR output."""
    import numpy as np
    win=np.hanning(FFT)
    f=np.fft.rfft(frames(x)*win,axis=1)
    n=np.fft.rfft(frames(profile)*win,axis=1)
    power=np.abs(f)**2;prior=np.median(np.abs(n)**2,axis=0)
    g=np.sqrt(np.clip(1-prior/np.maximum(power,1e-12),FLOOR**2,1.0))
    y=np.fft.irfft(f*g,FFT,axis=1)*win
    accum=np.zeros((len(y)-1)*HOP+FFT);weight=np.zeros_like(accum)
    for i,v in enumerate(y):
        j=i*HOP;accum[j:j+FFT]+=v;weight[j:j+FFT]+=win**2
    out=(accum/np.maximum(weight,1e-12))[FFT//2:FFT//2+len(x)]
    if len(out)!=len(x) or not np.isfinite(out).all():raise ValueError('invalid output')
    return out.astype(np.float32)
def read_noise(p):
    import numpy as np
    data=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(p),'-map','0:a:0','-ar','16000','-ac','1','-f','f32le','pipe:1'],timeout=30)
    x=np.frombuffer(data,dtype='<f4')
    if not np.isfinite(x).all() or not len(x)>=45*RATE or rms(x)<1e-8:raise ValueError('noise input')
    return x
def read_speech(raw):
    import av,numpy as np
    with av.open(io.BytesIO(raw)) as c:
        st=c.streams.audio[0]
        if st.codec_context.sample_rate!=RATE or st.codec_context.channels!=1:raise ValueError('source PCM format')
        x=np.concatenate([f.to_ndarray().reshape(-1) for f in c.decode(st)])
    if x.dtype!=np.float32 or not np.isfinite(x).all():raise ValueError('source PCM')
    return x
def decode(model,x,ref,profile=None):
    time0=time.perf_counter()
    if profile is not None:x=wiener(x,profile)
    filter_s=time.perf_counter()-time0
    start=time.perf_counter()
    seg,_=model.transcribe(x,language='ko',beam_size=5,temperature=0.,word_timestamps=True,
                           vad_filter=False,condition_on_previous_text=False)
    out=norm(''.join(s.text for s in seg));decode_s=time.perf_counter()-start
    return {'ref_chars':len(ref),'char_edits':edits(ref,out),'hyp_chars':len(out),'empty':not bool(out),
            'filter_s':round(filter_s,6),'decode_s':round(decode_s,6),'total_s':round(filter_s+decode_s,6)}
def aggregate(rows):
    result={}
    keys=['clean','digital_quiet','10/raw','10/wiener','0/raw','0/wiener','10/absent_raw','10/absent_wiener','0/absent_raw','0/absent_wiener']
    for k in keys:
        a,b=k.split('/') if '/' in k else (k,None)
        v=[r['conditions'][a][b] if b else r['conditions'][a] for r in rows]
        ref=sum(x['ref_chars'] for x in v);err=sum(x['char_edits'] for x in v)
        result[k]={'n':len(v),'ref_chars':ref,'char_edits':err,'cer':err/ref if ref else None,
                   'hyp_chars':sum(x['hyp_chars'] for x in v),'positive_outputs':sum(not x['empty'] for x in v),
                   'median_filter_s':statistics.median(x['filter_s'] for x in v),
                   'median_decode_s':statistics.median(x['decode_s'] for x in v),
                   'median_total_s':statistics.median(x['total_s'] for x in v)}
    return result
def main():
    import numpy as np,importlib.metadata as md
    from faster_whisper import WhisperModel
    p=argparse.ArgumentParser();p.add_argument('--assets',type=pathlib.Path,required=True)
    p.add_argument('--noise',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True)
    a=p.parse_args()
    if a.output.exists():raise FileExistsError(a.output)
    d=a.assets
    if sha(d/'test.tsv')!=TSV_SHA or sha(d/'test.tar.gz')!=ARCHIVE_SHA:raise ValueError('FLEURS hash mismatch')
    if {p.name:sha(p) for p in (d/'model').iterdir() if p.is_file()}!=MODEL_SHA:raise ValueError('model pins')
    if any(sha(a.noise/k)!=v for k,v in NOISE_SHA.items()):raise ValueError('noise pins')
    rows=list(csv.reader((d/'test.tsv').open(encoding='utf-8'),delimiter='\t',quoting=csv.QUOTE_NONE))
    if len(rows)!=382 or any(len(r)!=7 for r in rows):raise ValueError('FLEURS inventory')
    selected,prior=chosen(rows);targets={r[1] for r in selected};clips={}
    with tarfile.open(d/'test.tar.gz','r:gz') as tf:
        for m in tf:
            name=pathlib.PurePosixPath(m.name).name
            if m.isfile() and name in targets:
                if name in clips:raise ValueError('duplicate source')
                clips[name]=tf.extractfile(m).read()
    if len(clips)!=N:raise ValueError('missing speech')
    water,clatter=[read_noise(a.noise/k) for k in NOISE_SHA]
    # Each source contributes equal full-recording RMS, then composite. Distinct
    # 5s noise-only profile and nonoverlapping offsets for four evaluation segments.
    n=min(len(water),len(clatter));noise=(water[:n]/rms(water)+clatter[:n]/rms(clatter)).astype(np.float32)
    profile=noise[:5*RATE]
    started=time.perf_counter();model=WhisperModel(str(d/'model'),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True)
    setup=time.perf_counter()-started;result=[]
    for ordinal,row in enumerate(selected,1):
        x=read_speech(clips[row[1]]);ref=norm(row[2]);assert len(x)==int(row[5])
        start=(6+10*(ordinal-1))*RATE;segment=noise[start:start+len(x)]
        rr={'ordinal':ordinal,'duration_s':len(x)/RATE,'reference_chars':len(ref),'conditions':{}}
        rr['conditions']['clean']=decode(model,x,ref)
        rr['conditions']['digital_quiet']=decode(model,x*10**(-18/20),ref)
        for snr in (10,0):
            z,absent,cal,actual=mix(x,segment,profile,snr)
            rr['conditions'][str(snr)]={'actual_snr_db':round(actual,6),'raw':decode(model,z,ref),
              'wiener':decode(model,z,ref,cal),'absent_raw':decode(model,absent,''),
              'absent_wiener':decode(model,absent,'',cal)}
        result.append(rr)
        print('completed ordinal',ordinal,flush=True)
    out={'status':'complete','dataset_revision':DATA_REV,'dataset_license':'CC BY 4.0','dataset_archive_sha256':ARCHIVE_SHA,
         'test_tsv_sha256':TSV_SHA,'selection_seed':SEED[:-1],'excluded_prior_sentence_ids':len(prior),'new_unique_sentence_ids':N,
         'prior_sentence_id_overlap':len({r[0] for r in selected}&{r[0] for r in prior}),
         'model_revision':MODEL_REV,'model_sha256':MODEL_SHA,'model_license':'MIT','noise_source_sha256':NOISE_SHA,
         'scope':'actual public normal Korean read speech; 18dB digital attenuation not whisper; actual recorded tap and dishes-put-away composite offline mixes; independent known noise-only calibration not live; target absent noise controls, no Pickle/device test',
         'runtime':{k:md.version(k) for k in ('faster-whisper','ctranslate2','av','numpy')},
         'ffmpeg_version':subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0],
         'setup_s':round(setup,6),'rows':result,'aggregate':aggregate(result)}
    a.output.write_text(json.dumps(out,ensure_ascii=False,indent=2)+'\n')
if __name__=='__main__':main()
