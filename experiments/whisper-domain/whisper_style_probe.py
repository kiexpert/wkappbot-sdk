"""Public human English utterance-style routing pilot; not Korean recognition."""
import argparse,hashlib,json,wave
from pathlib import Path
import numpy as np

LABEL={'en-dictation':'normal','en-dictation-whisper':'whisper','nonspeech':'nonspeech'}


def features(path):
    with wave.open(str(path),'rb') as w:
        if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('expected 16 kHz mono PCM16')
        x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype(float)/32768
        if len(x)!=w.getnframes():raise ValueError('truncated wave')
    frames=np.lib.stride_tricks.sliding_window_view(x,640)[::320]
    # 40ms Hann windows, 20ms hops. No clipping or gain changes applied to any audio.
    power=np.mean(frames**2,axis=1); floor=1e-14
    rms_db=10*np.log10(np.maximum(power,floor)); activity=rms_db>=max(np.percentile(rms_db,60)-12,-100)
    sel=frames[activity] if np.any(activity) else frames
    s=np.abs(np.fft.rfft(sel*np.hanning(640),n=1024))**2
    freq=np.fft.rfftfreq(1024,1/16000); low=s[:,(freq>=100)&(freq<1000)].sum(1); high=s[:,(freq>=1000)&(freq<7000)].sum(1)
    spectral_ratio=np.median(10*np.log10((high+floor)/(low+floor)))
    # Autocorrelation periodicity, independent of amplitude, no pitch frequency asserted.
    centered=sel-sel.mean(1,keepdims=True)
    ac=np.fft.irfft(np.abs(np.fft.rfft(centered,n=2048))**2,n=2048)[:,:240]
    periodicity=np.median(np.max(ac[:,40:201],axis=1)/np.maximum(ac[:,0],floor))
    # Frame-level energy variability distinguishes steady hum from speech modulation.
    modulation=np.percentile(rms_db,90)-np.percentile(rms_db,10)
    return np.array([np.percentile(rms_db,75),spectral_ratio,periodicity,modulation]),len(x)


def predict(train,labels,query):
    mean=train.mean(0); sd=np.maximum(train.std(0),1e-6); z=(train-mean)/sd
    q=(query-mean)/sd; classes=sorted(set(labels))
    distance=[float(np.mean((z[np.array(labels)==label].mean(0)-q)**2)) for label in classes]
    return classes[int(np.argmin(distance))]


def run(root,manifest):
    feats=[]; labels=[]; rows=[]
    for r in manifest:
        p=root/r['file_name']
        if hashlib.sha256(p.read_bytes()).hexdigest()!=r['sha256']:raise ValueError('hash mismatch')
        f,n=features(p);feats.append(f);labels.append(LABEL[r['set']]);rows.append({'file':r['file_name'],'sample_count':n,'features':[round(float(v),5) for v in f]})
    feats=np.array(feats);labels=np.array(labels);report={}
    # Leave-one-recording-out. Same dataset/speaker overlap unknown; not independent speaker validation.
    for mode,columns in [('rms_only',[0]),('spectral_periodicity_modulation',[1,2,3])]:
        by_gain={}
        for gain_db in [0,-12,-24,12]:
            counts={lab:{pred:0 for pred in sorted(set(labels))} for lab in sorted(set(labels))}
            for i,label in enumerate(labels):
                train=np.arange(len(labels))!=i; held=feats[i].copy();held[0]+=gain_db
                pred=predict(feats[train][:,columns],labels[train],held[columns]);counts[label][pred]+=1
            by_gain[str(gain_db)]={'correct':sum(row[k] for k,row in counts.items()),'total':len(labels),'confusion':counts}
        report[mode]=by_gain
    return {'evaluation':'clip-level speaking-style routing, not ASR CER/WER or frame-level VAD; English only',
            'gain_shift':'analytical RMS offset only; assumes no clipping, no newly generated audio',
            'features':['75th percentile frame RMS dBFS','high/low spectral ratio dB','max normalized autocorrelation median','90-10 percentile frame RMS modulation'],
            'rows':rows,'metrics':report}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
    result=run(a.root,json.loads(a.manifest.read_text()));a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
