import json,urllib.request,urllib.parse,hashlib,subprocess,pathlib,concurrent.futures,numpy as np,time
import rank15_core as core
P=pathlib.Path('.');H=lambda x:hashlib.sha256(x).hexdigest()
plan=json.loads((P/'pilot-plan.json').read_text());assert H((P/'pilot-plan.json').read_bytes())=='e2973c52cdc2e39c06de246b163f83a4d6ce85b7eb3535ce314b1cc8ed9c4c5a'
def acquire(r):
 url=r['url'].split('?')[0];req=urllib.request.Request(url,headers={'User-Agent':'WKAppBot research public licensed speech (local evaluation)'})
 with urllib.request.urlopen(req,timeout=45) as f:b=f.read()
 assert hashlib.sha1(b).hexdigest()==r['sha1']; assert len(b)<2_000_000
 raw=subprocess.check_output(['ffmpeg','-v','error','-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'],input=b,timeout=15)
 assert 1024<=len(raw)<=16000*2*10
 out=[]
 for rate in [1.,1.5,2.]:
  pcm=raw if rate==1. else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',f'atempo={rate}','-f','s16le','pipe:1'],input=raw,timeout=15)
  codes=core.sketch(pcm) if len(pcm)>=1024 else []
  out.append(dict(rate=rate,pcm_sha=H(pcm),pcm_samples=len(pcm)//2,codes=codes,rank_sha=H(core.pack_codes(codes)),valid=bool(core.valid_sequence(codes))))
 return dict(**r,source_sha256=H(b),source_bytes=len(b),observations=out)
checkpoint=P/'pilot-acquired.json'
prev=json.loads(checkpoint.read_text()) if checkpoint.exists() else dict(rows=[],errors=[])
rows=prev['rows'];err=prev['errors'];done={x['sha1'] for x in rows}|{next(r['sha1'] for r in plan['rows'] if r['title']==e['title']) for e in err}
todo=[r for r in plan['rows'] if r['sha1'] not in done]
stop=any(e['status']==429 for e in err)
# Two concurrent downloads; after 429 no further batch, no retry.
with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
 for a in range(0,len(todo),2):
  if stop:break
  batch=[(r,pool.submit(acquire,r)) for r in todo[a:a+2]]
  for r,f in batch:
   try:
    z=f.result();rows.append(z);print(r['term'],r['speaker_q'],r['split'],flush=True)
   except Exception as e:
    err.append(dict(title=r['title'],error=type(e).__name__,status=getattr(e,'code',None)))
    if getattr(e,'code',None)==429:stop=True
   checkpoint.write_text(json.dumps(dict(rows=rows,errors=err),ensure_ascii=False,indent=2))
  time.sleep(.35)
print('actual',len(rows),'errors',err)
