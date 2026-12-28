"""Offline public English word confidence reliability study, review-only."""
import argparse, hashlib, json, re, time, wave
from pathlib import Path
import numpy as np
from scipy.optimize import minimize
from scipy.special import expit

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

def align(reference, hypothesis):
    """Deterministic unit-cost edit alignment, prefer matching/substitution, deletion, insertion."""
    m,n=len(reference),len(hypothesis)
    d=np.zeros((m+1,n+1),dtype=int)
    d[:,0]=range(m+1);d[0,:]=range(n+1)
    for i in range(1,m+1):
        for j in range(1,n+1):
            d[i,j]=min(d[i-1,j-1]+(reference[i-1]!=hypothesis[j-1]),d[i-1,j]+1,d[i,j-1]+1)
    correct=np.zeros(n,dtype=int);i,j=m,n;counts={k:0 for k in ('match','sub','del','ins')}
    while i or j:
        if i and j and d[i,j]==d[i-1,j-1]+(reference[i-1]!=hypothesis[j-1]):
            match=reference[i-1]==hypothesis[j-1]
            correct[j-1]=int(match);counts['match' if match else 'sub']+=1;i-=1;j-=1
        elif i and d[i,j]==d[i-1,j]+1:
            counts['del']+=1;i-=1
        else:
            counts['ins']+=1;j-=1
    return correct,counts

def design(rows, duration=False):
    p=np.clip(np.array([r[0] for r in rows]),1e-6,1-1e-6)
    x=np.column_stack((np.ones(len(rows)),np.log(p/(1-p))))
    if duration:
        # Fixed bounded duration feature; no test-fit normalizer.
        dur=np.clip([r[1] for r in rows],.04,2.0)
        x=np.column_stack((x,np.log(dur/.3)))
    return x

def fit(rows,duration=False):
    x=design(rows,duration);y=np.array([r[2] for r in rows])
    if len(set(y))!=2:raise ValueError('need both correct and incorrect calibration words')
    # Fixed L2 penalty on slope only, no heldout tuning; summed objective.
    def loss(b):
        z=x@b
        return float(np.logaddexp(0,z).sum()-y@z+.5*np.sum(b[1:]**2))
    def grad(b):return x.T@(expit(x@b)-y)+np.r_[0,b[1:]]
    result=minimize(loss,np.r_[0,1,np.zeros(x.shape[1]-2)],jac=grad,method='L-BFGS-B',bounds=[(None,None),(0,None)]+[(None,None)]*(x.shape[1]-2))
    if not result.success:raise RuntimeError('calibration optimization failed')
    return result.x

def metrics(p,y):
    p=np.asarray(p);y=np.asarray(y);n=len(y)
    brier=float(np.mean((p-y)**2));ece=0.;bins=[]
    for k in range(10):
        selection=(p>=k/10)&(p<(k+1)/10 if k<9 else p<=1.0)
        count=int(selection.sum())
        if count:
            mean=float(p[selection].mean());accuracy=float(y[selection].mean())
            ece+=count/n*abs(mean-accuracy);bins.append({'bin':k,'n':count,'mean':round(mean,6),'accuracy':round(accuracy,6)})
    coverage={}
    for t in (.5,.7,.9,.95):
        selected=p>=t;k=int(selected.sum());wrong=int((1-y[selected]).sum())
        coverage[str(t)]={'count':k,'coverage':round(k/n,6),'wrong':wrong,'error':round(wrong/k,6) if k else None}
    return {'n':n,'errors':int((1-y).sum()),'brier':round(brier,6),'ece10':round(ece,6),'bins':bins,'thresholds':coverage}

def evaluate_groups(groups):
    if len(groups)<2:raise ValueError('need distinct passage groups')
    folds=[];all_y=[];all_styles=[];all_predictions={k:[] for k in ('raw','logistic','logistic_duration')}
    for held,rows in sorted(groups.items()):
        train=[r for key,v in groups.items() if key!=held for r in v]
        y=np.asarray([r[2] for r in rows]);t=time.perf_counter()
        b=fit(train);bd=fit(train,True)
        fit_ms=(time.perf_counter()-t)*1000;t=time.perf_counter()
        pred={'raw':np.asarray([r[0] for r in rows]),'logistic':expit(design(rows)@b),'logistic_duration':expit(design(rows,True)@bd)}
        predict_ms=(time.perf_counter()-t)*1000
        folds.append({'held_group':held,'training_groups':sorted(k for k in groups if k!=held),'train_words':len(train),'test_words':len(rows),'fit_ms':round(fit_ms,3),'predict_ms':round(predict_ms,3),'metrics':{k:metrics(p,y) for k,p in pred.items()}})
        all_y.extend(y);all_styles.extend(r[3] for r in rows)
        for k,p in pred.items():all_predictions[k].extend(p)
    y=np.array(all_y);styles=np.array(all_styles)
    return {'folds':folds,'pooled_out_of_group':{k:metrics(p,y) for k,p in all_predictions.items()},'by_style':{style:{k:metrics(np.array(p)[styles==style],y[styles==style]) for k,p in all_predictions.items()} for style in sorted(set(styles))}}

