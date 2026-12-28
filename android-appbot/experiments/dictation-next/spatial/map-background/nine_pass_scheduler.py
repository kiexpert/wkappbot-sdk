#!/usr/bin/env python3
"""Discrete-event, numeric-duration simulation only; no device or audio runtime."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python nine_pass_scheduler.py --test | --run (scratch only)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

from dataclasses import dataclass, field
from heapq import heappush, heappop
import json, unittest

# task: (pass, predecessors, synthetic ms)
DAG={
    'basic':(1,(),75),
    'quality':(2,(),16),
    'geometry':(2,(),35),
    'associate':(3,('quality','geometry'),24),
    'anchor':(4,('associate',),32),
    'reflection':(4,('associate',),39),
    'weak':(4,('quality','geometry'),44),
    'fuse':(5,('anchor','reflection','weak'),21),
    'language':(6,('basic','fuse'),35),
    'review':(7,('language',),12),
    'retry-anchor':(8,('review',),30),
    'retry-reflection':(8,('review',),38),
    'retry-weak':(8,('review',),45),
    'reconcile':(9,(),14), # depends on the selected retry, not all three
}
NORMAL=tuple(k for k in DAG if DAG[k][0]<=7)

@dataclass(frozen=True)
class Epoch:
    session:int=1
    route:int=1
    calibration:int=1
    generation:int=1

@dataclass(frozen=True)
class Input:
    seq:int
    due:int
    score:float
    scope:str
    identifier:str=''

@dataclass
class Record:
    input:Input
    epoch:Epoch
    captured:int
    plan:list=field(default_factory=lambda:list(NORMAL))
    done:dict=field(default_factory=dict)
    running:set=field(default_factory=set)
    started:dict=field(default_factory=dict)
    review_started:bool=False
    review_terminal:str=''
    stage:int=0
    review_finished:int|None=None
    basic_terminal:str=''
    output_score:float=0.
    selected_retry:str=''
    stale:bool=False

class Sim:
    def __init__(self, workers=3, cap=2, serial=False):
        if workers<1 or cap<1: raise ValueError('invalid lanes')
        self.workers=workers; self.serial=serial; self.cap=cap
        self.epoch=Epoch(); self.raw=[]; self.events=[]; self.order=0
        self.active=set(); self.pending=[]; self.running_tasks=[]
        self.basic_running=0; self.optional_running=0; self.records={}
        self.publish=[]; self.promoted_basic=[];self.promoted_review=[]
        self.stale_completions=0; self.stale_rejections=0
        self.duplicate_rejections=0; self.defer_count=0; self.max_pending=0
        self.max_active=0; self.intervals=[]; self.capture_block_ms=[]
        self.seen_ids=set(); self.publish_cursor=0; self.basic_cursor=0

    def event(self,at,priority,kind,data):
        self.order+=1; heappush(self.events,(at,priority,self.order,kind,data))

    def schedules(self, inputs, resets):
        for x in inputs: self.event(x.due,1,'capture',x)
        for stamp,kind in resets: self.event(stamp,0,'reset',kind)

    def current(self,r,epoch):
        return r.epoch==epoch==self.epoch and not r.stale

    def capture(self,x,t):
        identifier=x.identifier or str(x.seq)
        if identifier in self.seen_ids or x.seq in self.records:
            self.duplicate_rejections+=1;return
        self.seen_ids.add(identifier)
        self.raw.append(x.seq)
        self.capture_block_ms.append(t-x.due) # always 0 in model
        r=Record(x,self.epoch,t);self.records[x.seq]=r
        if len(self.active)>=self.cap: self.defer_count+=1
        self.pending.append(x.seq)
        self.max_pending=max(self.max_pending,len(self.pending))

    def reset(self,kind,t):
        e=self.epoch
        self.epoch=Epoch(e.session+(kind=='session'),e.route+(kind=='route'),
                         e.calibration+(kind=='calibration'),e.generation+1)
        for r in self.records.values():
            if r.stale or r.epoch==self.epoch:continue
            # Historical final outputs stay historical; never promote again.
            r.stale=True
            if not r.review_terminal:
                r.review_terminal='stale';r.review_finished=t;self.active.discard(r.input.seq)
            if not r.basic_terminal:r.basic_terminal='stale'
        self.pending=[k for k in self.pending if not self.records[k].stale]

    def ready(self,r,k):
        if not self.current(r,r.epoch) or k in r.done or k in r.running:return False
        if k!='basic' and (not r.review_started or r.review_terminal): return False
        if k=='basic' and r.basic_terminal:return False
        deps=DAG[k][1] if k!='reconcile' else (r.selected_retry,)
        return all(dep in r.done for dep in deps)

    def begin(self,t,r,k):
        assert self.ready(r,k)
        r.running.add(k);r.started[k]=t
        if k=='basic':self.basic_running+=1
        else:self.optional_running+=1
        finish=t+DAG[k][2];self.event(finish,2,'done',(r.input.seq,k,r.epoch))
        self.intervals.append((r.input.seq,k,t,finish,r.epoch))

    def complete(self,r,k,epoch,t):
        if k not in r.running:
            self.stale_rejections+=1;return
        # Test-injected foreign tokens must not steal in-flight work or release a worker.
        if epoch!=r.epoch:
            self.stale_rejections+=1;return
        r.running.remove(k)
        if k=='basic':self.basic_running-=1
        else:self.optional_running-=1
        if not self.current(r,epoch):
            self.stale_completions+=1;return
        r.done[k]=t
        if k=='basic':
            r.basic_terminal='ready'
        elif k=='review':
            r.output_score=r.input.score
            if .35<=r.output_score<.72:
                assert r.input.scope in ('anchor','reflection','weak')
                r.selected_retry='retry-'+r.input.scope
                r.plan += [r.selected_retry,'reconcile']
            else:
                r.stage=7
                self.finish(r,t)
        elif k=='reconcile':
            r.output_score=min(1.,r.input.score+.12) # abstract score increment, not ASR evidence
            r.stage=9
            self.finish(r,t)

    def finish(self,r,t):
        assert self.current(r,r.epoch) and 'basic' in r.done
        r.review_terminal='candidate' if r.output_score>=.72 else 'unresolved'
        r.review_finished=t
        self.active.discard(r.input.seq)

    def flush_ordered(self,t):
        # Separate essential and optional frontiers. Optional never delays basic.
        while self.basic_cursor<len(self.raw):
            r=self.records[self.raw[self.basic_cursor]]
            if not r.basic_terminal:break
            self.basic_cursor+=1
            if r.basic_terminal=='ready' and self.current(r,r.epoch):
                self.promoted_basic.append((r.input.seq,t,r.epoch))
                self.publish.append(('basic',r.input.seq,t,r.epoch))
        while self.publish_cursor<len(self.raw):
            r=self.records[self.raw[self.publish_cursor]]
            if not r.review_terminal:break
            self.publish_cursor+=1
            if r.review_terminal=='candidate' and self.current(r,r.epoch):
                self.promoted_review.append((r.input.seq,t,r.epoch))
                self.publish.append(('review',r.input.seq,t,r.epoch))

    def pump(self,t):
        while self.pending and len(self.active)<self.cap:
            k=self.pending.pop(0);r=self.records[k]
            if not self.current(r,r.epoch):continue
            self.active.add(k);r.review_started=True
            self.max_active=max(self.max_active,len(self.active))
        # Serial reference: one shared worker but essential work has priority.
        basic_room=lambda:self.basic_running==0 and (not self.serial or self.optional_running==0)
        optional_room=lambda:self.optional_running < (0 if self.serial and self.basic_running else (1 if self.serial else self.workers))
        if basic_room():
            for k in self.raw:
                r=self.records[k]
                if self.ready(r,'basic'):
                    self.begin(t,r,'basic');break
        for k in self.raw:
            r=self.records[k]
            for name in r.plan:
                if not optional_room():return
                if name!='basic' and self.ready(r,name):self.begin(t,r,name)

    def run(self,inputs,resets=()):
        self.schedules(inputs,resets)
        while self.events:
            t=self.events[0][0]
            # Handle all same-time resets/captures/completions before pumping.
            while self.events and self.events[0][0]==t:
                _,_,_,kind,data=heappop(self.events)
                if kind=='capture': self.capture(data,t)
                elif kind=='reset':self.reset(data,t)
                elif kind=='done':self.complete(self.records[data[0]],data[1],data[2],t)
            self.flush_ordered(t);self.pump(t)
        self.flush_ordered(t if self.raw else 0)
        assert not self.pending and not self.active and self.basic_running==self.optional_running==0
        assert all(r.basic_terminal and r.review_terminal for r in self.records.values())
        assert self.publish_cursor==self.basic_cursor==len(self.raw)
        return self

def jobs(n,interval):return [Input(i,i*interval,[.91,.64,.18,.47][i%4],['weak','reflection','anchor'][i%3]) for i in range(n)]

def metrics(sim):
    r=list(sim.records.values())
    opt=[x for x in r if x.review_terminal!='stale']
    return {'capture_count':len(sim.raw),'capture_delay_max_ms':max(sim.capture_block_ms,default=0),
            'duplicates_rejected':sim.duplicate_rejections,'deferred':sim.defer_count,
            'pending_peak':sim.max_pending,'active_optional_peak':sim.max_active,
            'essential_published':len(sim.promoted_basic),'review_candidates':len(sim.promoted_review),
            'review_unresolved':sum(x.review_terminal=='unresolved' for x in r),
            'review_stale':sum(x.review_terminal=='stale' for x in r),'stale_completions':sim.stale_completions,
            'last_review_finished_ms':max((x.review_finished for x in r),default=0),
            'review_lag_max_ms':max((x.review_finished-x.captured for x in opt),default=0),
            'essential_lag_max_ms':max((t-sim.records[k].captured for k,t,_ in sim.promoted_basic),default=0),
            'stage7':sum(x.stage==7 for x in r),'stage9':sum(x.stage==9 for x in r),
            'refinements':sum(bool(x.selected_retry) for x in r)}

def summary():
    cases={}
    for name,inp,resets in [('single',jobs(1,100),[]),('moderate',jobs(20,85),[]),('busy',jobs(20,50),[]),
                            ('epoch_reset',jobs(16,45),[(180,'route'),(360,'calibration'),(540,'session')])]:
        ser=Sim(serial=True).run(inp,resets);par=Sim().run(inp,resets)
        cases[name]={'serial':metrics(ser),'parallel':metrics(par)}
    return {'scope':'deterministic scheduling model using invented task durations and scores, not Android latency or recognition',
            'duration_ms':{k:v[2] for k,v in DAG.items()},'parallel_review_workers':3,'optional_context_cap':2,'cases':cases}

class Tests(unittest.TestCase):
    def test_dependency_and_overlap(self):
        p=Sim().run(jobs(1,100));r=p.records[0]
        for k,start in r.started.items():
            for dep in DAG[k][1]: self.assertLessEqual(r.done[dep],start)
        self.assertEqual(r.started['quality'],r.started['geometry'])
        self.assertEqual(r.started['anchor'],r.started['reflection'])
        self.assertLess(r.started['geometry'],r.done['basic'])
    def test_score_and_scope(self):
        p=Sim().run(jobs(4,50))
        self.assertEqual([p.records[i].stage for i in range(4)],[7,9,7,9])
        for r in p.records.values():
            used=[x for x in r.done if x.startswith('retry-')]
            self.assertLessEqual(len(used),1)
            if used:self.assertEqual(used,['retry-'+r.input.scope]);self.assertLessEqual(r.done[used[0]],r.started['reconcile'])
    def test_parallel_faster_and_same_result(self):
        x=jobs(20,50);a=Sim(serial=True).run(x);b=Sim().run(x)
        self.assertLess(metrics(b)['last_review_finished_ms'],metrics(a)['last_review_finished_ms'])
        self.assertEqual([(r.input.seq,r.stage,r.review_terminal,r.output_score) for r in a.records.values()],
                         [(r.input.seq,r.stage,r.review_terminal,r.output_score) for r in b.records.values()])
    def test_backpressure_and_order(self):
        p=Sim(cap=1).run(jobs(20,5));m=metrics(p)
        self.assertGreater(m['deferred'],0);self.assertEqual(m['active_optional_peak'],1)
        self.assertEqual(m['capture_delay_max_ms'],0);self.assertEqual(p.raw,list(range(20)))
        self.assertEqual(len(p.promoted_basic),20);self.assertEqual([k for k,_,_ in p.promoted_basic],list(range(20)))
        ids=[k for k,_,_ in p.promoted_review]
        self.assertEqual(ids,sorted(set(ids)))
    def test_essential_isolated_from_review(self):
        p=Sim().run(jobs(20,85));self.assertEqual(metrics(p)['essential_lag_max_ms'],75)
        a=Sim(serial=True).run(jobs(20,85))
        self.assertGreater(metrics(a)['essential_lag_max_ms'],75)
    def test_epoch_reset(self):
        p=Sim().run(jobs(12,45),[(130,'route'),(260,'calibration'),(390,'session')])
        self.assertEqual(p.raw,list(range(12)));self.assertGreater(p.stale_completions,0)
        for _,k,t,e in p.publish:
            self.assertEqual(e,p.records[k].epoch)
            current=1+sum(x<=t for x in (130,260,390))
            self.assertEqual(e.generation,current)
        self.assertEqual(len(set((k,i) for k,i,_,_ in p.publish)),len(p.publish))
    def test_foreign_completion_cannot_steal_slot(self):
        p=Sim();p.capture(Input(0,0,.9,'weak'),0);r=p.records[0]
        p.begin(0,r,'basic');p.complete(r,'basic',Epoch(route=2),1)
        self.assertIn('basic',r.running);self.assertEqual(p.basic_running,1)
        self.assertNotIn('basic',r.done);self.assertEqual(p.stale_rejections,1)
    def test_duplicate_observation(self):
        p=Sim().run([Input(0,0,.9,'weak','a'),Input(1,1,.9,'weak','a')])
        self.assertEqual(p.raw,[0]);self.assertEqual(p.duplicate_rejections,1)
    def test_determinism(self):self.assertEqual(summary(),summary())

if __name__=='__main__':
    if sys.argv[1:]==['--test']:unittest.main(argv=[sys.argv[0]])
    elif sys.argv[1:]==['--run']:
        print(json.dumps(summary(),indent=2))
    else:raise SystemExit(2)
