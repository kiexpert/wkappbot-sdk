import sys as _sys
from pathlib import Path as _Path
if __name__ == '__main__':
    if len(_sys.argv) != 2 or _sys.argv[1] != '--run':
        print('Usage: python SCRIPT --run (isolated scratch copy; public fixtures only)')
        raise SystemExit(0 if len(_sys.argv) == 1 or _sys.argv[1] in ('-h', '--help') else 2)
    if any((parent / '.git').is_file() or (parent / '.git' / 'HEAD').is_file()
           for parent in _Path(__file__).resolve().parents):
        print('Refusing to run in a Git checkout; copy the experiment to scratch first.')
        raise SystemExit(2)

import json,re,unicodedata,pathlib
P=pathlib.Path(__file__).resolve().parent
ref={x['id']:x['ref'] for x in json.loads((P/'refs.json').read_text())}
ids=['whisper93.wav','whisper95.wav','ko1.wav','ko3.wav']
def tok(s,si):
 s=unicodedata.normalize('NFKC',s).lower()
 return re.findall(r"[a-z0-9]+(?:'[a-z]+)?",s) if si<2 else [c for c in s if c.isalnum()]
def edit(a,b):
 d=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  n=[i]
  for j,y in enumerate(b,1): n.append(min(d[j]+1,n[-1]+1,d[j-1]+(x!=y)))
  d=n
 return d[-1]
rows=[]
for line in (P/'commute_asr.tsv').read_text().splitlines():
 name,rc,ms,s=line.split('\t',3)
 _,ni,si,mode=pathlib.Path(name).stem.split('_');si=int(si); a=tok(ref[ids[si]],si);b=tok(s,si)
 rows.append(dict(noise=ni,speech=ids[si],mode=mode,ref_units=len(a),edits=edit(a,b),ms=int(ms),rc=int(rc)))
for r in rows:print(r)
for lang in ['en','ko']:
 for mode in ['raw','highpass','spatial','combo']:
  x=[r for r in rows if r['mode']==mode and (r['speech'].startswith('ko')==(lang=='ko'))]
  print(lang,mode,sum(r['edits'] for r in x),sum(r['ref_units'] for r in x),sum(r['ms'] for r in x))
(P/'commute_asr_aggregate.json').write_text(json.dumps(rows,indent=2))
