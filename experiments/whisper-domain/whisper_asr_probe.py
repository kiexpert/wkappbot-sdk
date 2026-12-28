"""Fixed English whispered speech ASR baseline vs a gentle high-band tilt."""
import argparse,csv,hashlib,json,re,time,wave
from pathlib import Path
import numpy as np


def words(s):return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?",s.lower().replace('’',"'"))


def edit(a,b):
    cost=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        row=[i]
        for j,y in enumerate(b,1):row.append(min(cost[j]+1,row[-1]+1,cost[j-1]+(x!=y)))
        cost=row
    return cost[-1]


def front(x,mode):
    if mode=='raw':return x
    from scipy.signal import butter,sosfilt
    f=x.astype(float)/32768
    # fixed +3dB high shelf above ~1 kHz approximated by adding highpass, global RMS restored.
    high=sosfilt(butter(2,1000,fs=16000,btype='highpass',output='sos'),f)
    y=f+(10**(3/20)-1)*high
    rms=lambda z:np.sqrt(np.mean(z*z))
    if rms(y)>0:y*=rms(f)/rms(y)
    if np.max(abs(y))>.999:y*=.999/np.max(abs(y))
    return np.rint(y*32768).clip(-32768,32767).astype('<i2')


def run(root,meta,model_dir):
    from vosk import Model,KaldiRecognizer,SetLogLevel
    SetLogLevel(-1);model=Model(str(model_dir));rows=list(csv.DictReader(meta.open()));selected=[]
    for mode,n in [('en-dictation-whisper',4),('en-dictation',4),('nonspeech',4)]:
        selected+=sorted([x for x in rows if x['set']==mode],key=lambda x:float(x['duration_s']))[:n]
    result=[]
    for r in selected:
        p=root/r['file_name']
        with wave.open(str(p),'rb') as w:
            if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('format')
            x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2')
            if len(x)!=w.getnframes():raise ValueError('truncated recording')
        ref=words(r['script']);res={'file':r['file_name'],'set':r['set'],'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'reference_words':len(ref)}
        for m in ('raw','high_tilt3_rms_preserved'):
            y=front(x,m);rec=KaldiRecognizer(model,16000);out=[];t=time.monotonic()
            for i in range(0,len(y),4000):
                if rec.AcceptWaveform(y[i:i+4000].tobytes()):out+=words(json.loads(rec.Result())['text'])
            out+=words(json.loads(rec.FinalResult())['text']);res[m]={'edits':edit(ref,out),'recognized_words':len(out),'elapsed_s':round(time.monotonic()-t,3)}
        result.append(res);print(res['file'],res['raw']['edits'],res['high_tilt3_rms_preserved']['edits'],flush=True)
    aggregates={}
    for s in set(r['set'] for r in result):
        rs=[r for r in result if r['set']==s];n=sum(r['reference_words'] for r in rs)
        aggregates[s]={'clips':len(rs),'words':n,**{m:{'word_edits':sum(r[m]['edits'] for r in rs),'wer_percent':round(100*sum(r[m]['edits'] for r in rs)/n,2) if n else None} for m in ('raw','high_tilt3_rms_preserved')}}
    return {'model':'vosk-model-small-en-us-0.15','language':'English','reference':'script WER; no independent verbatim adjudication','fixed_candidate':'gentle +3 dB high-band tilt, approximate high shelf via 2nd order 1kHz highpass addition; RMS preserved, peak limited','clips':result,'aggregates':aggregates}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--meta',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();result=run(a.root,a.meta,a.model);a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
