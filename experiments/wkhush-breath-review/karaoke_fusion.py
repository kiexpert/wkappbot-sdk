"""Independent song-domain negative control for the existing strict review supplement."""
import sys
if __name__ == "__main__" and (len(sys.argv) == 1 or sys.argv[1] in ("-h", "--help")):
    print("Usage: python karaoke_fusion.py --cli PATH --input DIR --out FILE")
    raise SystemExit(0)
import argparse,json,pathlib
import numpy as np
from karaoke_stress import ff,speed,mix,match,sha
from tzero_review_fusion import review
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--cli',type=pathlib.Path,required=True);p.add_argument('--input',type=pathlib.Path,required=True);p.add_argument('--out',type=pathlib.Path,required=True);a=p.parse_args()
    if a.out.exists():raise SystemExit('refuse overwrite')
    if sha(a.cli.read_bytes())!='a27a5f4ae8f9322578e2b5eaad07743f8dd44e5c32550b9e1745087050b2bd4b':raise SystemExit('pinned binary required')
    xs={}
    for r in sorted(json.loads((a.input/'inputs.json').read_text()),key=lambda v:v['id']):
        b=(a.input/(r['id']+'.ogg')).read_bytes();assert sha(b)==r['sha256']
        xs[r['id']]=np.frombuffer(ff(b,['-i','pipe:0','-ac','1','-ar','16000','-f','s16le','pipe:1']),'<i2').astype(float)/32768
    out=[]
    for k,x in xs.items():
        ref=review(a.cli,x,True)[0]
        for rate,db in [(1,None),(3,None),(3,0)] if k!='piano' else [(1,None),(1.5,None),(3,None)]:
            y=speed(x if db is None else mix(x,xs['piano'],db),rate)
            e,extra,u=review(a.cli,y,True)
            out.append(dict(id=k,rate=rate,db=db,ref=len(ref),old=len(e),extra=len(extra),new=len(u),match_old=match(ref,[t*rate for t in e]),match_new=match(ref,[t*rate for t in u])))
    a.out.write_text(json.dumps(out,indent=2))
if __name__=='__main__':main()
