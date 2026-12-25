"""Actual public English speech + CC0 bus ambience; fixed noise-profile spectral shrinkage."""
import argparse,csv,hashlib,json,subprocess,time,wave
from pathlib import Path
import numpy as np
from whisper_asr_probe import words,edit
MODEL_SHA='1a5afae06a4db91c975c9a9d78be5cc110ee4ea022ad57d55492e4550e936b2a'
BUS_SHA='755b7a65ba5ec5cdcd2ca629a239ff6ea681fcb46c46dc5ef203a6ecbf71a094'


def rms(x):return float(np.sqrt(np.mean(x*x)))


def noise_reduce(x,noise_profile):
    # Fixed conservative magnitude spectral subtraction; no tuning on evaluation clips.
    if rms(noise_profile)==0:return x.copy()
    from scipy.signal import stft,istft
    opts=dict(fs=16000,nperseg=512,noverlap=256,window='hann')
    _,_,z=stft(x,**opts);_,_,n=stft(noise_profile,**opts)
    noise=np.median(np.abs(n)**2,axis=1,keepdims=True)
    power=np.abs(z)**2
    gain=np.sqrt(np.maximum(0.35**2,1-.6*noise/np.maximum(power,1e-14)))
    _,y=istft(z*gain,**opts)
    return y[:len(x)].astype('float32')


def mix(x,n,profile,snr_db):
    # Exact global RMS SNR on complete utterance, not speech-active SNR.
    scale=rms(x)/rms(n)*10**(-snr_db/20)
    noise=n*scale; full=x+noise
    g=min(1.,.95/max(1e-9,float(np.max(np.abs(full))),float(np.max(np.abs(noise))),float(np.max(np.abs(profile*scale)))))
    return (full*g).astype('float32'),(profile*scale*g).astype('float32'),(noise*g).astype('float32'),20*np.log10(rms(x*g)/rms(noise*g))


def decode_bus(p):
    if hashlib.sha256(p.read_bytes()).hexdigest()!=BUS_SHA:raise ValueError('bus prefix identity')
    x=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(p),'-t','60','-ac','1','-ar','16000','-f','f32le','pipe:1'],timeout=60)
    y=np.frombuffer(x,dtype='<f4');assert len(y)==960000;return y


def load_audio(p,sha):
    if hashlib.sha256(p.read_bytes()).hexdigest()!=sha:raise ValueError('speech input identity')
    with wave.open(str(p),'rb') as w:
        if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('format')
        x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype('float32')/32768
        if len(x)!=w.getnframes():raise ValueError('truncated')
        return x


def decode(model,x,ref):
    t=time.monotonic();segments,_=model.transcribe(np.asarray(x,dtype='float32'),language='en',beam_size=5,temperature=0,vad_filter=False,condition_on_previous_text=False)
    hyp=words(' '.join(s.text for s in segments));return {'edits':edit(ref,hyp),'recognized_words':len(hyp),'elapsed_s':round(time.monotonic()-t,3)}


def run(root,meta,manifest,model_dir,bus):
    from faster_whisper import WhisperModel
    if hashlib.sha256((model_dir/'model.bin').read_bytes()).hexdigest()!=MODEL_SHA:raise ValueError('changed model')
    m=WhisperModel(str(model_dir),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    known={r['file_name']:r['sha256'] for r in json.loads(manifest.read_text())};rows=list(csv.DictReader(meta.open()))
    selected=sorted([r for r in rows if r['set']=='en-dictation-whisper'],key=lambda r:float(r['duration_s']))[:4]
    selected+=sorted([r for r in rows if r['set']=='en-dictation'],key=lambda r:float(r['duration_s']))[:4]
    y=decode_bus(bus);profile=y[:5*16000];res=[]
    for i,r in enumerate(selected):
        x=load_audio(root/r['file_name'],known[r['file_name']]); ref=words(r['script']); offset=10+3*i
        n=y[offset*16000:offset*16000+len(x)]
        if len(n)!=len(x):raise ValueError('insufficient bus recording')
        clean=decode(m,x,ref); item={'file':r['file_name'],'set':r['set'],'reference_words':len(ref),'offset_s':offset,'conditions':{'clean':clean}}
        for snr in (10,0):
            z,p,b,applied=mix(x,n,profile,snr)
            item['conditions'][str(snr)]={'actual_snr_db':round(float(applied),5),'raw':decode(m,z,ref),'noise_reduced':decode(m,noise_reduce(z,p),ref),
                    'bus_target_absent_raw':decode(m,b,[]),'bus_target_absent_reduced':decode(m,noise_reduce(b,p),[])}
        print(item['file'],[(s,c['raw']['edits'],c['noise_reduced']['edits']) for s,c in item['conditions'].items() if s!='clean'],flush=True);res.append(item)
    agg={}
    for s in sorted(set(r['set'] for r in res)):
        rs=[r for r in res if r['set']==s];den=sum(r['reference_words'] for r in rs)
        e=sum(r['conditions']['clean']['edits'] for r in rs);a={'clips':len(rs),'words':den,'clean':{'edits':e,'wer':round(100*e/den,2)}}
        for snr in ('10','0'):
            a[snr]={}
            for mode in ('raw','noise_reduced','bus_target_absent_raw','bus_target_absent_reduced'):
                v=sum(r['conditions'][snr][mode]['edits'] for r in rs);a[snr][mode]={'edits':v,'wer':round(100*v/den,2) if mode in ('raw','noise_reduced') else None}
        agg[s]=a
    # Actual published controls labeled no speech (authors generated), no mixing/no speech creation.
    controls=[]
    for r in sorted([r for r in rows if r['set']=='nonspeech'],key=lambda r:float(r['duration_s']))[:4]:
        x=load_audio(root/r['file_name'],known[r['file_name']]);p=profile*rms(x)/rms(profile)
        controls.append({'file':r['file_name'],'raw':decode(m,x,[]),'noise_reduced':decode(m,noise_reduce(x,p),[])})
    return {'bus_sha256':BUS_SHA,'profile_s':[0,5],'model_sha256':MODEL_SHA,'language':'English','metric':'script WER and target-absent word counts; ambient real bus speech not hallucinations',
        'snr_note':'global RMS; profile scaled to known simulated mix level (not proven field estimator); no clipping by shared gain','source_note':'same one consenting speaker; bus recording mixed off-line, no actual Fold5 measurement','results':res,'aggregates':agg,'nonspeech_controls':controls}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--meta',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--bus',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();result=run(a.root,a.meta,a.manifest,a.model,a.bus);a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
