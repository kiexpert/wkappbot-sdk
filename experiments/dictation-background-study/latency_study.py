"""Actual host stage timing for existing v3 research pipeline; no new synthesis."""
import argparse,collections,hashlib,importlib.util,json,statistics,subprocess,sys,tempfile,time
from pathlib import Path

def elapsed(fn):
 t=time.perf_counter_ns();r=fn();return r,(time.perf_counter_ns()-t)/1e6
def stats(xs):
 import numpy as np
 return dict(n=len(xs),p50_ms=round(float(np.quantile(xs,.5)),3),p95_ms=round(float(np.quantile(xs,.95)),3),min_ms=round(min(xs),3),max_ms=round(max(xs),3))
def main():
 p=argparse.ArgumentParser()
 for k in ('v3','db','normal','whisper','bus','fan','public-korean','public-whisper','asr-model','asr-spec','output'):p.add_argument('--'+k,type=Path,required=True)
 a=p.parse_args()
 source=(a.v3/'pipeline_v3.py').resolve();data=source.read_bytes()
 allowed_hashes=['264e748db589b1372eac51fe3fded9dc2209bd1a648b2298d7a99f93f62c88d3', '5d016d283f18daa8802856cf9ca648f76ca288ec0e9d3527af2136e6faf9267f']
 if hashlib.sha256(data).hexdigest() not in allowed_hashes:raise ValueError('unapproved v3 benchmark implementation')
 if 'pipeline_v3' in sys.modules:raise ValueError('unexpected preloaded pipeline module')
 spec=importlib.util.spec_from_file_location('pipeline_v3',source);v3=importlib.util.module_from_spec(spec);sys.modules['pipeline_v3']=v3;exec(compile(data,str(source),'exec'),v3.__dict__)
 _,deps_ms=elapsed(lambda:v3.configure_dependencies(a.v3/'portable-deps/feature',a.v3/'portable-deps/pilot',a.v3/'portable-deps/routing'))
 asr,asr_ms=elapsed(lambda:v3.ASRReview(a.asr_model,a.asr_spec))
 pipeline,setup_ms=elapsed(lambda:v3.Pipeline(a.db,a.normal,a.bus,a.fan,asr,a.whisper))
 import numpy as np
 from pipeline_v3 import read,write,mix,load,pack,encode,ranks
 normal=load(a.normal,'normal'); assert len(normal)==399
 whisper={r['text']:a.whisper/r['wav'] for line in (a.whisper/'whisper.jsonl').read_text().splitlines() for r in [json.loads(line)]}
 assert len(whisper)==399
 report={'method':'Actual host v3 functions timed independently and actual Pipeline.process separately on same files; timing not additive. No new audio/speech generation. Existing synthetic fixtures and public clips, optional pinned ASR local CPU. Warm one ordinary/whisper each. 24 ordinary + 12 synthetic whisper + 2 licensed public clips. Half synthetic mixed with separately offset CC0 bus/fan at 0dB (existing audio edits). No speech acceptance. No mobile timing/generalization.',
   'cold_setup_ms':{'dependency_import_and_pin':round(deps_ms,3),'asr_model_init':round(asr_ms,3),'reference_banks_and_router_init':round(setup_ms,3)},
   'dependency_pin_sha256':hashlib.sha256((a.v3/'dependency-pins.json').read_bytes()).hexdigest(),'db_sha256':v3.sha(a.db),'profile_sha256':pipeline.profile_sha,'whisper_profile_sha256':pipeline.whisper_profile_sha}
 with tempfile.TemporaryDirectory() as td:
  root=Path(td);noise={'ordinary':read(a.bus),'whisper':read(a.fan)};fixtures=[]
  for mode,count in [('ordinary',24),('whisper',12)]:
   for j,i in enumerate(np.linspace(0,398,count,dtype=int)):
    label,path=normal[i];src=path if mode=='ordinary' else whisper[label]
    if mode=='whisper':
     # Existing hash approved by pipeline bank validation above.
     pass
    hint='clean_hint'
    if j%2:
     s=read(src);n=noise[mode];offset=64000+(ord(label)*7919)%(len(n)-64000-len(s));x,_,_=mix(s,n,offset,0)
     src=root/f'{mode}-{j}.wav';write(src,x);hint='ambient_hint'
    fixtures.append((src,mode,'ko',hint,'existing_pcm_mixture_fixture' if hint=='ambient_hint' else 'synthetic_tts_fixture'))
  for src,mode,lang,suffix in [(a.public_korean,'ordinary','ko','ko'),(a.public_whisper,'whisper','en','en')]:
   dst=root/f'public-{suffix}.wav'
   assert v3.sha(src)=={'ko':'cf184350b1718d18b56580d46497afdcd39ad81e0d9362cc1ba3ea3837e30515','en':'9b39abc5ad31a6c66ccaa53d8f6e9e43872309f948ddc8619b340826061c7bcc'}[suffix]
   subprocess.run(['ffmpeg','-v','error','-i',str(src),'-ar','16000','-ac','1','-c:a','pcm_s16le',str(dst)],check=True)
   fixtures.append((dst,mode,lang,'unresolved','public_human_licensed'))
  warm={}
  for mode,src,_,hint,kind in [(m,p,l,n,k) for p,m,l,n,k in (fixtures[0],fixtures[24])]:
   packet,ms=elapsed(lambda:pipeline.process(src,0,mode,hint,'ko',fixture=kind));assert packet['accepted_text'] is None;warm[mode]=round(ms,3)
  report['first_per_mode_packet_ms']=warm
  stage=collections.defaultdict(list);by_mode=collections.defaultdict(lambda:collections.defaultdict(list));route_counts=collections.Counter()
  for i,(path,mode,lang,hint,kind) in enumerate(fixtures):
   s={}
   pcm,s['input_read']=elapsed(lambda:v3.inspect_audio(path))
   raw,s['raw_shorthand']=elapsed(lambda:v3.old_token(pcm))
   s['foreground_raw_ready']=s['input_read']+s['raw_shorthand']
   if lang=='ko' and len(pcm)<=24000:
    engine,bank=(pipeline.whisper_engine,pipeline.whisper_bank) if mode=='whisper' else (pipeline.engine,pipeline.bank)
    q,s['feature']=elapsed(lambda:engine.prepare(path))
    bits,s['compact_projection']=elapsed(lambda:pack(q))
    def candidate():
     _,ids,scores=bank.query(q,bits);return ranks(engine,ids,scores)
    candidates,s['candidate_search_and_ranks']=elapsed(candidate)
   if lang=='ko':
    q,s['asr_review']=elapsed(lambda:pipeline.asr.review(pcm,lang));assert q['accepted'] is False
   packet,s['actual_end_to_end']=elapsed(lambda:pipeline.process(path,i*5000,mode,hint,lang,fixture=kind))
   assert packet['accepted_text'] is None and packet['automatic_commit'] is False and packet['raw_shorthand']==raw
   route_counts[(packet['candidate_search']['status'],packet['asr_review']['status'])]+=1
   for k,v in s.items():stage[k].append(v);by_mode[mode][k].append(v)
  pipeline.router.close()
 report['fixture_count']=len(fixtures);report['routes']=[dict(candidate=k[0],asr=k[1],count=v) for k,v in route_counts.items()]
 report['all_stages']={k:stats(v) for k,v in stage.items()};report['by_mode']={m:{k:stats(v) for k,v in s.items()} for m,s in by_mode.items()}
 report['accepted']=0
 a.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps({'setup':report['cold_setup_ms'],'stages':report['all_stages'],'routes':report['routes']},ensure_ascii=False),flush=True)
if __name__=='__main__':main()