def run(root,model_path):
    from faster_whisper import WhisperModel
    import faster_whisper,ctranslate2
    if faster_whisper.__version__!='1.2.1' or ctranslate2.__version__!='4.9.5':raise ValueError('unexpected backend versions')
    for name,digest in MODEL_FILES.items():
        if sha(model_path/name)!=digest:raise ValueError('unapproved model asset')
    refs={k:root/('sample_01_technology.txt' if k=='technology' else 'sample_02_nature.txt') for k in REFS}
    for k,p in refs.items():
        if sha(p)!=REFS[k]:raise ValueError('reference mismatch')
    t=time.monotonic();model=WhisperModel(str(model_path),device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    init_s=time.monotonic()-t;groups={};aggregates=[]
    for ix,(identifier,group,style,distance,digest) in enumerate(FIXTURES,1):
        p=root/(identifier+'.wav')
        if sha(p)!=digest:raise ValueError('audio mismatch')
        with wave.open(str(p),'rb') as w:
            if (w.getframerate(),w.getnchannels(),w.getsampwidth())!=(16000,1,2):raise ValueError('format')
            x=np.frombuffer(w.readframes(w.getnframes()),dtype='<i2').astype('float32')/32768
        ref=words(refs[group].read_text())
        t=time.monotonic()
        seg,_=model.transcribe(x,language='en',beam_size=5,temperature=0,vad_filter=False,condition_on_previous_text=False,word_timestamps=True)
        tokens=[];probs=[];durations=[];excluded=0
        for s in seg:
            for w in s.words or []:
                ts=words(w.word)
                if not ts:continue
                # Do not pretend a missing probability or bad timestamp is calibrated evidence.
                if w.probability is None or not np.isfinite(w.probability) or not 0<=w.probability<=1 or not np.isfinite(w.end-w.start) or w.end<w.start:
                    excluded+=len(ts);tokens.extend(ts);probs.extend([None]*len(ts));durations.extend([None]*len(ts));continue
                tokens.extend(ts);probs.extend([float(w.probability)]*len(ts));durations.extend([float(w.end-w.start)]*len(ts))
        elapsed=time.monotonic()-t
        y,counts=align(ref,tokens)
        rows=[(prob,dur,int(label),style) for prob,dur,label in zip(probs,durations,y) if prob is not None]
        groups.setdefault(group,[]).extend(rows)
        aggregates.append({'ordinal':ix,'group':group,'style':style,'audio_seconds':round(len(x)/16000,3),'reference_words':len(ref),'hypothesis_words':len(tokens),'excluded_probability_words':excluded,'decode_s':round(elapsed,3),'edit_counts':counts})
        print('ordinal',ix,'group',group,'calibration_words',len(rows),'errors',int((1-y).sum()),'seconds',round(elapsed,2),flush=True)
    return {'scope':'Actual public English single recorded speaker, 5 quiet clips, 2 distinct script groups; train on one entire script group, evaluate other, then reverse. No new audio. No words/transcripts persisted. No independent-speaker claim, no Korean/noisy/Fold5 validation. Word correctness aligns hypothesis to source script; deleted words are not covered by confidence, reported separately. Fixed 10-bin ECE equal width, Brier, confidence-selected precision/error; no automatic acceptance. Backend provides timestamp-word probabilities, not token beam ranks/logits; this is not SR-CEM or literal selective token temperature scaling.','source_revision':SOURCE_REV,'reference_repo_revision':SOURCE_REFS,'source_license':'MIT public speech corpus','model_revision':MODEL_REV,'model_sha256':MODEL_FILES,'reference_sha256':REFS,'fixture_sha256':[r[-1] for r in FIXTURES],'engine':faster_whisper.__version__,'ctranslate2':ctranslate2.__version__,'init_s':round(init_s,3),'clips':aggregates,'calibration':evaluate_groups(groups)}
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
    report=run(a.root,a.model);a.output.write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
