"""Compare actual CC0 queries against one-observation-per-label official synthetic gallery."""
import hashlib,json,pathlib,sqlite3,sys
D=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(D.parent))
def main(p):
 from overflow_review import ExpandedReview
 from bench_band0_index import _load_tokens
 import band0_index as b
 sha=hashlib.sha256(p.read_bytes()).hexdigest()
 if sha!='f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc':raise ValueError('source mismatch')
 with sqlite3.connect(p.resolve().as_uri()+'?immutable=1&mode=ro',uri=True) as c:
    gallery=_load_tokens(c,"lang='ko' AND noise='clean' AND length(label)=1 AND unicode(label) BETWEEN 44032 AND 55223 AND mode='normal' AND speed='1' AND origin IN ('WK15CAN2','WK15OBS2')")
 old=b.Rank15Band0Search(gallery.items());old._ensure_rank()
 expand=ExpandedReview(gallery.items(),96);expand._ensure_rank()
 rows=json.load(open('human-observations.json'))
 out={}
 for rate in ('1','1.5','3'):
    samples=[r for r in rows if r['rate']==rate]
    counts={}
    for name,search,drop in [('full8_40',old,False),('B2_40',old,True),('B2_96',expand,True)]:
        top1=tied=top5=over=other=0
        for r in samples:
            a=search.query(r['codes'],drop_band0=drop)
            if a['status']=='SHORTLIST_OVERFLOW':over+=1;continue
            if a['status']!='CANDIDATE_ONLY':other+=1;continue
            top1+=a['candidates'][0]['label']==r['label']
            tied+=r['label'] in a['top1_labels']
            top5+=r['label'] in [c['label'] for c in a['candidates']]
        counts[name]=dict(n=len(samples),covered=sum(r['label'] in gallery for r in samples),top1=top1,top1_tied=tied,top5=top5,overflow=over,other=other)
    out[rate]=counts
 result=dict(scope='actual isolated normal Korean, synthetic official gallery, full denominator; no live or whisper truth',
             official_sha=sha,gallery_labels=len(gallery),results=out)
 pathlib.Path('official-human-summary.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps(result,ensure_ascii=False))
if __name__=='__main__':
 import argparse
 parser=argparse.ArgumentParser(description=__doc__)
 parser.add_argument('--pool',type=pathlib.Path)
 args=parser.parse_args()
 if args.pool:main(args.pool)
 else:parser.print_help()
