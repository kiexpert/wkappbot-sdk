import pathlib,sys,hashlib,json,re,subprocess,time,urllib.request,os
P=pathlib.Path(__file__).resolve().parent;T=P.parent/'korean-tech-train-v3-transient'
sys.path.insert(0,str(P.parent/'tech-vocab-growth-transient/pylib'))
from vosk import Model,KaldiRecognizer,SetLogLevel
import rank15_core as rank
import numpy as np
H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='b6cc35d2176d4ed560edf0bf32ca413b8a0b6f408106e759e87012c67be5b77c'
def decode(b):
 return subprocess.run(['ffmpeg','-nostdin','-v','error','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=30).stdout
def stretch(b,rate):
 if rate==1:return b
 return subprocess.run(['ffmpeg','-nostdin','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1'],input=b,capture_output=True,check=True,timeout=30).stdout
def diagnostics(b):
 x=np.frombuffer(b,dtype='<i2').astype(np.float64)/32768
 rms=float(np.sqrt(np.mean(x*x)));db=20*np.log10(max(1e-12,rms))
 frames=[x[i:i+640] for i in range(0,len(x)-639,160)]
 energies=[float(np.sqrt(np.mean(q*q))) for q in frames]
 active=[q for q,e in zip(frames,energies) if e>=.01*max(energies,default=0) and e>1e-5]
 periodic=0
 for q in active:
  q=q-q.mean();hit=False
  for lag in range(40,321):
   a,b=q[:-lag],q[lag:];den=float(np.linalg.norm(a)*np.linalg.norm(b))
   if den>1e-12 and float(np.dot(a,b))/den>=.65:hit=True;break
  periodic+=hit
 frac=periodic/len(active) if active else None
 return dict(rms_dbfs=float(db),active_frames=len(active),periodic_frames=periodic,periodic_fraction=frac,weak_rms_dbfs_le35=bool(db<=-35),low_periodic_fraction_le_0_4=(frac<=.4 if frac is not None else None),mode='HUMAN_NORMAL_READ',whisper_claim=False)
def one(model,x,pub,msha):
 r=x['row'];i=x['row_idx'];u=r['audio'][0]['src']
 assert f"/--/{d['revision']}/--/default/train/{i}/" in u
 assert H(r['id'].encode())==pub['source_id_sha'] and H(r['text'].encode())==pub['transcript_sha'] and H(('zeroth-source-group:'+str(r['speaker_id'])).encode())==pub['source_group_sha']
 p=T/f"audio-{i}.flac"
 deadline=time.monotonic()+120
 while not p.exists() and time.monotonic()<deadline:time.sleep(.25)
 if not p.exists():raise RuntimeError("public input cache unavailable")
 src=p.read_bytes()
 pcm=decode(src);N=len(pcm)//2;assert N>0
 rec=KaldiRecognizer(model,16000);rec.SetWords(True);words=[];t=time.perf_counter()
 for off in range(0,len(pcm),8000):
  if rec.AcceptWaveform(pcm[off:off+8000]):words+=json.loads(rec.Result()).get('result',[])
 words+=json.loads(rec.FinalResult()).get('result',[]);runtime=time.perf_counter()-t
 hints=[];reasons={}
 for term in pub['eligible_terms']:
  # Single exact transcript token AND single exact unconditioned ASR word; do not force map morphology.
  matches=[w for w in words if w['word']==term]
  if len(matches)!=1:reasons[term]='no_unique_asr_match';continue
  w=matches[0];a,b,conf=w['start'],w['end'],w['conf']
  if conf<.8:reasons[term]='confidence';continue
  if not(.12<=b-a<=1.5 and 0<=a<b<=N/16000):reasons[term]='duration_or_range';continue
  start=max(0,round((a-.01)*16000));end=min(N,round((b+.01)*16000));clip=pcm[2*start:2*end]
  obs=[]
  for rate in (1.,1.5,2.):
   q=stretch(clip,rate);codes=rank.sketch(q) if len(q)>=1024 else []
   obs.append(dict(rate=rate,samples=len(q)//2,pcm_sha=H(q),rank_sha=H(rank.pack_codes(codes)),codes=codes,valid=rank.valid_sequence(codes)))
  hints.append(dict(term=term,start_sample=start,end_sample=end,asr_start=a,asr_end=b,confidence=conf,source_row=i,source_group_sha=pub['source_group_sha'],source_id_sha=pub['source_id_sha'],label_role='CORPUS_TRANSCRIPT_AND_UNCONDITIONED_INTERPRETER_AGREEMENT_HINT',source_sha=H(src),acoustic_diagnostic_1x=diagnostics(clip),observations=obs,confirmed_hits=0,autoaccept=False))
 return dict(design_sha=des,model_sha=msha,source=pub|dict(source_sha=H(src),pcm_sha=H(pcm),samples=N,sample_rate=16000,mode='HUMAN_NORMAL_READ',noise='UNMEASURED',role='TRAIN_HINT',license=d['license'],source_revision=d['revision'],asr_runtime_s=runtime,asr_word_count=len(words),reasons=reasons),hints=hints)
def main():
 cache=P.parent/'korean-tech-train-transient';msha=H((cache/'ko-model.zip').read_bytes());assert msha==d['model_sha'];pm=P/'model-receipt.json'
 if pm.exists():assert json.loads(pm.read_text())['sha256']==msha
 else:pm.write_text(json.dumps({'source':d['model_url'],'sha256':msha,'license':d['model_license'],'api':'0.3.45','role':'ADVISORY_ONLY'},indent=2))
 x=json.loads((T/'selected-private.json').read_text());pub=json.loads((P/'selection-manifest.json').read_text())['selection'];assert len(x)==len(pub)
 SetLogLevel(-1);model=Model(str(cache/d['model']))
 out=P/'checkpoints';out.mkdir(exist_ok=True)
 for a,b in zip(x,pub):
  p=out/f"{b['row_idx']}.json"
  if p.exists():
   z=json.loads(p.read_text());assert z['design_sha']==des and z['model_sha']==msha and z['source']['source_id_sha']==b['source_id_sha']
   print('checkpoint',b['row_idx'],len(z['hints']),flush=True);continue
  z=one(model,a,b,msha);q=p.with_suffix('.tmp')
  with q.open('w') as fh:json.dump(z,fh,ensure_ascii=False,indent=2);fh.flush();os.fsync(fh.fileno())
  os.replace(q,p);print('actual',b['row_idx'],len(z['hints']),flush=True)
if __name__=='__main__':main()
