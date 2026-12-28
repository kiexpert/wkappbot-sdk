import json
from dataclasses import replace
from pathlib import Path
from review_scheduler import Ticket,ReviewScheduler,run_sim
s=ReviewScheduler(3,1)
entries=[s.submit(Ticket(i,'=FIXTURE',p,0),0) for i,p in enumerate([0,2,1,9])]
assert entries[3].state=='DEFERRED_UNRESOLVED' and entries[3].raw_ready_ms==0
running1=s.dispatch()[0]
assert running1.ticket.segment==1 and running1.attempt is not None
try:s.submit(entries[1].ticket,0)
except ValueError:pass
else:raise AssertionError('duplicate active accepted')
assert s.occupied==3
# Wrong completion cannot remove legitimate inflight work.
try:s.complete(replace(running1,ticket=Ticket(1,'=ALTERED',2,0)),50)
except ValueError:pass
else:raise AssertionError('wrong completion accepted')
assert s.inflight[1]==running1
done=s.complete(running1,50)
assert done.state=='REVIEW_ONLY' and done.accepted_text is None and done.ticket.raw=='=FIXTURE'
entries[3]=s.retry(entries[3]);assert entries[3].state=='QUEUED_REVIEW'
previous=s.dispatch()[0]
assert previous.ticket.segment==3
failed=s.fail(previous)
assert failed.state=='DEFERRED_UNRESOLVED' and failed.raw_ready_ms==0 and failed.attempt is None
retry=s.retry(failed);assert retry.state=='QUEUED_REVIEW'
current=s.dispatch()[0]
assert current.ticket.segment==3 and current.ticket==previous.ticket
assert current.attempt!=previous.attempt and current.raw_ready_ms==previous.raw_ready_ms
# Delayed callbacks from old attempts must not terminate new work.
for callback in (lambda:s.complete(previous,100),lambda:s.fail(previous),
                 lambda:s.complete(replace(current,attempt=None),100)):
 try:callback()
 except ValueError:pass
 else:raise AssertionError('stale callback accepted')
 assert s.inflight[3]==current and s.occupied==3
assert s.complete(current,100).review_done_ms==100
for callback in (lambda:s.complete(current,100),lambda:s.fail(current)):
 try:callback()
 except ValueError:pass
 else:raise AssertionError('duplicate completed callback accepted')
r=run_sim()
assert r['raw_at_arrival']==r['n']==r['review_only_completed'] and r['max_occupied']<=r['capacity'] and r['accepted']==0 and r['deferred_at_arrival']>0 and r['failed_once_retried']>0
r['evidence']='PURE_EVENT_SIMULATION_NOT_WALL_CLOCK'
assert r==json.loads(Path(__file__).with_name('scheduler-report.json').read_text())
print('priority/capacity/retry/raw preservation/stale callback PASS',r)
