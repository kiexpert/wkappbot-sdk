import pathlib,json,urllib.request,urllib.parse,hashlib
P=pathlib.Path(__file__).resolve().parent
# Fixed source category titles, chosen before audio; one batch; no retries on errors.
TITLE=[('호로조','갑옷'),('호로조','갖추다'),('호로조','걷다'),('호로조','걸다'),('호로조','굶기다'),('호로조','깁다'),('호로조','깃털'),('호로조','꿇다'),('호로조','끊다'),('호로조','끌다'),('호로조','금'),('호로조','곰'),('호로조','귀'),('호로조','꽃'),('CHK2605','가죽'),('CHK2605','공책'),('HappyMidnight','가슴'),('HappyMidnight','결국'),('HappyMidnight','길다'),('HappyMidnight','그림')]
T={f'File:LL-Q9176 (kor)-{a}-{b}.wav':(a,b) for a,b in TITLE}
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 pronunciation research)'
def get(p):
 u='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(p)
 q=urllib.request.Request(u,headers={'User-Agent':UA})
 with urllib.request.urlopen(q,timeout=45) as r:b=r.read()
 return json.loads(b),hashlib.sha256(b).hexdigest()
def main():
 d,h=get(dict(action='query',titles='|'.join(T),prop='imageinfo|revisions',iiprop='url|sha1|size|extmetadata',rvprop='ids',format='json'))
 pages=d['query']['pages'];print('metadata pages',len(pages),flush=True)
 if 'error'in d:raise RuntimeError('metadata error')
 ids=['M'+str(x['pageid'])for x in pages.values()if 'pageid'in x]
 s,sh=get(dict(action='wbgetentities',ids='|'.join(ids),props='claims',format='json'));e=s['entities']
 out=[];ex=[]
 def vals(c,p):
  return [x['mainsnak'].get('datavalue',{}).get('value')for x in c.get(p,[]) if x['mainsnak']['snaktype']=='value']
 for x in pages.values():
  title=x['title']
  if title not in T:ex.append([title,'title']);continue
  a,label=T[title];m='M'+str(x.get('pageid',''))
  try:
   i=x['imageinfo'][0];c=e[m]['statements'] if 'statements'in e[m] else e[m]['claims']
   trans=vals(c,'P9533');lang=vals(c,'P407');license=vals(c,'P275')
   assert i['extmetadata']['LicenseShortName']['value']=='CC0'
   assert any(isinstance(z,dict) and z.get('text')==label and z.get('language')=='ko'for z in trans),trans
   assert any(isinstance(z,dict)and z.get('id')=='Q9176'for z in lang),lang
   assert any(isinstance(z,dict)and z.get('id')=='Q6938433'for z in license),license
   assert i['size'] if 'size'in i else i['width']==0
   assert i['url'].startswith('https://upload.wikimedia.org/')and '.wav' in i['url']
   out.append(dict(title=title,label=label,source_media_id=m,source_revision=x['revisions'][0]['revid'],source_sha1=i['sha1'],bytes=i['size'],source_url=i['descriptionurl'],audio_url=i['url'],license='CC0-1.0',attribution='Lingua Libre / Wikimedia Commons / '+a,source_group_hint=a,label_role='SOURCE_STRUCTURED_TRANSCRIPTION_HINT',confirmed_hits=0,autoaccept=False))
  except Exception as err:ex.append([title,'metadata_mismatch',str(err)[:200]])
 z=dict(metadata_response_sha=h,structured_response_sha=sh,sources=out,excluded=ex,requested=len(T))
 (P/'source-manifest.json').write_text(json.dumps(z,ensure_ascii=False,indent=2)+'\n');print('eligible',len(out),'excluded',len(ex),flush=True)
if __name__=='__main__':
 import argparse
 p=argparse.ArgumentParser(description='Fetch bounded public CC0 source metadata (explicit research run only)')
 p.add_argument('--run',action='store_true',help='execute actual provider acquisition in a dedicated scratch copy')
 a=p.parse_args()
 if a.run:main()
 else:p.print_help()
