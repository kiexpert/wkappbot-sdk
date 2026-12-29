"""Acquire exact public-domain instrumental/vocal test recordings from fixed manifests."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python instrument_acquire.py --set {a,b} --output DIR")
    raise SystemExit(0)
import argparse, pathlib, json, hashlib, urllib.request
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--set',choices=['a','b'],required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
 m=pathlib.Path(__file__).with_name('instrument-inputs-'+a.set+'.json')
 rows=json.loads(m.read_text());a.output.mkdir(parents=True,exist_ok=True)
 for r in rows:
  p=a.output/(r['id']+'.ogg')
  if p.exists():b=p.read_bytes()
  else:
   b=urllib.request.urlopen(urllib.request.Request(r['url'],headers={'User-Agent':'WkHush public-domain benchmark/1.0'}),timeout=60).read()
  if hashlib.sha256(b).hexdigest()!=r['sha256']:raise SystemExit('source hash mismatch: '+r['id'])
  if not p.exists():p.write_bytes(b)
 (a.output/'inputs.json').write_text(json.dumps(rows,indent=2))
if __name__=='__main__':main()
