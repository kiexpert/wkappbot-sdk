from pathlib import Path
import hashlib,json,gzip,subprocess,urllib.request,urllib.error,collections,base64
import rank15_core as r
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 pronunciation research)'
def deny():
 source=set();sha1=set();mid=set();pcm=set();frames=set();n=0;files=[]
 for p in ('prior87','prior10'):
  m=json.loads((D/p/'manifest.json').read_text());s=D/p/m['source_manifest_file'];assert H(s.read_bytes())==m['source_manifest_gzip_sha256']
  a=json.load(gzip.open(s));assert len(a)==m['source_entries']
  files.append(dict(name=p+'/'+s.name,sha=H(s.read_bytes())))
  for x in a.values():
   source.add(x['source_sha256']);sha1.add(x.get('source_sha1'));mid.add(x.get('source_media_id'))
  for x in m['parts']:
   f=D/p/x['file'];assert H(f.read_bytes())==x['sha256'];files.append(dict(name=p+'/'+f.name,sha=x['sha256']))
   obs=[json.loads(z)for z in gzip.open(f)];assert len(obs)==x['rows'];n+=len(obs)
   for z in obs:
    assert H(base64.b64decode(z['frames_base64']))==z['frames_sha256'];frames.add(z['frames_sha256'])
    pcm.update(z.get(k)for k in ('pcm_sha256','source_pcm_sha256','source_variant_sha256'))
 assert n==2328 and len(source)==96
 f=D/'prior11/candidates.json';z=json.loads(f.read_text());assert len(z['sources'])==11;files.append(dict(name='prior11/candidates.json',sha=H(f.read_bytes())))
 for x in z['sources']:
  s=x['source'];source.add(s['source_sha']);sha1.add(s['source_sha1']);mid.add(s['source_media_id']);pcm.add(s['pcm_sha'])
  for o in x['observations']:
   n+=1;assert H(r.pack_codes(o['codes']))==o['rank_sha'];frames.add(o['rank_sha']);pcm.add(o['pcm_sha'])
 assert len(source)==107 and n==2372
 return source,sha1,mid,pcm,frames,files
def ff(*a,input):return subprocess.run(['ffmpeg','-nostdin','-v','error',*a],input=input,capture_output=True,check=True,timeout=40).stdout
def main():
 source,sha1,mid,pcm,frames,files=deny()
 m=json.loads((D/'source-manifest.json').read_text());assert len(m['sources'])==14
 s0=set(source);p0=set(pcm);f0=set(frames);out=[];excluded=list(m['excluded']);errors=[];actual=0;novel=0
 def save():
  valid=[o for x in out for o in x['observations']if o['valid']]
  eligible=[o for o in valid if o['candidate_eligible']]
  z=dict(scope='HUMAN_NORMAL_ISOLATED, not whisper; source label advisory, no confirmed',prior_receipts=files,requested_metadata=m['requested'],metadata_eligible=len(m['sources']),prior_source_entries=108,prior_unique_source_hashes=107,prior_observation_count=2372,actual_source_clips=actual,completed_source_novel=len(out),actual_observations=sum(len(x['observations'])for x in out),valid=len(valid),eligible=len(eligible),confirmed_hits=0,autoaccept=False,excluded=excluded,errors=errors,sources=out)
  p=D/'candidates.json';q=p.with_suffix('.tmp');q.write_text(json.dumps(z,ensure_ascii=False,indent=2)+'\n');q.replace(p)
  agg=dict(actual_source_clips=actual,novel_source_clips=len(out),source_groups=len({x['source']['source_group_hint']for x in out}),actual_seconds=sum(x['source']['samples']for x in out)/16000,labels=len({x['source']['label']for x in out}),actual_observations=z['actual_observations'],valid=len(valid),eligible=len(eligible),distinct_new_pcm=len({o['pcm_sha']for o in eligible}),distinct_new_rank=len({o['rank_sha']for o in eligible}),positions=sum(len(o['codes'])for o in eligible),source_duplicates=sum(1 for x in excluded if x[1]=='prior_source_duplicate'),metadata_excluded=len(m['excluded']),errors=errors,prior_source_entries=108,prior_unique_source_hashes=107,prior_observation_count=2372,prior_deny_pcm_count=len(p0-{None}),prior_deny_frames_count=len(f0),confirmed_hits=0,lexical_score=None,candidate_sha=H(p.read_bytes()))
  (D/'aggregate.json').write_text(json.dumps(agg,indent=2)+'\n')
 for s in m['sources']:
  if s['source_sha1']in sha1 or s['source_media_id']in mid:excluded.append([s['title'],'prior_source_duplicate']);save();continue
  try:
   with urllib.request.urlopen(urllib.request.Request(s['audio_url'],headers={'User-Agent':UA}),timeout=45)as z:src=z.read(s['bytes']+1)
   assert len(src)==s['bytes'] and hashlib.sha1(src).hexdigest()==s['source_sha1']and src[:4]==b'RIFF'
   actual+=1;sh=H(src);p=ff('-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1',input=src);ph=H(p)
   if sh in source or ph in pcm:excluded.append([s['title'],'prior_source_duplicate']);save();continue
   assert len(p)>1024
   obs=[]
   for rate in (1,1.5,2,3):
    recipe=None if rate==1 else 'atempo=1.5,atempo=2'if rate==3 else f'atempo={rate}'
    q=p if recipe is None else ff('-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1',input=p)
    codes=r.sketch(q)if len(q)>=1024 else [];qsha=H(q);rh=H(r.pack_codes(codes));v=bool(r.valid_sequence(codes));dup=qsha in pcm or rh in frames
    obs.append(dict(rate=rate,recipe=recipe,samples=len(q)//2,pcm_sha=qsha,rank_sha=rh,codes=codes,valid=v,candidate_eligible=v and not dup,duplicate_exact_pcm_or_rank=dup,confirmed_hits=0,autoaccept=False,standard=False))
    if v:frames.add(rh)
    pcm.add(qsha)
   out.append(dict(source=s|dict(source_sha=sh,pcm_sha=ph,samples=len(p)//2,mode='HUMAN_NORMAL_ISOLATED',noise='UNMEASURED',role='ARCHIVE_ONLY_SOURCE_LABEL_HINT'),observations=obs))
   source.add(sh);sha1.add(s['source_sha1']);mid.add(s['source_media_id']);pcm.add(ph);save();print('verified',s['source_media_id'],len(out),flush=True)
  except urllib.error.HTTPError as e:
   errors.append(dict(type='HTTPError',status=e.code));save();print('STOP provider error',e.code,flush=True);break
  except Exception as e:
   errors.append(dict(type=type(e).__name__));save();print('STOP exact acquisition/validation error',type(e).__name__,flush=True);break
 save();print((D/'aggregate.json').read_text(),flush=True)
if __name__=='__main__':
 import argparse
 p=argparse.ArgumentParser(description='Reacquire and verify authorized public CC0 source recordings into RAM (explicit research run only)')
 p.add_argument('--run',action='store_true',help='execute actual provider acquisition in a dedicated scratch copy')
 a=p.parse_args()
 if a.run:main()
 else:p.print_help()
