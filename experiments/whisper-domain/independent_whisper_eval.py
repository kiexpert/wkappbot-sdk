"""Fixed second independent public English speaker, existing speech recordings only."""
import argparse, hashlib, json, re, time, wave
from pathlib import Path
import numpy as np
from scipy.signal import butter, sosfilt

SOURCE_REV='8661332b248e58ac6c1e21e8e3e7da190a9692e2'
SOURCE_REFS='134868efa651e67549a3e073c879594808b43ee3'
MODEL_REV='3d3d5dee26484f91867d81cb899cfcf72b96be6c'
MODEL_FILES={'config.json':'f3bc3821e9fc76a27bae538e11ae5b677dcdd352b4600429ce7951d398569aeb','model.bin':'2a166925539a16005f14ff328359f9b9adb9dc4fb631bb3b227526862e93e2ef','tokenizer.json':'929c5252409436dce1b38a75d1abbcb5e132d170d8e324e4e04ed915fa2d22df','vocabulary.txt':'ff77588746d3a2595d32ab5b69ffd7b95ce2441ac57533cb66fc3eb575a115cf'}
REFS={'technology':'f5475b18b26325c986cab0c48d38a458a4a2d760bfd3125878b96d2f668ef7e1','nature':'b239cd68c118ca31d6ec319329cb0fec2e864a47c17bd65c53c4da77d2f643e6'}
FIXTURES=[
 ('c914','technology','whisper','normal','a72fe7124494213000cbadc565256c4aa60ec23344691b9200174b1e1fdc01cd'),
 ('ce51','technology','whisper','far','4a2b9a782515e562de4f7b59be83a62ad216b89d86ba7e4b9573cd36728bdb47'),
 ('7acb','nature','whisper','normal','d8c6041ca728c6e6a48b407d69af10f652b39b81bd7e35324a8550faf2ae1b81'),
 ('67bb','nature','normal','normal','e1136ca55f9c8aac2b701c944e162dc67ba78efb723048c3119c700ff2b66c27'),
 ('8769','nature','normal','normal','c149bafb81f7b948e40d3e1b0001b1ec25efcbc6a3d059f6aa6a54eb9820a26f')]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def words(s):return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?",s.lower().replace('’',"'"))
def edit(a,b):
    cost=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        row=[i]
        for j,y in enumerate(b,1):row.append(min(cost[j]+1,row[-1]+1,cost[j-1]+(x!=y)))
        cost=row
    return cost[-1]
def preprocess(x,mode):
    if mode=='raw':return x
    rms=float(np.sqrt(np.mean(x*x))); peak=float(np.max(np.abs(x)))
    if rms==0:return x.copy()
    if mode=='level':
        gain=max(1.0,min(10**(6/20),10**(-23/20)/rms,10**(-1/20)/peak))
        return x*gain
    if mode=='tilt':
        high=sosfilt(butter(2,1000,fs=16000,btype='highpass',output='sos'),x)
        y=x+(10**(3/20)-1)*high
        n=float(np.sqrt(np.mean(y*y)))
        if n>0:y*=rms/n
        if np.max(abs(y))>.999:y*=.999/np.max(abs(y))
        return y.astype('float32')
    raise ValueError(mode)
def run(root,model_path):
    from faster_whisper import WhisperModel
    import faster_whisper,ctranslate2
    for name,h in MODEL_FILES.items():
        if sha(model_path/name)!=h:raise ValueError('unapproved model asset')
    for k,h in REFS.items():
        p=root/('sample_01_technology.txt' if k=='technology' else 'sample_02_nature.txt')
        if sha(p)!=h:raise ValueError('reference mismatch')
    model=WhisperModel(str(model_path),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    out=[]
    for ordinal,(id,k,style,distance,h) in enumerate(FIXTURES,1):
        p=root/(id+'.wav')
        if sha(p)!=h:raise ValueError('audio mismatch')
        with wave.open(str(p),'rb') as w:
            if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('format')
            x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype('float32')/32768
        ref=words((root/('sample_01_technology.txt' if k=='technology' else 'sample_02_nature.txt')).read_text())
        row={'ordinal':ordinal,'style':style,'distance':distance,'reference_words':len(ref),'audio_seconds':len(x)/16000}
        for mode in ('raw','level','tilt'):
            t=time.monotonic();y=preprocess(x,mode)
            seg,_=model.transcribe(y,language='en',beam_size=5,temperature=0,vad_filter=False,condition_on_previous_text=False)
            hyp=words(' '.join(s.text for s in seg))
            row[mode]={'word_edits':edit(ref,hyp),'recognized_words':len(hyp),'elapsed_s':round(time.monotonic()-t,3)}
        out.append(row);print('ordinal',ordinal,style,{m:row[m]['word_edits'] for m in ('raw','level','tilt')},flush=True)
    ag={}
    for style in ('whisper','normal'):
        rows=[r for r in out if r['style']==style];n=sum(r['reference_words'] for r in rows)
        ag[style]={'words':n,'clips':len(rows),**{m:{'edits':sum(r[m]['word_edits'] for r in rows),'wer':round(100*sum(r[m]['word_edits'] for r in rows)/n,2)} for m in ('raw','level','tilt')}}
    return {'source':'danielrosehill/ASR-WPM-And-Background-Noise-Eval, MIT, fixed metadata background_noise=none, only selected speech files fetched','source_revision':SOURCE_REV,'reference_repo_revision':SOURCE_REFS,'reference_sha256':REFS,'model_revision':MODEL_REV,'model_sha256':MODEL_FILES,'engine':faster_whisper.__version__,'ctranslate2':ctranslate2.__version__,'device':'host CPU int8,2 threads','scope':'second public English single speaker corpus; actual recordings; script not independently adjudicated, two unique passages, same speaker; no Korean or phone claim; no audio or transcript stored in report','aggregates':ag,'rows':out}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();v=run(a.root,a.model);a.output.write_text(json.dumps(v,indent=2)+'\n')
