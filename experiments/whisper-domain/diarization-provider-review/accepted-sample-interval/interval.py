"""Review-only bookkeeping model. No PCM, clocks, decoder or product import."""
from dataclasses import dataclass
from collections import deque

FRAME = 320
LEAD = 10
LIMIT = 900

@dataclass(frozen=True)
class Span:
    run: object
    start: int
    end: int

class Ledger:
    """Worker-local observed-sample coordinate, only for contiguous accepted reads."""
    def __init__(self):
        self.route = None
        self.run = object()
        self.cursor = 0
        self.tail = deque(maxlen=LEAD+1)
        self.endpoint = None
        self.pending = None

    def invalidate(self):
        self.route = None
        self.run = object()
        self.cursor = 0
        self.tail.clear()
        self.endpoint = None
        self.pending = None

    def consume(self, route, count, gap=False, *, current):
        # Called only for actual positive-length dequeued and route-admitted
        # frames, never offer attempts, guessed hardware sample positions or time.
        if not current() or route is None:
            self.invalidate()
            return None
        if type(count) is not int or not 1 <= count <= FRAME:
            raise ValueError("not an admitted read count")
        if route is not self.route or gap:
            self.invalidate()
            self.route = route
        # Native result admission is synchronous today. A new admitted
        # read before a result means the old pending metadata is stale.
        self.pending = None
        start, self.cursor = self.cursor, self.cursor+count
        boundary=(start//FRAME+1)*FRAME
        if self.cursor < boundary:
            return None
        frame=Span(self.run,boundary-FRAME,boundary)
        self.tail.append(frame)
        return frame

    def start(self, frame, lead_copied):
        # Actual VAD tells us how many preceding frame samples it copied.
        # This never detects speech or selects an endpoint itself.
        if self.endpoint is not None or self.pending is not None or not self.tail or frame is not self.tail[-1]:
            raise ValueError("not current frame boundary")
        if type(lead_copied) is not int or not 0 <= lead_copied <= min(LEAD,len(self.tail)-1):
            raise ValueError("lead count unavailable")
        first=self.tail[-1-lead_copied]
        self.endpoint=Span(self.run,first.start,frame.end)

    def append(self, frame):
        old=self.endpoint
        if old is None or not self.tail or frame is not self.tail[-1] or frame.run is not old.run or frame.start != old.end:
            raise ValueError("missing or repeated frame")
        if frame.end-old.start > LIMIT*FRAME:
            raise ValueError("endpoint bound")
        self.endpoint=Span(self.run,old.start,frame.end)

    def discard(self):
        self.endpoint=None
        self.pending=None

    def retain(self, count):
        """Exact native borrowed PCM length after existing trim, not token timing."""
        old=self.endpoint
        if old is None or type(count) is not int or count<=0 or count%FRAME or count>old.end-old.start:
            raise ValueError("not actual retained endpoint extent")
        self.endpoint=None
        span=Span(self.run,old.start,old.start+count)
        self.pending=span
        return span

    def lexical_result(self, span, *, current, successful):
        """Return only whole-utterance extent, once, after successful current decode."""
        if span is None or span is not self.pending:
            return None
        self.pending=None
        if not current():
            self.invalidate()
            return None
        return span if successful and span.run is self.run else None
