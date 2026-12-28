"""Synthetic endpoint-level postprocessing queue. No capture, Android, native ASR or text."""
from collections import deque
from dataclasses import dataclass
from threading import Condition, Event, Thread

@dataclass
class Job:
    generation: int
    sequence: int
    marker: bytearray
    cancelled: Event

class OrderedWorkerProof:
    def __init__(self, capacity, decode, workers=2):
        if capacity < 1 or workers < 1: raise ValueError('positive bounds required')
        self.capacity, self.decode = capacity, decode
        self.cv = Condition()
        self.pending, self.running, self.ready = deque(), {}, {}
        self.generation = self.next = self.expected = self.rejected = self.stale = 0
        self.closed = False
        self.threads = [Thread(target=self._worker, daemon=True) for _ in range(workers)]
        for t in self.threads: t.start()

    def _depth(self): return len(self.pending)+len(self.running)+len(self.ready)

    def submit(self, marker):
        # No blocking wait on queue capacity or decoder; bounded copy.
        if len(marker) != 320: raise ValueError('fixed synthetic marker size')
        with self.cv:
            if self.closed: return 'CLOSED'
            if self._depth() >= self.capacity:
                self.rejected += 1
                return 'FULL'
            job = Job(self.generation, self.next, bytearray(marker), Event())
            self.next += 1
            self.pending.append(job); self.cv.notify()
            return 'ACCEPTED'

    def _worker(self):
        while True:
            with self.cv:
                self.cv.wait_for(lambda:self.closed or self.pending)
                if self.closed: return
                j = self.pending.popleft(); key=(j.generation,j.sequence);self.running[key]=j
            error=False; result=None
            try:
                # Decoder runs outside queue lock; owns borrowed mutable synthetic buffer.
                result=self.decode(j.marker,j.cancelled)
            except Exception:
                error=True
            finally:
                j.marker[:] = bytes(len(j.marker))
                with self.cv:
                    del self.running[key]
                    if self.closed or j.cancelled.is_set() or j.generation != self.generation:
                        self.stale += 1
                    else:
                        # Numeric fixture result or error sentinel only. No raw marker retention.
                        self.ready[j.sequence] = ('ERROR',None) if error else ('OK', result)
                    self.cv.notify_all()

    def poll(self):
        # Atomic proof-model publication is this returned tuple, not real UI/SQLite.
        with self.cv:
            if self.closed or self.expected not in self.ready: return None
            seq=self.expected; self.expected+=1
            status,result=self.ready.pop(seq)
            return self.generation,seq,status,result

    def snapshot(self):
        with self.cv:
            return dict(depth=self._depth(), pending=len(self.pending), running=len(self.running),
                        ready=len(self.ready), rejected=self.rejected, stale=self.stale)

    def cancel(self, close=False):
        with self.cv:
            self.generation+=1; self.next=self.expected=0; self.closed |= close
            for j in self.pending: j.cancelled.set(); j.marker[:] = bytes(len(j.marker))
            for j in self.running.values(): j.cancelled.set() # borrower wipes when it returns
            self.pending.clear(); self.ready.clear(); self.cv.notify_all()

    def close(self):
        self.cancel(close=True)
        for thread in self.threads:
            thread.join(5)
            if thread.is_alive(): raise TimeoutError('decoder did not return; cannot claim cleanup')
