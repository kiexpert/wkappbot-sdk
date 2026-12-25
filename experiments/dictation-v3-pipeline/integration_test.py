"""CLI integration using existing public/authorized fixtures, not generated speech."""
import argparse,json,os,subprocess,sys,tempfile
from pathlib import Path
import jsonschema
import numpy as np
from pipeline_v3 import configure_dependencies
def main():
 p=argparse.ArgumentParser()
 for k in ('output','bus','fan','feature-deps','pilot-deps','routing-deps','normal','whisper','db','public-whisper','public-human'):p.add_argument('--'+k,type=Path,required=True)
 p.add_argument('--asr-model',type=Path);p.add_argument('--asr-spec',type=Path);a=p.parse_args()
 configure_dependencies(a.feature_deps,a.pilot_deps,a.routing_deps)
 from pipeline_v3 import read,write,mix,hash_file,load
 from compact_token_v2 import decode
 normal=a.normal;normal_paths=dict(load(normal,'normal'));a.output=a.output.resolve()
 with tempfile.TemporaryDirectory() as td:
  t=Path(td);speech=normal_paths['다'];s=read(speech);n=read(a.bus);noisy=t/'noisy.wav';x,_,_=mix(s,n,64000,0);write(noisy,x);noise=t/'noise.wav';write(noise,read(a.fan)[64000:80000])
  overlap=t/'overlap.wav';other=read(normal_paths['이']);length=max(len(s),len(other));y=np.pad(s,(0,length-len(s)))+np.pad(other,(0,length-len(other)));write(overlap,y/max(1,np.max(abs(y))/.95))
  synthetic_whisper=a.whisper/'audio/45796.wav';wrow=next(json.loads(l) for l in (synthetic_whisper.parent.parent/'whisper.jsonl').read_text().splitlines() if json.loads(l)['cp']==45796);assert hash_file(synthetic_whisper)==wrow['wav_sha256']
  public=a.public_whisper;assert hash_file(public)=='9b39abc5ad31a6c66ccaa53d8f6e9e43872309f948ddc8619b340826061c7bcc'
  converted=t/'public-whisper.wav';subprocess.run(['ffmpeg','-v','error','-i',str(public),'-ar','16000','-ac','1','-c:a','pcm_s16le',str(converted)],check=True)
  source_human=a.public_human;assert hash_file(source_human)=='cf184350b1718d18b56580d46497afdcd39ad81e0d9362cc1ba3ea3837e30515';human=t/'human.wav';subprocess.run(['ffmpeg','-v','error','-i',str(source_human),'-ar','16000','-ac','1','-c:a','pcm_s16le',str(human)],check=True)
  specs=[
   (speech,'ordinary','clean_hint','ko',False,1,'synthetic_tts_fixture'),
   (noisy,'ordinary','ambient_hint','ko',False,1,'existing_pcm_mixture_fixture'),
   (synthetic_whisper,'whisper','unresolved','ko',False,2,'synthetic_tts_fixture'),
   (converted,'whisper','unresolved','en',False,None,'public_human_licensed'),
   (human,'ordinary','clean_hint','ko',False,3,'public_human_licensed'),
   (noise,'unresolved','noise_only_hint','unresolved',False,None,'public_environment_fixture'),
   (overlap,'ordinary','ambient_hint','ko',True,1,'existing_pcm_mixture_fixture')]
  rows=[];offset=0
  for source,mode,noise,language,o,l,fixture in specs:
   rows.append(dict(path=str(source),mode=mode,noise=noise,language=language,overlap=o,lane=l,group_confident=l is not None,start_ms=offset,fixture=fixture))
   offset+=round(len(read(source))/16)+100
  manifest=t/'manifest.json';manifest.write_text(json.dumps(rows))
  cmd=[sys.executable,str(Path(__file__).with_name('pipeline_v3.py')),'--db',str(a.db),'--feature-deps',str(a.feature_deps),'--pilot-deps',str(a.pilot_deps),'--routing-deps',str(a.routing_deps),'--normal',str(normal),'--whisper',str(synthetic_whisper.parent.parent),'--bus',str(a.bus),'--fan',str(a.fan),'--manifest',str(manifest),'--output',str(a.output)]
  if bool(a.asr_model)!=bool(a.asr_spec):raise ValueError('ASR model and spec together')
  if a.asr_model:cmd+=['--asr-model',str(a.asr_model),'--asr-spec',str(a.asr_spec)]
  subprocess.run(cmd,check=True,timeout=240)
 packets=json.loads(a.output.read_text());schema=json.loads(Path(__file__).with_name('packet.schema.json').read_text())
 assert len(packets)==7
 for q in packets:
  jsonschema.validate(q,schema)
  assert q['time']['end_ms']>=q['time']['start_ms'] and q['accepted_text'] is None and not q['automatic_commit'] and q['asr_review']['accepted'] is False
  if q['compact_token'] is not None:decode(q['compact_token'])
 assert packets[0]['group']['label']==packets[1]['group']['label']=='화자 1'
 assert packets[2]['group']['label']=='화자 2'
 assert packets[0]['candidate_search']['strategy']==packets[1]['candidate_search']['strategy']=='DOMAIN_BLIND_NOISE_MATCHED_REVIEW'
 assert packets[2]['candidate_search']['strategy']=='SYNTHETIC_WHISPER_NOISE_MATCHED_REVIEW'
 assert packets[2]['evidence']['candidate_reference']=='SYNTHETIC_WHISPER_VARIANT'
 assert packets[2]['evidence']['reference_profile_sha256']!=packets[0]['evidence']['reference_profile_sha256']
 assert packets[3]['candidate_search']['reason']=='language_unverified'
 assert packets[5]['candidate_search']['reason']=='noise_only_hint_unverified'
 assert packets[6]['candidate_search']['reason']=='overlap_unresolved' and packets[6]['group']['label']=='unresolved'
 # Avoid publishing any text from ASR as accepted, regardless of exactness.
 if a.asr_model:
  assert packets[0]['asr_review']['status'] in ('REVIEW_ONLY','EMPTY')
  assert packets[3]['asr_review']['status']=='LANGUAGE_UNVERIFIED'
 print('7/7 actual fixture packets schema/route/group/raw/acceptance integration PASS')
if __name__=='__main__':main()
