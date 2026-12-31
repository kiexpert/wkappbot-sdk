import json,re,hashlib,numpy as np,pathlib,collections
p=pathlib.Path('.');d=json.loads((p/'discover.json').read_text());rs=[];excluded=[];seen=set()
for r in d['rows']:
 q=re.search(r'Speaker:.*?Q(\d+)',r['metadata'].get('Artist',''),re.S)
 if not q or r['sha1'] in seen:excluded.append(dict(title=r['title'],reason='missing stable speaker Q or duplicate audio SHA1'));continue
 r['speaker_q']=q[1];rs.append(r);seen.add(r['sha1'])
sp=sorted({r['speaker_q'] for r in rs});terms=sorted({r['term'] for r in rs});sidx={q:i for i,q in enumerate(sp)}
# Deterministic metadata-only selection maximizes number of terms present on both sides, then smaller side count.
rng=np.random.default_rng(20261230);best=None;bestpart=None
for _ in range(4096):
 part=rng.integers(0,2,len(sp));tr=[r for r in rs if not part[sidx[r['speaker_q']]]];te=[r for r in rs if part[sidx[r['speaker_q']]]]
 overlap={r['term'] for r in tr}&{r['term'] for r in te}
 key=(len(overlap),min(sum(r['term'] in overlap for r in tr),sum(r['term'] in overlap for r in te)),-abs(len(tr)-len(te)))
 if best is None or key>best:best=key;bestpart=part.copy()
for r in rs:r['split']='TEST' if bestpart[sidx[r['speaker_q']]] else 'TRAIN'
sets={s:{r['speaker_q'] for r in rs if r['split']==s} for s in ['TRAIN','TEST']};assert not sets['TRAIN']&sets['TEST']
paired=sorted({r['term'] for r in rs if r['split']=='TRAIN'}&{r['term'] for r in rs if r['split']=='TEST'})
for r in rs:r['paired_term']=r['term'] in paired
plan=dict(design='Metadata-only split before acquisition; all named speaker Q rows retained, actual title label provisional, no semantic context. Native Rank15 same scorer full EN3580 existing baseline vs TRAIN actual labeled candidates only. All held rows, report paired terms and unpaired separately. Speeds 1/1.5/2 transformed dependent. No autoaccept; gate 80% raw paired and no false unknown promotion, requires independent label verification for active standard.',discovered=len(d['rows']),eligible=len(rs),paired_terms=paired,speakers={s:sorted(v) for s,v in sets.items()},rows=rs,excluded=excluded,errors=d['errors'])
(p/'pilot-plan.json').write_text(json.dumps(plan,ensure_ascii=False,indent=2));print('paired',paired,'n',len(rs),'train/test',[(s,sum(r['split']==s for r in rs),len(v)) for s,v in sets.items()]);print('sha',hashlib.sha256((p/'pilot-plan.json').read_bytes()).hexdigest())
