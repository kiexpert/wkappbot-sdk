import sys
if __name__ == '__main__' and sys.argv[1:] != ['--run']:
    print('Usage: python edit_review.py --run (explicit test; library files may also be imported)')
    raise SystemExit(0 if not sys.argv[1:] or sys.argv[1:] in (['-h'],['--help']) else 2)
"""Exact UI diff on model outputs only; preserves interiors as well as suffix.
No hypothesis modification or ASR confidence inference.
"""
from difflib import SequenceMatcher
def changes(old,new):
    return [dict(start=i,stop=j,text=new[k:l]) for op,i,j,k,l in SequenceMatcher(None,old,new,autojunk=False).get_opcodes() if op!='equal']
def apply(old,edits):
    for e in reversed(edits):
        old=old[:e['start']]+e['text']+old[e['stop']:]
    return old
def metrics(case):
    out={}
    for kind,key in [('raw','raw'),('agreed','agreed_prefix')]:
        old='';count=removed=inserted=retained=0
        for e in case['events']:
            if not e['publish']:continue
            new=e[key];p=changes(old,new)
            assert apply(old,p)==new
            count+=len(p);removed+=sum(q['stop']-q['start'] for q in p);inserted+=sum(len(q['text']) for q in p)
            retained+=len(old)-sum(q['stop']-q['start'] for q in p)
            old=new
        out[kind]=dict(patch_runs=count,removed_chars=removed,inserted_chars=inserted,retained_chars=retained,contiguous_removed_chars=case[kind]['replaced_chars'])
    return out
