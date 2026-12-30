"""Reacquire only exact authorized current TRAIN speech. No external TEST assets."""
from pathlib import Path
import json,hashlib,urllib.request,urllib.parse,html.parser,subprocess,concurrent.futures
D=Path(__file__).resolve().parent;R=D.parent/'held-recovery'
H=lambda b:hashlib.sha256(b).hexdigest()
prior=json.loads((R/'prior.json').read_text());new=json.loads((R/'new.json').read_text())
sources={x['source']:x for x in prior['sources']+new['sources'] if x['split'] in ('TRAIN','TRAIN_HINT')}
assert set(sources)=={'fex','xous','asahi','zen','build','manufacture'}
class Links(html.parser.HTMLParser):
 def __init__(self):super().__init__();self.links=[]
 def handle_starttag(self,t,attrs):
  a=dict(attrs)
  if t=='a' and 'href'in a:self.links.append(a['href'])
URLS={
'fex':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-2079-eng-Breaking_architecture_barriers_Running_x86_games_and_apps_on_ARM_mp3.mp3',
'xous':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-1317-eng-Xous_A_Pure-Rust_Rethink_of_the_Embedded_Operating_System_mp3.mp3',
'asahi':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-1611-eng-Asahi_Linux_-_Porting_Linux_to_Apple_Silicon_mp3.mp3',
'zen':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-1729-eng-The_Angry_Path_to_Zen_AMD_Zen_Microcode_Tools_and_Insights_mp3.mp3',
'build':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-2271-eng-Building_hardware_-_easier_than_ever_-_harder_than_it_should_be_mp3.mp3',
'manufacture':'https://cdn.media.ccc.de/congress/2025/mp3/39c3-1374-eng-In-house_electronics_manufacturing_from_scratch_How_hard_can_it_be_mp3.mp3'}
def fetch(x):
 n,s=x;target=D/(n+'.mp3');links=[URLS[n]]
 subprocess.run(['curl','-fsSL','--connect-timeout','15','--max-time','100','--max-filesize','100000000',links[0],'-o',str(target)],check=True)
 assert H(target.read_bytes())==s['audio_sha'];print(n,target.stat().st_size,s['audio_sha'],flush=True)
 return dict(source=n,url=links[0],sha=s['audio_sha'],bytes=target.stat().st_size)
with concurrent.futures.ThreadPoolExecutor(max_workers=3)as e:out=list(e.map(fetch,sources.items()))
(D/'media-manifest.json').write_text(json.dumps(out,indent=2)+'\n')
