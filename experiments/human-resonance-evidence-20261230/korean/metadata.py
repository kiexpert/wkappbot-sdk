"""Bounded public Korean spoken-sentence metadata; explicit --run only."""
from pathlib import Path
import argparse,hashlib,json,urllib.request,urllib.parse,urllib.error
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
PHRASES=['같이 갈 수 있나요?','그리고 어디 갈 거예요?','나이가 어떻게 되세요?','그를 담당한 의사들은 업무 일정을 좀 줄이라고 그에게 말했다.']
T={f'File:LL-Q9176 (kor)-HappyMidnight-{p}.wav' for p in PHRASES}
UA='WkHush-public-speech-acquisition/1.0 (bounded CC0 Korean speech research)'
def main():
    if (D/'source-manifest.json').exists():raise ValueError('new metadata checkpoint only')
    q=dict(action='query',titles='|'.join(sorted(T)),prop='imageinfo|revisions',iiprop='url|sha1|size|extmetadata',rvprop='ids',format='json')
    u='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(q)
    with urllib.request.urlopen(urllib.request.Request(u,headers={'User-Agent':UA}),timeout=45) as r:
        b=r.read(3_000_001)
    if len(b)>3_000_000:raise ValueError('metadata too large')
    d=json.loads(b);out=[];ex=[]
    if 'error'in d:raise ValueError('metadata error')
    for x in d['query']['pages'].values():
        title=x['title']
        try:
            i=x['imageinfo'][0];meta=i['extmetadata']
            if title not in T or meta['LicenseShortName']['value']!='CC0' or not i['url'].startswith('https://upload.wikimedia.org/') or '.wav' not in i['url'] or not 1024<i['size']<1_000_000:raise ValueError('source metadata mismatch')
            artist=meta['Artist']['value']
            out.append(dict(title=title,source_media_id='M'+str(x['pageid']),source_revision=x['revisions'][0]['revid'],
                       source_sha1=i['sha1'],bytes=i['size'],source_url=i['descriptionurl'],audio_url=i['url'],
                       artist_sha256=H(artist.encode()),license='CC0-1.0',license_url='https://creativecommons.org/publicdomain/zero/1.0/',
                       attribution='Lingua Libre / Wikimedia Commons / HappyMidnight',
                       source_group='Commons contributor alias HappyMidnight; not independently established speaker ID',
                       language='ko',mode='SOURCE_DESCRIBED_ORDINARY_HUMAN_SPEECH',
                       lexical_label=None,source_role='SOURCE_CAPTION_HINT_ONLY',confirmed_hits=0,autoaccept=False))
        except (KeyError,IndexError,TypeError,ValueError) as err:ex.append([title,str(err)[:100]])
    z=dict(metadata_response_sha256=H(b),requested=len(T),eligible=len(out),sources=out,excluded=ex,
           no_verified_label=True,no_room_geometry=True)
    (D/'source-manifest.json').write_text(json.dumps(z,ensure_ascii=False,indent=2)+'\n')
    print('eligible',len(out),'excluded',ex,flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:
        try:main()
        except urllib.error.HTTPError as e:print('STOP HTTP',e.code,'Retry-After',e.headers.get('Retry-After'));raise SystemExit(1)
    else:p.print_help()
