import pathlib,json,hashlib,urllib.request,urllib.parse,re,collections,concurrent.futures
P=pathlib.Path(__file__).resolve().parent;T=P.parent/'korean-tech-train-v3-transient';H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());assert H((P/'design.json').read_bytes())=='b6cc35d2176d4ed560edf0bf32ca413b8a0b6f408106e759e87012c67be5b77c'
def fetch(o):
 p=T/f'rows-{o}.json'
 if not p.exists():
  url='https://datasets-server.huggingface.co/rows?'+urllib.parse.urlencode(dict(dataset=d['dataset'],config='default',split='train',offset=o,length=d['length']))
  with urllib.request.urlopen(url,timeout=80) as r:b=r.read()
  obj=json.loads(b);assert len(obj['rows'])==d['length']
  q=p.with_suffix('.tmp');q.write_bytes(b);q.replace(p)
 else: obj=json.loads(p.read_text())
 assert [x['row_idx'] for x in obj['rows']]==list(range(o,o+d['length']))
 for z in obj['rows']:
  row=z['row'];assert len(row['audio'])==1 and f"/--/{d['revision']}/--/default/train/{z['row_idx']}/" in row['audio'][0]['src']
 return obj['rows'],H(p.read_bytes())
def termmatch(s):
 words=re.findall('[가-힣]+',s);return sorted(t for t in d['terms'] if words.count(t)==1)
def main():
 prior=json.loads((P.parent/'korean-tech-train/selection-manifest.json').read_text())
 assert H((P.parent/'korean-tech-train/selection-manifest.json').read_bytes())==d['prior_selection_sha']
 prior2=json.loads((P.parent/'korean-tech-train-v2/selection-manifest.json').read_text());assert H((P.parent/'korean-tech-train-v2/selection-manifest.json').read_bytes())==d['prior_v2_selection_sha']
 oldrows={i for w in prior['windows']+prior2['windows'] for i in range(w['offset'],w['offset']+w['length'])}
 assert not oldrows & {i for o in d['offsets'] for i in range(o,o+d['length'])}
 rows=[];windows=[]
 for i in range(0,len(d['offsets']),4):
  with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
   for o,(r,h) in zip(d['offsets'][i:i+4],ex.map(fetch,d['offsets'][i:i+4])):
    rows+=r;windows.append({'offset':o,'length':len(r),'response_sha':h});print(o,len(r),flush=True)
 assert len({x['row_idx'] for x in rows})==len(rows)
 groups=collections.defaultdict(list)
 for x in rows:
  r=x['row'];terms=termmatch(r['text'])
  if terms:
   x['terms']=terms;groups[str(r['speaker_id'])].append(x)
 # Deterministic source group round robin; no recognition score influences selection.
 keys=sorted(groups,key=lambda k:H(('zeroth-source-group:'+k).encode()))
 sel=[]
 while len(sel)<d['max_clips'] and any(groups.values()):
  for k in keys:
   if groups[k]:
    sel.append(groups[k].pop(0))
    if len(sel)>=d['max_clips']:break
 def public(x):
  r=x['row'];return {'row_idx':x['row_idx'],'source_id_sha':H(r['id'].encode()),'source_group_sha':H(('zeroth-source-group:'+str(r['speaker_id'])).encode()),'transcript_sha':H(r['text'].encode()),'eligible_terms':x['terms']}
 manifest={'design_sha':H((P/'design.json').read_bytes()),'windows':windows,'rows_examined':len(rows),'selected_rows':len(sel),'selected_groups':len({r['row']['speaker_id'] for r in sel}),'selection':[public(x) for x in sel]}
 (T/'selected-private.json').write_text(json.dumps(sel,ensure_ascii=False,indent=2))
 (P/'selection-manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2))
 print(json.dumps({k:v for k,v in manifest.items() if k not in ('selection','windows')},ensure_ascii=False),flush=True)
if __name__=='__main__':main()
