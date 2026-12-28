import argparse,pathlib,json,hashlib,subprocess,time,statistics,os
from metrics import *
from collections import Counter
MODEL_HASHES={'config.json':'56a6d8110d311f19c8f0471e562832c7527f146b567275bfca59fcf7c184da9a','model.bin':'d01c3014881c9c6f3133c182f3d2887eb6ca1c789a7538c5c007196857a0a6a9','tokenizer.json':'fb7b63191e9bb045082c79fd742a3106a12c99513ab30df4a0d47fa6cb6fd0ab','vocabulary.txt':'34ce3fe1c5041027b3f8d42912270993f986dbc4bb34cf27f951e34a1e453913'}
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def atomic(p,x):
 t=p.with_suffix('.tmp');t.write_text(json.dumps(x,indent=2)+'\n');os.replace(t,p)
def main():
 import av,numpy as np,io,importlib.metadata as md
 from faster_whisper import WhisperModel
 p=argparse.ArgumentParser();p.add_argument('--model',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,default=pathlib.Path('report.json'));a=p.parse_args()
 assert not a.output.exists() and {f.name:sha(f) for f in a.model.iterdir() if f.is_file()}==MODEL_HASHES
 manifest=json.loads(pathlib.Path('manifest.json').read_text())
 st=time.perf_counter();model=WhisperModel(str(a.model),device='cpu',compute_type='int8',cpu_threads=4,local_files_only=True)
 report={'status':'partial','model_revision':'ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66','model_hashes':MODEL_HASHES,'manifest_sha256':sha(pathlib.Path('manifest.json')),'runtime':{x:md.version(x) for x in ['faster-whisper','ctranslate2','av','numpy']},'device':'CPU int8, threads4, English forced, no VAD, no prior-text conditioning','setup_s':round(time.perf_counter()-st,4),'ffmpeg':subprocess.check_output(['ffmpeg','-version'],text=True).splitlines()[0],'reference':'official VTT auto-like unverified captions, NOT human transcription','rows':[]}
 for ident,s in manifest.items():
  d=pathlib.Path('assets')/ident;assert all(sha(d/k)==v for k,v in s['sha'].items())
  ref,cues=reference((d/'captions.vtt').read_text(),s['start_s'],s['end_s'])
  assert all(has_anchor(ref,x) for x in s['anchors'])
  row={'source':ident,'duration_s':s['duration_s'],'reference_words':len(ref),'cues':cues,'conditions':[]}
  for rate in (1,1.5):
   st=time.perf_counter()
   if rate==1:raw=(d/'clip.wav').read_bytes()
   else:raw=subprocess.run(['ffmpeg','-nostdin','-v','error','-i',str(d/'clip.wav'),'-af','atempo=1.5','-ar','16000','-ac','1','-c:a','pcm_f32le','-f','wav','pipe:1'],check=True,capture_output=True).stdout
   transform=time.perf_counter()-st
   with av.open(io.BytesIO(raw)) as c:
    stream=c.streams.audio[0];assert stream.codec_context.channels==1 and stream.codec_context.sample_rate==16000
    samples=np.concatenate([f.to_ndarray().reshape(-1) for f in c.decode(stream)])
   assert samples.dtype==np.float32 and np.isfinite(samples).all()
   sec=len(samples)/16000;assert abs(sec-s['duration_s']/rate)<.25
   for beam in (1,5):
    st=time.perf_counter();seg,info=model.transcribe(samples,language='en',beam_size=beam,temperature=0.0,word_timestamps=True,vad_filter=False,condition_on_previous_text=False);ss=list(seg);elapsed=time.perf_counter()-st
    h=words(''.join(x.text for x in ss));m=align(ref,h)
    m.update(rate=rate,beam=beam,derived_wav_sha256=hashlib.sha256(raw).hexdigest(),input_duration_s=sec,hyp_words=len(h),empty=not h,caption_edit_ratio=m['edits']/len(ref),caption_exact_coverage=m['matching_reference_words']/len(ref),anchor_presence={x:has_anchor(h,x) for x in s['anchors']},decode_s=round(elapsed,4),rtf=elapsed/sec,total_rtf=(elapsed+transform)/sec)
    row['conditions'].append(m)
    print(ident,rate,beam,len(ref),m['edits'],m['matching_reference_words'],sum(m['anchor_presence'].values()),len(s['anchors']),flush=True)
    atomic(a.output.with_name('checkpoint.json'),{**report,'rows':report['rows']+[row]})
  report['rows'].append(row)
 report['aggregate']={}
 for rate in (1,1.5):
  for beam in (1,5):
   ms=[next(c for c in r['conditions'] if c['rate']==rate and c['beam']==beam) for r in report['rows']];den=sum(r['reference_words'] for r in report['rows'])
   report['aggregate'][f'{rate}_beam{beam}']={'n':len(ms),'caption_words':den,'caption_edits':sum(m['edits'] for m in ms),'caption_matching':sum(m['matching_reference_words'] for m in ms),'anchor_hits':sum(sum(m['anchor_presence'].values()) for m in ms),'anchor_types':sum(len(m['anchor_presence']) for m in ms),'empty':sum(m['empty'] for m in ms),'median_decode_s':statistics.median(m['decode_s'] for m in ms),'median_rtf':statistics.median(m['rtf'] for m in ms)}
 report['status']='complete';atomic(a.output,report)
if __name__=='__main__':main()
