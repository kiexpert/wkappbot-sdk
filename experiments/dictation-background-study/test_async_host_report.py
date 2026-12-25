"""Validate archived actual host measurements, not a live benchmark."""
import json
from pathlib import Path
p=Path(__file__).with_name('async-host-report.json')
r=json.loads(p.read_text())
assert r['input_count']==39 and r['exact_review_result_parity']
for k in ('serial','async','fault_injected_async'):
    s=r[k]
    assert s['completed']==39 and s['dropped']==s['unresolved_at_end']==s['accepted']==0
    assert s['foreground_order_preserved'] and s['raw_ready']['n']==39 and s['review_end_to_end']['n']==39
    assert sum(s['review_status_counts'].values())==39 and s['max_queue_plus_active']<=r['capacity_including_active']
assert r['async']['arrival_deferred']==35 and r['async']['requeues']==35
assert r['fault_injected_async']['worker_failures']==r['fault_injected_async']['stale_attempts_rejected']==1
# Raw improved in this burst, review latency worsened; retain both.
assert r['serial']['raw_ready']['p95_ms']>r['async']['raw_ready']['p95_ms']
assert r['serial']['review_end_to_end']['p95_ms']<r['async']['review_end_to_end']['p95_ms']
print('Actual async host aggregate consistency PASS; no mobile timing claim')
q=json.loads(Path(__file__).with_name('async-scaling-report.json').read_text())
assert [x['workers'] for x in q['rows']]==[1,2,2,1]
assert all(x['completed']==39 and x['dropped']==x['unresolved_at_end']==x['accepted']==0 for x in q['rows'])
assert q['second_context_setup']['rss_kib']>q['first_context_setup']['rss_kib']
one=[x for x in q['rows'] if x['workers']==1];two=[x for x in q['rows'] if x['workers']==2]
assert sum(x['review_end_to_end']['p95_ms'] for x in two)<sum(x['review_end_to_end']['p95_ms'] for x in one)
assert sum(x['raw_ready']['p95_ms'] for x in two)>sum(x['raw_ready']['p95_ms'] for x in one)
print('ABBA scaling aggregate PASS; retain foreground contention and memory cost')
