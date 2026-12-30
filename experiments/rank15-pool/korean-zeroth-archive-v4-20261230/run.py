import pathlib,json,hashlib,urllib.request,urllib.parse,urllib.error,re,subprocess,time,sys
H=lambda b:hashlib.sha256(b).hexdigest()
def out(name,obj): (P/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2,sort_keys=True)+'\n')
def fetch(url,cap):
 with urllib.request.urlopen(url,timeout=60) as r:
  b=r.read(cap+1)
  if len(b)>cap:raise RuntimeError('provider payload limit')
  return b
def ff(b,cmd):
 return subprocess.run(['ffmpeg','-nostdin','-v','error']+cmd,input=b,capture_output=True,check=True,timeout=30).stdout
def main():
 global receipts
 assert D['split']=='train' and D['offset']==14400 and D['length']==100
 assert not set(range(D['offset'],D['offset']+100)) & {i for w in deny['windows'] for i in range(w['offset'],w['offset']+w['length'])}
 u='https://datasets-server.huggingface.co/rows?'+urllib.parse.urlencode(dict(dataset=D['dataset'],config='default',split='train',offset=D['offset'],length=D['length']))
 b=fetch(u,16*1024*1024);raw=json.loads(b)
 rows=raw['rows']; assert [x['row_idx'] for x in rows]==list(range(14400,14500))
 eligible=[];denied=0
 for x in rows:
  r=x['row'];i=x['row_idx'];g=H(('zeroth-source-group:'+str(r['speaker_id'])).encode());sid=H(r['id'].encode())
  assert len(r['audio'])==1 and f"/--/{D['revision']}/--/default/train/{i}/" in r['audio'][0]['src']
  if g in deny['prior_groups'] or sid in deny['source_ids']:denied+=1;continue
  words=re.findall('[가-힣]+',r['text']);terms=[t for t in D['terms'] if words.count(t)==1]
  if not terms:continue
  eligible.append((x,g,sid,len(terms)))
 selected=[];groups=set()
 for x,g,sid,n in sorted(eligible,key=lambda z:z[2]):
  if g in groups:continue
  groups.add(g);selected.append((x,g,sid,n))
  if len(selected)==D['maximumClips']:break
 manifest={'design_sha':des,'deny_sha':denysha,'response_sha':H(b),'metadata_rows':100,'denied_prior_rows':denied,'eligible_rows':len(eligible),'selection':[dict(row_idx=x['row_idx'],source_group_sha=g,source_id_sha=sid,transcript_sha=H(x['row']['text'].encode()),technical_term_count=n) for x,g,sid,n in selected]}
 out('selection.json',manifest)
 msh=H((P/'selection.json').read_bytes())
 print('metadata rows',len(rows),'prior denied',denied,'eligible',len(eligible),'selected',len(selected),flush=True)
 for x,g,sid,n in selected:
  time.sleep(2)
  r=x['row'];i=x['row_idx'];src=fetch(r['audio'][0]['src'],32*1024*1024)
  assert src[:4]==b'fLaC'
  sh=H(src)
  if sh in deny['source_shas']:print('duplicate source refused',i,flush=True);continue
  pcm=ff(src,['-i','pipe:0','-ar','16000','-ac','1','-f','s16le','pipe:1'])
  ph=H(pcm)
  if ph in deny['pcm_shas']:print('duplicate PCM refused',i,flush=True);continue
  assert len(pcm)>=1024 and len(pcm)%2==0
  obs=[]
  for rate,recipe in [(1,''),(1.5,'atempo=1.5'),(2,'atempo=2'),(3,'atempo=1.5,atempo=2')]:
   q=pcm if rate==1 else ff(pcm,['-f','s16le','-ar','16000','-ac','1','-i','pipe:0','-af',recipe,'-f','s16le','pipe:1'])
   codes=rank.sketch(q)
   if not rank.valid_sequence(codes):continue
   obs.append({'rate_requested':rate,'rate_observed':len(pcm)/len(q),'sample_count':len(q)//2,'pcm_sha':H(q),'rank_sha':H(rank.pack_codes(codes)),'codes':codes,'recipe':recipe or 'identity','dependent_variant':rate!=1})
  row={'source_row':i,'source_sha':sh,'source_id_sha':sid,'source_group_sha':g,'transcript_sha':H(r['text'].encode()),'source_revision':D['revision'],'source_pcm_sha':ph,'samples':len(pcm)//2,'source_url':D['mirror'],'license':D['license'],'attribution':D['authors'],'mode':'HUMAN_NORMAL_READ','noise':'UNMEASURED','label_role':'WHOLE_UTTERANCE_ARCHIVE_ONLY_UNALIGNED','label':None,'confirmed_hits':0,'confirmed':False,'auto_accept':False,'training_eligible':False,'lexical_join_eligible':False,'observations':obs}
  receipts.append(row)
  out('receipts.json',{'design_sha':des,'selection_sha':msh,'receipts':receipts})
  print('actual new public clip',i,'rates',len(obs),flush=True)
def cli(argv):
 usage="Usage: python run.py --run  (explicit single-shot public acquisition; no arguments is help only)"
 if argv != ['--run']:
  help_only=not argv or argv in (['--help'],['-h'])
  print(usage,file=sys.stdout if help_only else sys.stderr)
  return 0 if help_only else 2
 # The generic Windows script self-test invokes scripts with no arguments.
 # Only explicit --run may import the extractor, read inputs or contact provider.
 global rank,P,D,deny,des,denysha,receipts
 import rank15_core as rank
 P=pathlib.Path(__file__).resolve().parent
 D=json.loads((P/'design.json').read_text())
 deny=json.loads((P/'deny.json').read_text())
 des=H((P/'design.json').read_bytes())
 denysha=H((P/'deny.json').read_bytes())
 receipts=[]
 try:
  main()
  out('status.json',{'status':'COMPLETE','actual_sources':len(receipts),'actual_rates':sum(len(x['observations']) for x in receipts),'confirmed_hits':0,'raw_retained':False})
 except urllib.error.HTTPError as e:
  out('status.json',{'status':'PROVIDER_STOP_'+str(e.code),'actual_sources':len(receipts),'actual_rates':sum(len(x['observations']) for x in receipts),'confirmed_hits':0,'raw_retained':False})
  print('provider HTTP',e.code,'stop no alternate',flush=True)
 except Exception as e:
  out('status.json',{'status':'STOP_'+type(e).__name__,'actual_sources':len(receipts),'actual_rates':sum(len(x['observations']) for x in receipts),'confirmed_hits':0,'raw_retained':False})
  print('stop',type(e).__name__,flush=True)
 return 0
if __name__=='__main__':
 sys.exit(cli(sys.argv[1:]))
