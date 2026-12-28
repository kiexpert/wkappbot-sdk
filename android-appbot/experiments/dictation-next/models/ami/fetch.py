import sys
if __name__ == '__main__':
    if not (len(sys.argv)>1 and sys.argv[1]=='--run'):
        print('Usage: python SCRIPT --run [arguments]')
        raise SystemExit(0 if len(sys.argv)==1 or sys.argv[1] in ('--help','-h') else 2)
    del sys.argv[1]
from pathlib import Path
import zipfile, xml.etree.ElementTree as ET, numpy as np, hashlib, urllib.request, concurrent.futures, json, struct
ROOT=Path("cache"); FS=16000
BASE="https://groups.inf.ed.ac.uk/ami/AMICorpusMirror/amicorpus/ES2008a/audio/"
def sha(b):return hashlib.sha256(b).hexdigest()
def ann():
 z=zipfile.ZipFile(ROOT/"manual.zip");y=np.zeros((5216,4),bool)
 assert sha((ROOT/"manual.zip").read_bytes())=="b56e5babb2496b8795deeeda7e71178d7fbc9963f94276cf2a3f4b56ebbc9f9d"
 for j,k in enumerate("ABCD"):
  for w in ET.fromstring(z.read(f"words/ES2008a.{k}.words.xml")).iter("w"):
   try:a,b=float(w.attrib["starttime"]),float(w.attrib["endtime"])
   except (KeyError,ValueError):continue
   if b>a:y[max(0,int(a*5)):min(len(y),int(np.ceil(b*5))),j]=True
 return y
def get(ch,a,b):
 url=BASE+f"ES2008a.Array1-{ch:02}.wav";r=urllib.request.Request(url,headers={"Range":f"bytes={a}-{b}"})
 with urllib.request.urlopen(r,timeout=25) as f:
  assert f.status==206 and f.headers["Content-Range"]==f"bytes {a}-{b}/33387564"
  x=f.read(b-a+2);assert len(x)==b-a+1
 return x
def verified_range(task,pin,x):
 i,ch,a,b=task;entry=dict(span=i,ch=ch,start=a,end=b,sha256=sha(x),bytes=len(x))
 if entry!=pin:raise ValueError("Public range changed; refusing to write mismatched input")
 return entry
def main():
 y=ann(); calibration=[]
 for j in range(4):
  solo=y[:,j]&(y.sum(1)==1); spans=range(0,360-12,1)
  a=max((i for i in spans if i+12<=240 or i>=300),key=lambda i:(solo[i*5:(i+12)*5].sum(),-i))
  calibration.append([a,a+12])
 spans=calibration+[[240,300],[780,840]]
 expected=json.loads(Path("inputs.json").read_text())
 if expected['meeting']!='ES2008a' or expected['calibration']!=calibration or expected['test']!=spans[4:]:
  raise ValueError("Annotated spans changed; stop rather than replacing pins")
 pins={(e['span'],e['ch']):e for e in expected['entries']}
 for ch in [1,2]:
  h=get(ch,0,43);assert h[:4]==b"RIFF" and h[8:16]==b"WAVEfmt " and h[36:40]==b"data" and struct.unpack_from("<HHIIHH",h,20)==(1,1,16000,32000,2,16)
 def download(task):
  i,ch,a,b=task;x=get(ch,44+a*32000,43+b*32000);entry=verified_range(task,pins.get((i,ch)),x)
  p=ROOT/f"span{i}-ch{ch}.pcm";p.write_bytes(x);return entry
 jobs=[(i,ch,a,b) for i,(a,b) in enumerate(spans) for ch in (1,2)]
 with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool: entries=list(pool.map(download,jobs))
 if dict(meeting="ES2008a",calibration=calibration,test=spans[4:],entries=entries)!=expected:raise ValueError("Public inputs changed")
 print(calibration,spans[4:],len(entries))
if __name__=="__main__":main()
