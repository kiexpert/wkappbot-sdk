"""Bounded licensed ordinary Korean source metadata; no audio or network without --run."""
from pathlib import Path
import argparse,hashlib,json,urllib.request,urllib.parse,urllib.error
D=Path(__file__).resolve().parent
H=lambda b:hashlib.sha256(b).hexdigest()
TITLE=['가을','가루','가르치다','고기','게우다','구부러지다','까다','깔다','깨다','꼬리','끓다','나비']
T={f'File:LL-Q9176 (kor)-호로조-{word}.wav':word for word in TITLE}
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 pronunciation research)'
def get(params):
    url='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(params)
    with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':UA}),timeout=45) as r:
        b=r.read(3_000_001)
        if len(b)>3_000_000:raise ValueError('metadata too large')
    return json.loads(b),H(b)
def check(ok,msg):
    if not ok:raise ValueError(msg)
def vals(c,p):
    return [x['mainsnak'].get('datavalue',{}).get('value') for x in c.get(p,[]) if x['mainsnak']['snaktype']=='value']
def main():
    # Metadata query only, then structured facts; no retries or alternate endpoint.
    d,h=get(dict(action='query',titles='|'.join(T),prop='imageinfo|revisions',iiprop='url|sha1|size|extmetadata',rvprop='ids',format='json'))
    check('error' not in d,'metadata error')
    pages=d['query']['pages'];ids=['M'+str(x['pageid']) for x in pages.values() if 'pageid' in x]
    print('metadata pages',len(pages),flush=True)
    s,sh=get(dict(action='wbgetentities',ids='|'.join(ids),props='claims',format='json'));check('error' not in s,'structured metadata error')
    e=s['entities'];out=[];ex=[];records=[];groups=[]
    # Exact prior artist string digest tied to Lingua record group Q1357738.
    known_artist='9db6f0da8d72a0b690f5e892ec25e998b1840a4db614dd4fc0acde9192d946b5'
    for x in pages.values():
        title=x['title'];mid='M'+str(x.get('pageid',''))
        if title not in T:ex.append([title,'title']);continue
        label=T[title]
        try:
            i=x['imageinfo'][0];c=e[mid].get('statements',e[mid].get('claims',{}))
            trans=vals(c,'P9533');lang=vals(c,'P407');license=vals(c,'P275');rec=vals(c,'P10369')
            check(i['extmetadata']['LicenseShortName']['value']=='CC0','not CC0')
            check(any(isinstance(v,dict) and v.get('text')==label and v.get('language')=='ko' for v in trans),'transcript mismatch')
            check(any(isinstance(v,dict) and v.get('id')=='Q9176' for v in lang),'language mismatch')
            check(any(isinstance(v,dict) and v.get('id')=='Q6938433' for v in license),'structured license')
            check(i['url'].startswith('https://upload.wikimedia.org/') and '.wav' in i['url'] and 1024<i['size']<1_000_000,'media mismatch')
            # P10369 is the record identifier, not speaker. Prior identical Artist HTML establishes same contributor group.
            rid=[v.get('id') if isinstance(v,dict) else v for v in rec]
            check(len(rid)==1 and isinstance(rid[0],str) and rid[0].startswith('Q') and rid[0]!='Q1357738','record id')
            artist=i['extmetadata']['Artist']['value'];artist_sha=H(artist.encode())
            check(artist_sha==known_artist,'unverified artist group')
            out.append(dict(title=title,label=label,source_media_id=mid,source_revision=x['revisions'][0]['revid'],source_sha1=i['sha1'],bytes=i['size'],source_url=i['descriptionurl'],audio_url=i['url'],license='CC0-1.0',attribution='Lingua Libre / Wikimedia Commons / 호로조',source_group_hint='호로조',label_role='SOURCE_STRUCTURED_TRANSCRIPTION_HINT',confirmed_hits=0,autoaccept=False))
            records.append(dict(source_media_id=mid,record_id=rid[0]));groups.append(dict(source_media_id=mid,speaker_group='Q1357738',artist_sha=artist_sha))
        except (KeyError,IndexError,TypeError,ValueError) as err:ex.append([title,str(err)[:120]])
    for name,obj in [('source-manifest.json',dict(metadata_response_sha=h,structured_response_sha=sh,sources=out,excluded=ex,requested=len(T))),
                     ('record-id-proof.json',dict(response_sha=sh,records=records)),('speaker-group-proof.json',dict(response_sha=h,sources=groups))]:
        (D/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n')
    print('eligible',len(out),'excluded',ex,flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:
        try:main()
        except urllib.error.HTTPError as e:print('STOP HTTP',e.code,'Retry-After',e.headers.get('Retry-After'));raise SystemExit(1)
    else:p.print_help()
