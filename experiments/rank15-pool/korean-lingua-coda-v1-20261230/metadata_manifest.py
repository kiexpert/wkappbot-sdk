import pathlib,json,hashlib,gzip,urllib.parse,re
P=pathlib.Path(__file__).resolve().parent;T=P.parent/'korean-lingua-coda-v1-transient';R=P.parent
H=lambda b:hashlib.sha256(b).hexdigest()
d=json.loads((P/'design.json').read_text());des=H((P/'design.json').read_bytes());assert des=='0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c'
m=json.loads((T/'metadata.json').read_text());s=json.loads((T/'structured.json').read_text())
old=[]
for p in [R/'public-pool-import-proof/experiments/human-rank15-candidates/20261230/source-provenance.json.gz',R/'public-pool-import-proof/experiments/human-rank15-candidates/20261230/delta-10/source-provenance.json.gz']:
 old+=list(json.load(gzip.open(p,'rt')).values())
assert len(old)==97
oldurls={urllib.parse.unquote(v['source_url']).replace('_',' ') for v in old};oldsha={v.get('source_sha1') for v in old};oldmedia={v.get('source_media_id') for v in old}
want={x['title']:x for x in d['sources']};out=[];exclude=[]
def vals(c,k):return [(x['mainsnak'].get('datavalue') or {}).get('value') for x in c.get(k,[])]
assert len(m['query']['pages'])==17
for p in m['query']['pages']:
 name=p['title'];x=want[name];i=p['imageinfo'][0];med='M'+str(p['pageid']);c=s['entities'][med].get('statements',s['entities'][med].get('claims',{}));trans=vals(c,'P9533');license=vals(c,'P275');lang=vals(c,'P407');sp=vals(c,'P10369')
 page='https://commons.wikimedia.org/wiki/'+urllib.parse.quote(name.replace(' ','_'),safe=':/()')
 ok=(i['extmetadata']['LicenseShortName']['value']=='CC0' and {'entity-type':'item','numeric-id':6938433,'id':'Q6938433'} in license and {'text':x['label'],'language':'ko'} in trans and {'entity-type':'item','numeric-id':9176,'id':'Q9176'} in lang and i['mime']=='audio/wav' and len(sp)==1)
 artist=i['extmetadata'].get('Artist',{}).get('value','');speaker=re.search(r'Speaker: <a href="//lingualibre.org/wiki/(Q[0-9]+)"',artist)
 reason=None if ok and speaker else 'license_or_transcript_or_media_mismatch'
 if urllib.parse.unquote(page).replace('_',' ') in oldurls or i['sha1'] in oldsha or med in oldmedia:reason='previous_source'
 if reason:exclude.append({'title':name,'reason':reason});continue
 out.append(dict(title=name,label=x['label'],source_group=speaker.group(1),source_record_id=sp[0],source_revision=p['revisions'][0]['revid'],source_media_id=med,source_sha1=i['sha1'],source_url=page,audio_url=i['url'],bytes=i['size'],license='CC0-1.0',attribution='Lingua Libre / Wikimedia Commons / '+x['speaker_group'],label_role='SOURCE_STRUCTURED_TRANSCRIPTION_HINT',confirmed_hits=0,autoaccept=False))
out.sort(key=lambda x:x['source_media_id'])
res=dict(design_sha=des,metadata_response_sha=H((T/'metadata.json').read_bytes()),structured_response_sha=H((T/'structured.json').read_bytes()),eligible=len(out),excluded=exclude,sources=out)
(P/'source-manifest.json').write_text(json.dumps(res,ensure_ascii=False,indent=2));print(len(out),exclude)
