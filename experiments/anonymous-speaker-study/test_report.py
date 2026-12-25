"""Aggregate evidence consistency only, not a speaker-ID or live diarization test."""
import json
from pathlib import Path
root=Path(__file__).parent
r=json.loads((root/'report.json').read_text())['results']
for cond,rows in r.items():
 q=rows['mean_std_quantiles']
 assert q['utterances']==120 and q['correct_after_permutation']==120
 assert q['false_merge']==q['false_split']==0 and q['same_pairs']==660 and q['different_pairs']==2880
u=json.loads((root/'unknown-count-report.json').read_text())
assert [s['estimated_k'] for s in u['sessions']]==[5,5]
for cond in ('clean','mixed_1_1.5','fast_1.5'):
 a=u['results'][cond]
 assert a['n']==60 and a['accepted']==a['correct']==58 and a['abstained']==2
 assert a['false_merge']==a['false_split']==0
a=u['results']['bus_10db'];assert (a['accepted'],a['correct'],a['incorrect'],a['abstained'])==(3,1,2,57)
assert u['results']['bus_0db']['accepted']==0
o=u['results']['overlap_equal_power'];print('overlap',o)
assert o['accepted_single_label_on_overlap']==9 and o['abstained']==51
print('anonymous-session aggregate metrics consistency PASS')
v=json.loads((root/'overlap-gate-report.json').read_text())['results']
assert v['clean']['detector_flagged']==0 and v['clean']['baseline']==v['clean']['gated']
assert v['overlap_equal_power']['detector_flagged']==58
assert v['overlap_equal_power']['baseline']['accepted_single_label_on_overlap']==9
assert v['overlap_equal_power']['gated']['accepted_single_label_on_overlap']==0
assert v['overlap_equal_power']['gated']['abstained']==60
assert v['bus_10db']['baseline']==v['bus_10db']['gated']
print('fixed neural overlap gate evidence consistency PASS (not source separation)')
