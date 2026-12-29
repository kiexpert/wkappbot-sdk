import sys
if len(sys.argv)==1:
    print("Usage: python get.py --run (see README)"); sys.exit(0)
if sys.argv[1:] != ["--run"]: raise SystemExit("expected --run")
"""Fetch precisely the licensed manifest's known speech recordings, never music."""
import json,hashlib,urllib.request,urllib.parse,pathlib,concurrent.futures,subprocess
D=pathlib.Path(__file__).parent; expected={r['label']:r for r in json.load(open(D/'inputs.json'))}; headers={'User-Agent':'WK-Hush research benchmark (public licensed pronunciation)'}
params={'action':'query','titles':'|'.join('File:Ko-'+c+'.ogg' for c in expected),'prop':'imageinfo','iiprop':'url|sha1|extmetadata','format':'json'}
u='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(params)
p=json.load(urllib.request.urlopen(urllib.request.Request(u,headers=headers),timeout=30))['query']['pages'];assert len(p)==len(expected)
def work(x):
 c=x['title'][8:-4];i=x['imageinfo'][0];m=i['extmetadata'];e=expected[c];assert m['LicenseShortName']['value']==e['license']=='CC BY-SA 4.0' and i['sha1']==e['sha1']
 raw=urllib.request.urlopen(urllib.request.Request(i['url'],headers=headers),timeout=30).read();assert hashlib.sha1(raw).hexdigest()==e['sha1'] and len(raw)==e['bytes'];(D/(c+'.ogg')).write_bytes(raw)
 subprocess.run(['ffmpeg','-nostdin','-v','error','-y','-i',str(D/(c+'.ogg')),'-ar','16000','-ac','1','-f','s16le',str(D/(c+'.pcm'))],check=True,timeout=20)
 return c
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex: print('Verified',sorted(ex.map(work,p.values())))
