import urllib.request,urllib.parse,json,concurrent.futures,re,hashlib,pathlib
terms=['compiler','compile','computer','processor','memory','cache','binary','kernel','linux','unicode','glyph','rendering','font','algorithm','architecture','emulator','software','hardware','cpu','gpu','arm','x86','network','database','server','python','rust','java']
def query(term):
 params=dict(action='query',generator='search',gsrsearch=f'intitle:{term} filetype:audio',gsrnamespace=6,gsrlimit=100,prop='imageinfo',iiprop='url|sha1|extmetadata',format='json')
 req=urllib.request.Request('https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(params),headers={'User-Agent':'WKAppBot research public CC speech dataset (local evaluation)'})
 with urllib.request.urlopen(req,timeout=60) as x:d=json.load(x)
 out=[]
 for p in d.get('query',{}).get('pages',{}).values():
  title=p['title'];m=re.fullmatch(r'File:LL-Q1860 \(eng\)-(.+)-'+re.escape(term)+r'\.(wav|ogg)',title,re.I)
  if not m:continue
  i=p['imageinfo'][0];md={k:v.get('value') for k,v in i['extmetadata'].items() if k in ['LicenseShortName','LicenseUrl','Artist','ImageDescription','Credit','UsageTerms']}
  if not str(md.get('LicenseShortName','')).startswith(('CC BY','CC0')):continue
  out.append(dict(term=term,title=title,speaker=m.group(1),url=i['url'],source=i['descriptionurl'],sha1=i['sha1'],metadata=md))
 return out
rows=[];errors=[]
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
 for term,f in [(t,pool.submit(query,t)) for t in terms]:
  try:
   z=f.result();rows+=z;print(term,len(z),flush=True)
  except Exception as e:errors.append([term,type(e).__name__])
  pathlib.Path('discover.json').write_text(json.dumps(dict(rows=rows,errors=errors),ensure_ascii=False,indent=2))
print('actual',len(rows),'speakers',len({r['speaker'] for r in rows}),errors)
