"""Pinned new CC BY3 Korean teacher sentence metadata, no audio without explicit run."""
from pathlib import Path
import argparse,gzip,hashlib,json,urllib.request,urllib.parse,urllib.error
D=Path(__file__).resolve().parent;H=lambda b:hashlib.sha256(b).hexdigest()
T='File:집에서 회사까지 어떻게 가요？.ogg'
UA='WkHush-public-speech-acquisition/1.0 (bounded CC BY3 pronunciation research)'
def main():
    if (D/'topik-source.json').exists():raise ValueError('immutable metadata checkpoint')
    q=dict(action='query',titles=T,prop='imageinfo|revisions',iiprop='url|sha1|size|extmetadata',rvprop='ids',format='json')
    u='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(q)
    with urllib.request.urlopen(urllib.request.Request(u,headers={'User-Agent':UA}),timeout=45) as r:b=r.read(1_000_001)
    if len(b)>1_000_000:raise ValueError('metadata too large')
    x=list(json.loads(b)['query']['pages'].values())[0];i=x['imageinfo'][0];m=i['extmetadata']
    if x['title']!=T or m['LicenseShortName']['value']!='CC BY 3.0' or 'masterTOPIK' not in m['Artist']['value'] or not i['url'].startswith('https://upload.wikimedia.org/') or not 1024<i['size']<200_000:
        raise ValueError('source must be exact CC BY3 masterTOPIK educational clip')
    deny=set();deny_sha=set()
    for name,want in [('prior87-source.gz','cb08a13a914ebb6c2c5a0c82ebbab880f48ea377313b4431498b4b55cf9006de'),
                     ('prior10-source.gz','ec50f820b2c6447d65e5c99bceae5be07b5ddb002cc402630532850b116a272a')]:
        z=(D/name).read_bytes()
        if H(z)!=want:raise ValueError('prior metadata pin mismatch')
        for a in json.loads(gzip.decompress(z)).values():
            deny.add(urllib.parse.unquote(a['source_url']).split('?')[0]);deny_sha.add(a['source_sha256'])
    if urllib.parse.unquote(i['url']).split('?')[0] in deny:raise ValueError('prior exact source URL duplicate; do not fetch')
    out=dict(source_title=T,source_media_id='M'+str(x['pageid']),source_revision=x['revisions'][0]['revid'],
             source_sha1=i['sha1'],bytes=i['size'],source_page=i['descriptionurl'],audio_url=i['url'],
             license='CC BY 3.0',license_url='https://creativecommons.org/licenses/by/3.0/',
             attribution='masterTOPIK, Korean transport lesson (YouTube XbsXdH7Z2_A; excerpt Wikimedia Commons)',
             mode='HUMAN_NORMAL_TEACHING_SOURCE_DESCRIBED',language='ko',source_group='masterTOPIK parent lesson, no new independent speaker',
             source_caption_hint=None,confirmed_hits=0,autoaccept=False,metadata_response_sha256=H(b),
             prior_source_url_overlap=False,prior_source_count=len(deny),prior_source_sha_deny=sorted(deny_sha))
    (D/'topik-source.json').write_text(json.dumps(out,ensure_ascii=False,indent=2)+'\n')
    print('metadata verified',out['source_media_id'],out['license'],out['bytes'],flush=True)
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',action='store_true');a=p.parse_args()
    if a.run:
        try:main()
        except urllib.error.HTTPError as e:print('STOP HTTP',e.code,'Retry-After',e.headers.get('Retry-After'));raise SystemExit(1)
    else:p.print_help()
