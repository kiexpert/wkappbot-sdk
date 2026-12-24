"""Reconstruction: bounded spelling-proxy contrast; known isolated homophones explicit."""
import unicodedata
from selector import MODES,features
from uncertainty import distance
STANDARD='https://korean.go.kr/kornorms/regltn/regltnView.do?regltn_code=0002'
GROUPS=[
 (('낫','낮','낯','낱'),'KNOWN_ISOLATED_HOMOPHONES','낟'),
 (('불','풀','뿔'),'ORTHOGRAPHIC_JAMO_PROXY',None),
 (('달','딸','탈'),'ORTHOGRAPHIC_JAMO_PROXY',None),
 (('살','쌀'),'ORTHOGRAPHIC_JAMO_PROXY',None),
 (('밤','밥','반'),'ORTHOGRAPHIC_JAMO_PROXY',None)]
def select(selector,mode,target,context='isolated_word'):
 if mode not in MODES:return {'status':'ABSTAIN_MODE','candidates':[]}
 group=next((g for g in GROUPS if target in g[0]),None)
 if group is None:return {'status':'ABSTAIN_UNKNOWN','candidates':[]}
 counts=selector.counts(mode);evidence={k:counts[k] for k in features(target)&counts.keys() if counts[k]>=2}
 if not evidence:return {'status':'ABSTAIN_NO_CONFIRMED_ERROR','candidates':[]}
 words,kind,pron=group
 if pron and context!='isolated_word':return {'status':'ABSTAIN_CONTEXT','candidates':[]}
 candidates=[dict(word=w,distance=0.0 if pron else distance(tuple(unicodedata.normalize('NFD',target)),tuple(unicodedata.normalize('NFD',w))),provenance=kind,pronunciation=pron) for w in words if w!=target]
 candidates.sort(key=lambda v:(v['distance'],v['word']))
 rank={d:i+1 for i,d in enumerate(sorted({v['distance'] for v in candidates}))}
 for x in candidates:x['rank']=rank[x['distance']]
 return dict(status='AMBIGUOUS_HOMOPHONES' if pron else 'CONTRAST_REVIEW_ONLY',candidates=candidates,evidence=evidence,
 margin=candidates[1]['distance']-candidates[0]['distance'] if len(candidates)>1 else None,
 automatic_correction=False, acoustic_truth=False, real_training=False, source=STANDARD if pron else None)
