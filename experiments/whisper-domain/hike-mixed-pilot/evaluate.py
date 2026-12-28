"""Offline same-corpus new-utterance code-switch experiment, aggregate-only results."""
import argparse,base64,io,json,os,pathlib,sys,time,numpy as np,av
from faster_whisper import WhisperModel
from common import *
MODES=(('ko',1),('ko',5),('auto',1),('auto',5))
def decode(model,samples,lang,beam):
 t=time.perf_counter()
 seg,info=model.transcribe(samples,language=None if lang=='auto' else lang,beam_size=beam,temperature=0.0,word_timestamps=True,vad_filter=False,condition_on_previous_text=False)
 ss=list(seg);h=''.join(s.text for s in ss)
 return h,{'detected_language':info.language,'language_probability':info.language_probability,'decode_s':round(time.perf_counter()-t,4),'segments':len(ss),'mean_word_probability':statistics.mean(w.probability for s in ss for w in s.words or []) if any(s.words for s in ss) else None}
def atomic(p,obj):
 q=p.with_suffix('.tmp');q.write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n');os.replace(q,p)
def main():
 import importlib.metadata as md
 p=argparse.ArgumentParser();p.add_argument('--model',required=True,type=pathlib.Path);p.add_argument('--output',default=pathlib.Path('report.json'),type=pathlib.Path);a=p.parse_args();assert not a.output.exists()
 x=json.load(sys.stdin);assert x['dataset_sha256']==DATA_HASH and x['dataset_revision']==DATA_REV and len(x['rows'])==8
 assert {q.name:sha(q) for q in a.model.iterdir() if q.is_file()}==MODEL_HASHES
 assert len({r['sample_id'] for r in x['rows']})==8
 start=time.perf_counter();model=WhisperModel(str(a.model),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True)
 report={'status':'partial','dataset_revision':DATA_REV,'dataset_sha256':DATA_HASH,'dataset_license':'Apache-2.0','source_paper':'https://arxiv.org/abs/2509.24613','source_dataset':'https://huggingface.co/datasets/thetaone-ai/HiKE','selection':'ordinal>=500, academic or software development, both scripts and at least one publisher-labeled loanword, first four Korean-dominant and four English-dominant by language-run count, no ties, fixed before ASR','scope':'new ordinal subset from same HiKE corpus, not independent corpus or proven speaker-disjoint; bilingual scripted actual recordings','model_revision':MODEL_REV,'model_sha256':MODEL_HASHES,'model_license':'MIT','runtime':{x:md.version(x) for x in ['faster-whisper','ctranslate2','av','numpy']},'pyarrow_version':x['pyarrow_version'],'setup_s':round(time.perf_counter()-start,4),'rows':[]}
 for r in x['rows']:
  pcm=base64.b64decode(r['audio_b64'],validate=True);assert hashlib.sha256(pcm).hexdigest()==r['audio_sha256']
  with av.open(io.BytesIO(pcm)) as c:
   stream=c.streams.audio[0];assert stream.codec_context.channels==1
   rs=av.AudioResampler(format='flt',layout='mono',rate=16000)
   frames=[f for fr in c.decode(stream) for f in rs.resample(fr)]+rs.resample(None)
   samples=np.concatenate([f.to_ndarray().reshape(-1) for f in frames])
  assert samples.dtype==np.float32 and np.isfinite(samples).all()
  ref=r['reference'];lab=r['labels'];mref=mer_units(ref);cref=cer_units(ref);assert mref and cref and lab
  row={k:r[k] for k in ('ordinal','sample_id','category','cs_level','group','audio_sha256')};row.update(duration_s=len(samples)/16000,ref_mer_units=len(mref),ref_cer_units=len(cref),loanword_labels=len(lab),modes={})
  for lang,beam in MODES:
   h,m=decode(model,samples,lang,beam);hu=mer_units(h);hc=cer_units(h)
   m.update(mer_errors=ed(mref,hu),cer_errors=ed(cref,hc),hyp_mer_units=len(hu),empty=not hu,loanword_recall=anchor_score(ref,h,lab),rtf=m['decode_s']/row['duration_s'])
   row['modes'][f'{lang}_beam{beam}']=m
  report['rows'].append(row);atomic(a.output.with_name('checkpoint.json'),report)
  print(row['ordinal'],row['group'],len(mref),[(k,m['mer_errors'],m['loanword_recall']['equiv_recalled'],m['detected_language']) for k,m in row['modes'].items()],flush=True)
 report['status']='complete';report['aggregate']={}
 for g in ('all','ko_dominant','en_dominant'):
  rows=[r for r in report['rows'] if g=='all' or r['group']==g]
  d={'n':len(rows),'reference_mer_units':sum(r['ref_mer_units'] for r in rows),'reference_cer_units':sum(r['ref_cer_units'] for r in rows),'loanword_labels':sum(r['loanword_labels'] for r in rows),'modes':{}}
  for lang,beam in MODES:
   key=f'{lang}_beam{beam}';ms=[r['modes'][key] for r in rows]
   d['modes'][key]={'mer_errors':sum(m['mer_errors'] for m in ms),'cer_errors':sum(m['cer_errors'] for m in ms),'loanword_equiv_recalled':sum(m['loanword_recall']['equiv_recalled'] for m in ms),'loanword_strict_recalled':sum(m['loanword_recall']['strict_recalled'] for m in ms),'empty':sum(m['empty'] for m in ms),'median_decode_s':statistics.median(m['decode_s'] for m in ms)}
  report['aggregate'][g]=d
 atomic(a.output,report)
if __name__=='__main__':main()
