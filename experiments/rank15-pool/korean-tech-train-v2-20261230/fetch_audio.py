import json,pathlib,hashlib,urllib.request,concurrent.futures
P=pathlib.Path(__file__).resolve().parent;T=P.parent/'korean-tech-train-v2-transient';H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());z=json.loads((T/'selected-private.json').read_text());pub=json.loads((P/'selection-manifest.json').read_text())['selection']
def one(a):
 x,b=a;i=x['row_idx'];r=x['row'];u=r['audio'][0]['src'];p=T/f'audio-{i}.flac'
 assert f"/--/{d['revision']}/--/default/train/{i}/" in u
 if not p.exists():
  with urllib.request.urlopen(u,timeout=45) as z:src=z.read()
  assert src[:4]==b'fLaC';q=p.with_suffix('.tmp');q.write_bytes(src);q.replace(p)
 else:src=p.read_bytes()
 print(i,len(src),H(src),flush=True);return {'row_idx':i,'source_sha':H(src),'bytes':len(src)}
out=[]
for i in range(0,len(z),4):
 with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:out+=list(ex.map(one,list(zip(z[i:i+4],pub[i:i+4]))))
(P/'audio-acquisition.json').write_text(json.dumps(out,indent=2))
