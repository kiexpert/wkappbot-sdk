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
n=json.loads((root/'noise-matched-gated-report.json').read_text())['results']
assert n['bus_10db']['noise_matched']['correct']==30 and n['bus_10db']['noise_matched']['incorrect']==0
assert n['bus_10db']['noise_matched']['abstained']==30
assert n['bus_0db']['noise_matched']['incorrect']==1
s=json.loads((root/'switch-established-report.json').read_text())['results']
for key,expected in [('clean_0s_1.6s',(733,0)),('sequential_0.4s_1.6s',(638,42)),('sequential_1.2s_1.6s',(596,2)),('overlap_0.8s_1.6s',(537,97))]:
 x=s[key]['established_conditional_window']
 assert (x['target_retained'],x['intruder_kept'])==expected
 assert x['target_retained']+x['target_explicit_other']+x['target_abstain']==x['target_cells']
 assert x['intruder_kept']+x['intruder_explicit_other']+x['intruder_abstain']==x['intruder_cells']
print('Noise and sequential interference evidence PASS; do not discard uncertain segments')
c=json.loads((root/'continuity-report.json').read_text())
assert c['unsupported_turns']==0 and [x['estimated_K'] for x in c['sessions']]==[6,5]
for r in c['results'].values():
 assert r['direct']['target_retained']==65 and r['continuity']['target_retained']==14
 assert r['direct']['target_cells']==200 and r['continuity']['intruder_kept']==0
print('Independent temporal continuity aggregate PASS; no hard gate')
