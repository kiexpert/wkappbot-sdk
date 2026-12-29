"""Exact Pickle pool-compatible append manifest; no DB creation or mutation."""
import argparse,hashlib,json,pathlib,struct,subprocess,sys
if len(sys.argv)==1:
    print('Usage: prepare_pool_append.py --run --output /path/to/new.jsonl');sys.exit(0)
import numpy as np
p=argparse.ArgumentParser();p.add_argument('--run',action='store_true',required=True);p.add_argument('--output',required=True,type=pathlib.Path);args=p.parse_args();D=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(D.parent/'rank15-expansion'));import rank15_core as c
metadata={x['label']:x for x in json.loads((D/'inputs.json').read_text())};filters={1.:None,1.25:'atempo=1.25',1.5:'atempo=1.5',2.:'atempo=2',3.:'atempo=1.5,atempo=2'}
def noise_tag(raw):
 # Operational recording-floor proxy, not a verified clean/noisy annotation.
 x=np.frombuffer(raw,dtype='<i2').astype(np.float64);n=len(x)//320
 if n<5:return 'noisy',None
 energy=np.sqrt(np.mean(x[:n*320].reshape(n,320)**2,1));hi=float(np.percentile(energy,90));lo=max(1.,float(np.percentile(energy,10)))
 db=20*np.log10(max(1.,hi)/lo);return ('clean' if db>=30 else 'noisy'),round(float(db),4)
def sha(b):return hashlib.sha256(b).hexdigest()
rows=[]
for label,m in sorted(metadata.items()):
 original=(D/(label+'.ogg')).read_bytes();assert hashlib.sha1(original).hexdigest()==m['sha1'];raw=(D/(label+'.pcm')).read_bytes();noise,snr=noise_tag(raw)
 for ordinal,(rate,flt) in enumerate(filters.items(),1):
  pcm=raw if flt is None else subprocess.check_output(['ffmpeg','-v','error','-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',flt,'-f','s16le','pipe:1'],input=raw,timeout=15)
  codes=c.sketch(pcm)
  if not c.valid_sequence(codes):raise ValueError('invalid candidate sequence')
  blob=c.pack_codes(codes);fh=sha(blob);rate_str=str(int(rate)) if rate.is_integer() else str(rate);stretch='none' if rate==1. else 'atempo';origin='COMMONS_HAPPY_MIDNIGHT_SHA1_'+m['sha1'];role='reference_candidate' if rate in (1.,1.25,2.) else 'speed_query_same_recording';identity=sha('\x1f'.join(map(str,['ko',label,'normal',noise,rate_str,stretch,fh,origin,ordinal])).encode());tags=['무노이즈' if noise=='clean' else '잡음포함','noise_proxy_not_verified','human','수집','미검증','source_filename_label',role,'CC-BY-SA-4.0'];extra={'auto_accept':0,'verified_lexical_hits':None,'scope':'HUMAN_FILENAME_LABEL_NOT_INDEPENDENT_ASR_GOLD','role':role,'source_url':m['source'],'source_sha1':m['sha1'],'source_family':m['sha1'],'author_group':'HappyMidnight','source_license':m['license'],'noise_proxy_p90_p10_db':snr,'noise_status':'estimated_not_verified','rate_recipe':flt}
  rows.append(dict(sha256=identity,lang='ko',label=label,codepoint=ord(label),mode='normal',noise=noise,speed=rate,stretch_kind=stretch,source='wikimedia-commons-human',synth_ver='none-human-recording',round='wkhush-human-20261229',tags=json.dumps(tags,ensure_ascii=False,separators=(',',':')),frames_blob_hex=blob.hex(),origin=origin,origin_row=ordinal,code_count=len(codes),frames_sha256=fh,pcm_sha256=sha(pcm),rate_requested=rate,rate_observed=len(raw)/len(pcm),canonical_id=0,extra=json.dumps(extra,ensure_ascii=False,separators=(',',':'))))
if len(rows)!=100 or len({r['sha256'] for r in rows})!=100:raise ValueError('unexpected record count or duplicate')
with args.output.open('x',encoding='utf-8') as f:
 for r in rows:f.write(json.dumps(r,ensure_ascii=False,separators=(',',':'))+'\n')
print('ready',len(rows),'clean proxy',sum(r['noise']=='clean' for r in rows),'noisy proxy',sum(r['noise']=='noisy' for r in rows),'sha256',sha(args.output.read_bytes()))
