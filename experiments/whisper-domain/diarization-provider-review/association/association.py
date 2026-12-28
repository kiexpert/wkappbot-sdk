"""Synthetic-only interface contract. No model, audio, text or identity data."""
from math import isfinite

SLOTS = 8
FRAME = 160  # 10 ms at 16 kHz, route-local accepted sample clock
LOOKBACK = 320_000  # 20 s; older or delayed evidence is unknown
ACTIVE, INACTIVE = 0.8, 0.2  # conservative fixture thresholds, NOT calibrated


def _uint(value):
    return type(value) is int and 0 <= value <= 2**63 - 1


class ActivityAssociation:
    """Single optional worker owns this state. Never queue, wait for, or call
    inference from the primary ASR path. Only labels are retained.
    An epoch must be replaced on any discontinuity, including provider restart.
    Track serials must be genuine producer lifetime serials (not raw slot indices).
    """
    def __init__(self):
        self.epoch = -1
        self.active = False
        self.watermark = 0
        self.last_frame = -1
        self._labels = {}

    def start(self, epoch):
        if not _uint(epoch) or epoch <= self.epoch:
            return False
        self.stop()
        self.epoch = epoch
        self.active = True
        return True

    def stop(self):
        self.active = False
        self.watermark = 0
        self.last_frame = -1
        self._labels.clear()

    def advance(self, epoch, accepted_end):
        """Accepted, contiguous, route-local samples, not wall-clock/read time."""
        if not self.active or not _uint(epoch) or epoch != self.epoch:
            return False
        if not _uint(accepted_end) or accepted_end < self.watermark:
            self.stop()
            return False
        self.watermark = accepted_end
        for start in tuple(self._labels):
            if start < self.watermark - LOOKBACK:
                del self._labels[start]
        return True

    def offer(self, epoch, start, probabilities, serials):
        """One immutable 10ms evidence frame. Missing/uncertain is unassigned.
        A source binding is only a positive current-epoch serial supplied by
        a verified provider, never assigned by this class from slot index.
        """
        if not self.active or not _uint(epoch) or epoch != self.epoch:
            return False
        if not _uint(start) or start % FRAME or start + FRAME > self.watermark:
            self.stop()
            return False
        if start <= self.last_frame:
            # Duplicate/reordered/conflicting evidence cannot become attribution.
            self.stop()
            return False
        self.last_frame = start
        if start < self.watermark - LOOKBACK:
            return False
        if not isinstance(probabilities, (tuple, list)) or not isinstance(serials, (tuple, list)):
            return False
        if len(probabilities) != SLOTS or len(serials) != SLOTS:
            return False
        if any(type(p) not in (float, int) or not 0 <= p <= 1 or not isfinite(p)
               for p in probabilities):
            return False
        ids = [s for s in serials if s is not None]
        if any(not _uint(s) or s == 0 for s in ids) or len(set(ids)) != len(ids):
            return False
        hits = [i for i, p in enumerate(probabilities) if p >= ACTIVE]
        if len(hits) != 1:
            return True
        i = hits[0]
        if serials[i] is not None and all(p <= INACTIVE for j, p in enumerate(probabilities) if j != i):
            self._labels[start] = serials[i]
        return True

    def associate(self, epoch, start, end):
        """Return zero or one opaque (epoch, serial) for the *whole* interval.
        Never split/duplicate text or infer source-end from this decision.
        No waiting, no promotion on partial/future/expired evidence.
        """
        if not self.active or not _uint(epoch) or epoch != self.epoch or not _uint(start) or not _uint(end):
            return None
        if not 0 <= start < end <= self.watermark or end-start > LOOKBACK:
            return None
        first = start - start % FRAME
        if first < self.watermark - LOOKBACK:
            return None
        result = self._labels.get(first)
        if result is None:
            return None
        if any(self._labels.get(t) != result for t in range(first, end, FRAME)):
            return None
        return (self.epoch, result)

    def retained_count(self):
        return len(self._labels)
