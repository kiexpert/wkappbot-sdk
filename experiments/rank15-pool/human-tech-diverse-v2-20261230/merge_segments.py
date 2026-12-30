import pathlib,json,hashlib
P=pathlib.Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
a=json.loads((P/'amendment.json').read_text());d=json.loads((P/'design.json').read_text())
prior=P.parent/'tech-align-review/aligned-hints.json';assert H(prior.read_bytes())==d['prior_receipt_sha']
o=json.loads(prior.read_text())
for x in o['hints']+o['sources']:
 x['previous_split']=x['split'];x['split']='TRAIN'
for name in ('zen','wifi'):
 for off in a['segments']:
  f=P/'segments'/f'{name}-{off}.json';q=json.loads(f.read_text());assert q['amendment_sha']==H((P/'amendment.json').read_bytes()) and q['model_sha']==o['model_sha']
  assert q['source']['source']==name and q['source']['segment_offset']==off and q['source']['excerpt_samples']==1920000
  assert all(x['source']==name and off*1000<=x['start_ms']<x['end_ms']<=(off+120)*1000 for x in q['hints'])
  q['source']['checkpoint_sha']=H(f.read_bytes())
  o['sources'].append(q['source']);o['hints']+=q['hints']
o['amendment_sha']=H((P/'amendment.json').read_bytes());o['design_sha']=H((P/'design.json').read_bytes())
assert len({(x['source'],x['start_ms'],x['end_ms']) for x in o['hints']})==len(o['hints'])
(P/'aligned-hints.json').write_text(json.dumps(o,indent=2))
print([(x['source'],x.get('segment_offset'),x['hint_count']) for x in o['sources']])
