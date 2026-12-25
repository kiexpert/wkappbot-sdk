"""Pure-event bounded research scheduler: foreground raw packet, asynchronous review lane.
Caller owns durable source/ledger; deferred tickets returned unchanged. No audio or threads here.
"""
from dataclasses import dataclass,replace
import heapq
@dataclass(frozen=True)
class Ticket:
 segment:int
 raw:str
 priority:int
 arrival_ms:int
@dataclass(frozen=True)
class Entry:
 ticket:Ticket
 state:str
 raw_ready_ms:int
 review_done_ms:int|None=None
 accepted_text:None=None
 attempt:int|None=None
class ReviewScheduler:
 def __init__(self,capacity=16,workers=4):
  if not 1<=workers<=capacity:raise ValueError('bad bounds')
  self.capacity=capacity;self.workers=workers;self.pending=[];self.inflight={};self.sequence=0;self.attempt_sequence=0;self.max_occupied=0
 @property
 def occupied(self):return len(self.pending)+len(self.inflight)
 def submit(self,t,now):
  if type(t.segment)!=int or t.segment<0 or not t.raw.startswith('=') or type(t.priority)!=int or type(now)!=int:raise ValueError('bad ticket')
  if t.segment in self.inflight or any(q[2].ticket.segment==t.segment for q in self.pending):raise ValueError('duplicate active ticket')
  # Raw result is returned regardless of expensive worker capacity. Caller ledger owns deferred ticket.
  if self.occupied>=self.capacity:
   return Entry(t,'DEFERRED_UNRESOLVED',now)
  e=Entry(t,'QUEUED_REVIEW',now);self._enqueue(e);return e
 def _enqueue(self,e):
  t=e.ticket
  if t.segment in self.inflight or any(q[2].ticket.segment==t.segment for q in self.pending):raise ValueError('duplicate active ticket')
  self.sequence+=1;heapq.heappush(self.pending,(-t.priority,self.sequence,e));self.max_occupied=max(self.max_occupied,self.occupied)
 def retry(self,e):
  if e.state!='DEFERRED_UNRESOLVED':raise ValueError('not deferred')
  if self.occupied>=self.capacity:return e
  queued=replace(e,state='QUEUED_REVIEW',attempt=None);self._enqueue(queued);return queued
 def dispatch(self):
  out=[]
  while self.pending and len(self.inflight)<self.workers:
   _,_,e=heapq.heappop(self.pending);self.attempt_sequence+=1
   running=replace(e,state='REVIEW_RUNNING',attempt=self.attempt_sequence)
   self.inflight[e.ticket.segment]=running;out.append(running)
  return out
 def complete(self,e,now):
  if e.state!='REVIEW_RUNNING' or self.inflight.get(e.ticket.segment)!=e or now<e.raw_ready_ms:raise ValueError('not matching active work')
  del self.inflight[e.ticket.segment]
  return replace(e,state='REVIEW_ONLY',review_done_ms=now)
 def fail(self,e):
  if e.state!='REVIEW_RUNNING' or self.inflight.get(e.ticket.segment)!=e:raise ValueError('not matching active work')
  del self.inflight[e.ticket.segment]
  return replace(e,state='DEFERRED_UNRESOLVED',attempt=None)
def simulate(n=100,capacity=16,workers=4):
 # Deterministic pure-event burst: original arrival time and raw ticket retained in caller ledger.
 scheduler=ReviewScheduler(capacity,workers);ledger={};running=[];seq=0;now=0;deferred_at_arrival=0;retry_count=0;failures=0;failed_once=set()
 # All arriving at t=0, cyclic priority. Worker times are hypothetical ms and not measured host latency.
 for i in range(n):
  t=Ticket(i,'=FIXTURE',i%3,0);e=scheduler.submit(t,0);ledger[i]=e;deferred_at_arrival+=e.state=='DEFERRED_UNRESOLVED'
 def dispatch():
  nonlocal seq
  for e in scheduler.dispatch():
   t=e.ticket;ledger[t.segment]=e;seq+=1
   heapq.heappush(running,(now+40+(t.segment%5)*20,seq,e))
 def refill():
  nonlocal retry_count
  candidates=sorted((e for e in ledger.values() if e.state=='DEFERRED_UNRESOLVED'),key=lambda e:(-e.ticket.priority,e.ticket.segment))
  for e in candidates:
   if scheduler.occupied>=capacity:break
   ledger[e.ticket.segment]=scheduler.retry(e);retry_count+=1
 dispatch()
 while running:
  now,_,e=heapq.heappop(running);i=e.ticket.segment
  if i%17==0 and not e.review_done_ms and i not in failed_once:
   failed_once.add(i);ledger[i]=scheduler.fail(e);failures+=1
  else:ledger[i]=scheduler.complete(e,now)
  refill();dispatch()
 assert len(ledger)==n and all(e.state=='REVIEW_ONLY' and e.accepted_text is None and e.ticket.raw=='=FIXTURE' and e.raw_ready_ms==e.ticket.arrival_ms for e in ledger.values())
 assert scheduler.occupied==0
 return {'n':n,'capacity':capacity,'workers':workers,'raw_at_arrival':sum(e.raw_ready_ms==e.ticket.arrival_ms for e in ledger.values()),'deferred_at_arrival':deferred_at_arrival,'review_only_completed':len(ledger),'failed_once_retried':failures,'retry_count':retry_count,'max_occupied':scheduler.max_occupied,'simulated_makespan_ms':now,'accepted':0}
def run_sim(n=100,capacity=16,workers=4):
 return simulate(n,capacity,workers)
