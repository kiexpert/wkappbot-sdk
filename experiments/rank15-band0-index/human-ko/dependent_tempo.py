"""Dependent tempo retrieval only; 1x reference and altered copies are same source."""
import json,pathlib,sys
D=pathlib.Path(__file__).resolve().parent
sys.path.insert(0,str(D.parent))
def run():
 import band0_index as b
 rows=json.load(open('human-observations.json'))
 originals=[r for r in rows if r['rate']=='1']
 search=b.Rank15Band0Search([(r['label'],r['codes']) for r in originals])
 out={}
 for rate in ('1.5','3'):
    tests=[r for r in rows if r['rate']==rate];results={}
    for name,drop in [('full8',False),('B2',True)]:
        strict=tied=top5=overflow=0
        for r in tests:
            a=search.query(r['codes'],drop_band0=drop)
            if a['status']=='SHORTLIST_OVERFLOW':overflow+=1;continue
            if a['status']!='CANDIDATE_ONLY':continue
            strict+=a['top1_labels']==[r['label']]
            tied+=r['label'] in a['top1_labels']
            top5+=r['label'] in [c['label'] for c in a['candidates']]
        results[name]=dict(n=len(tests),strict=strict,tied=tied,top5=top5,overflow=overflow)
    out[rate]=results
 result={'scope':'dependent tempo variants, NOT independent lexical recognition, original and variant same source',
         'reference_recordings':len(originals),'distinct_labels':len({r['label'] for r in originals}),'results':out}
 pathlib.Path('dependent-tempo-summary.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
 print(result)
if __name__=='__main__':
 import argparse
 parser=argparse.ArgumentParser(description=__doc__)
 parser.add_argument('--run',action='store_true')
 if parser.parse_args().run:run()
 else:parser.print_help()
