"""Fetch only pinned bounded public conference prefixes; reject whole-object replies."""
import pathlib,urllib.request,hashlib,subprocess,re,concurrent.futures,json
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def fetch(item):
 name,s=item;d=pathlib.Path('assets')/name;d.mkdir(parents=True,exist_ok=True)
 if any(d.iterdir()):raise FileExistsError(d)
 m=re.fullmatch(r'bytes 0-(\d+)/(\d+)',s['range']);assert m
 n=int(m[1])+1;assert n<int(m[2]) and n<=9*1024*1024
 req=urllib.request.Request(s['url'],headers={'Range':f'bytes=0-{n-1}','Accept-Encoding':'identity'})
 with urllib.request.urlopen(req,timeout=45) as r:
  assert r.status==206 and r.headers['Content-Range']==s['range'];b=r.read(n+1);assert len(b)==n
  (d/'prefix.webm').write_bytes(b)
 with urllib.request.urlopen(s['vtt'],timeout=30) as r:
  b=r.read(500001);assert len(b)<=500000 and b.startswith(b'WEBVTT');(d/'captions.vtt').write_bytes(b)
 assert sha(d/'prefix.webm')==s['sha']['prefix.webm'] and sha(d/'captions.vtt')==s['sha']['captions.vtt']
 subprocess.run(['ffmpeg','-nostdin','-hide_banner','-loglevel','error','-i',str(d/'prefix.webm'),'-ss',str(s['start_s']),'-t',str(s['end_s']-s['start_s']),'-vn','-ac','1','-ar','16000','-c:a','pcm_f32le',str(d/'clip.wav')],check=True)
 assert sha(d/'clip.wav')==s['sha']['clip.wav']
if __name__=='__main__':
 with concurrent.futures.ThreadPoolExecutor(max_workers=2) as ex:list(ex.map(fetch,json.loads(pathlib.Path('manifest.json').read_text()).items()))
