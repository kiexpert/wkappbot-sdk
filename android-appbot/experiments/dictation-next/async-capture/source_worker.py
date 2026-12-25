"""Synthetic independent-source endpoint worker; source IDs supplied, never inferred."""
from collections import deque
from dataclasses import dataclass, field
from threading import Condition, Event, Thread

@dataclass
class SourceState:
    next_sequence: int = 0
    expected: int = 0
    active: bool = True
    revisions: dict = field(default_factory=dict)

@dataclass
class Job:
    source: str
    sequence: int
    revision: int
    marker: bytearray
    cancelled: Event = field(default_factory=Event)
    @property
    def key(self): return (self.source, self.sequence, self.revision)

class SourceWorkerProof:
    def __init__(self, source_ids, capacity, decode, workers=2):
        ids=tuple(source_ids)
        if not ids or len(ids)>capacity or len(set(ids))!=len(ids) or capacity<1 or workers<1: raise ValueError('explicit bounded sources required')
        if any(not isinstance(x,str) or not x or len(x)>64 for x in ids): raise ValueError('bounded opaque source ID required')
        self.states={s:SourceState() for s in ids}; self.capacity=capacity; self.decode=decode
        self.cv=Condition(); self.pending=deque(); self.running={}; self.ready={}
        self.closed=False; self.rejected=0; self.stale=0
        self.threads=[Thread(target=self._worker,daemon=True) for _ in range(workers)]
        for t in self.threads:t.start()

    def _depth(self): return len(self.pending)+len(self.running)+len(self.ready)

    def submit(self,source,sequence,revision,marker):
        if len(marker)!=320 or type(sequence)!=int or type(revision)!=int or min(sequence,revision)<0: raise ValueError('synthetic marker/sequence/revision')
        with self.cv:
            if self.closed:return 'CLOSED'
            st=self.states.get(source)
            if st is None or not st.active:return 'REVOKED_OR_UNKNOWN'
            old=st.revisions.get(sequence)
            if sequence==st.next_sequence:
                # Fresh logical slot; any revision number permitted.
                replace_pending=None; replace_ready=False
            elif sequence < st.expected or old is None or revision<=old:
                return 'STALE_OR_GAP'
            else:
                replace_pending=next((j for j in self.pending if j.key==(source,sequence,old)),None)
                replace_ready=(source,sequence) in self.ready
            # Pending/ready replacement frees one slot, running borrower does not.
            if self._depth()-int(replace_pending is not None)-int(replace_ready)>=self.capacity:
                self.rejected+=1;return 'FULL'
            if replace_pending is not None:
                self.pending.remove(replace_pending);replace_pending.cancelled.set();replace_pending.marker[:]=bytes(320)
            if replace_ready:del self.ready[source,sequence]
            # All superseded running revisions already cancelled; cancel current predecessor.
            if old is not None:
                running=self.running.get((source,sequence,old))
                if running is not None:running.cancelled.set()
            if sequence==st.next_sequence:st.next_sequence+=1
            st.revisions[sequence]=revision
            self.pending.append(Job(source,sequence,revision,bytearray(marker)))
            self.cv.notify();return 'ACCEPTED'

    def _worker(self):
        while True:
            with self.cv:
                self.cv.wait_for(lambda:self.closed or self.pending)
                if self.closed:return
                j=self.pending.popleft();self.running[j.key]=j
            result=None;status='OK'
            try:
                result=self.decode(j.marker,j.cancelled)
                if type(result)!=int:raise ValueError('numeric fixture result only')
            except Exception:result=None;status='ERROR'
            finally:
                j.marker[:]=bytes(320)
                with self.cv:
                    del self.running[j.key];st=self.states[j.source]
                    if self.closed or not st.active or j.cancelled.is_set() or st.revisions.get(j.sequence)!=j.revision:
                        self.stale+=1
                    else:self.ready[j.source,j.sequence]=(j.revision,status,result)
                    self.cv.notify_all()

    def poll(self,source):
        # This lock is model linearization ONLY; real archive/UI requires actual route gate.
        with self.cv:
            st=self.states.get(source)
            if self.closed or st is None or not st.active:return None
            seq=st.expected; item=self.ready.pop((source,seq),None)
            if item is None:return None
            st.expected+=1;del st.revisions[seq]
            return (source,seq,*item)

    def snapshot(self):
        with self.cv:return dict(depth=self._depth(),pending=len(self.pending),running=len(self.running),ready=len(self.ready),rejected=self.rejected,stale=self.stale)

    def _revoke_locked(self, source):
        st=self.states[source];st.active=False;st.revisions.clear()
        for j in tuple(self.pending):
            if j.source==source:self.pending.remove(j);j.cancelled.set();j.marker[:]=bytes(320)
        for j in self.running.values():
            if j.source==source:j.cancelled.set()
        for key in tuple(self.ready):
            if key[0]==source:del self.ready[key]

    def revoke(self,source):
        with self.cv:
            if source in self.states:self._revoke_locked(source)
            self.cv.notify_all()

    def close(self):
        with self.cv:
            self.closed=True
            for source in self.states:self._revoke_locked(source)
            self.cv.notify_all()
        for t in self.threads:
            t.join(5)
            if t.is_alive():raise TimeoutError('decoder still borrowing marker; cleanup not complete')
