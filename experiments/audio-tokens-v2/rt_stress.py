#!/usr/bin/env python3
"""rt_stress: stress the AppBot dictation's EXISTING real-time sort/merge code.

Owner rule (2026-12-28): the real-time sort already exists — do NOT reinvent or replace it.
This file contains only line-faithful Python transliterations of the functions that already
live in android-appbot/app/src/main/java/**/ui/, each citing its source
file:line, and a stress harness that feeds them token/field shapes the three new sensors
(speaker fingerprint, syllable rhythm, noise token) would emit. It adds no new engine and
changes no product code. Every timing is host CPython (no JVM/ART available here), so the
numbers are relative cost diagnostics, not phone latency.

Ported AppBot functions (all in android-appbot/.../ui/):
  * DictationFeedOrder.rows / coalesceAdjacentStatus / coalesceCompactStatus / visibleStatus /
    compactStatus                                                       DictationFeedOrder.kt:10-61
  * DictationLiveRows.project (last-write-wins keyed rows, track dedupe)  DictationLiveRows.kt:150-166
  * LiveWordDeltaReducer.update (stable prefix + tentative tail)          LiveWordStream.kt:78-113
  * LiveSpeakerTurns.peek/assign                                          LiveSpeakerRows.kt:8-61
  * LiveUtteranceSpeakers voice map update (named + sortedBy + takeLast)  LiveSpeakerRows.kt:73-92
  * SavedSentenceSpeakers link/label                                      SavedSentenceSpeakers.kt:7-34
  * DictationPcmRing offer/poll/metrics (bounded 4,500 x 320 samples)     AsyncDictationPump.kt:9-111
  * DeferredRecognitionQueue.offer monotonic sequence guard + bounds      DeferredRecognitionQueue.kt:153-195
  * DictationStatusEvents add/weakCandidates/snapshot (bounded 64)        DictationStatusTimeline.kt:6-60
  * LiveWindowAsr RMS gate (HEARD 15 of 20 frames, STANDS_OUT 2.0)        LiveWindowAsr.kt:24-110
  * DictationFinalQueue ordered apply at head (head-of-line)              DictationFinalQueue.kt:54-150

No-argument run: pure-Python port self-test (CI safe). Full stress:
    python3 rt_stress.py --run --out results-rt-stress.json
"""
from __future__ import annotations

import argparse
import heapq
import json
import math
import random
import statistics
import sys
import time
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path

HERE = Path(__file__).resolve().parent
SEED = 20261228
FRAME_SAMPLES = 320          # 20 ms at 16 kHz
RING_CAPACITY = 4500         # AsyncDictationPump.kt:21 constrain capacity <= 4500 (90 s, 2.88 MB)
NAMED_MAX = 256              # LiveSpeakerRows.kt:96 MAX_NAMED
STATUS_MAX = 64              # DictationStatusTimeline.kt:60 events.size > 64 -> removeFirst
ARCHIVE_PAGE = 100           # PrivateDictationArchive.java:219 HISTORY_PAGE_SIZE
JOIN = 0.45
PREVIEW = 0.40
MAX_SPEAKERS = 6


# ---------------------------------------------------------------------------
# Ports (each function mirrors the cited Kotlin; no new algorithm is added)
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class FeedRowKey:
    """DictationFeedOrder.kt:5-9"""
    id: str
    at: int
    session: str | None = None
    sequence: int | None = None

    @property
    def is_sentence(self) -> bool:
        return self.session is not None


def feed_comparator(k: FeedRowKey):
    """DictationFeedOrder.kt:56-57 compareByDescending(at).thenBy(session.orEmpty())
    .thenByDescending(sequence ?: -1).thenBy(id)."""
    return (-k.at, k.session or "", -(k.sequence if k.sequence is not None else -1), k.id)


def feed_rows(items, compact=False, key=lambda it: it["key"]):
    """DictationFeedOrder.rows — DictationFeedOrder.kt:53-61 (full list sort on every call)."""
    sorted_items = sorted(items, key=lambda it: feed_comparator(key(it)))
    if not compact:
        return sorted_items
    out, sentences = [], 0
    for it in sorted_items:
        if not key(it).is_sentence or sentences < 9:
            out.append(it)
        if key(it).is_sentence:
            sentences += 1
    return out


def coalesce_adjacent_status(items, status, repeated):
    """DictationFeedOrder.coalesceAdjacentStatus — DictationFeedOrder.kt:14-28."""
    out, i = [], 0
    while i < len(items):
        first = items[i]
        identity = status(first)
        end = i + 1
        if identity is not None:
            while end < len(items) and status(items[end]) == identity:
                end += 1
        out.append(repeated(first, end - i) if end - i > 1 else first)
        i = end
    return out


def coalesce_compact_status(items, status, repeated):
    """DictationFeedOrder.coalesceCompactStatus — DictationFeedOrder.kt:32-45."""
    counts = {}
    for it in items:
        ident = status(it)
        if ident is not None:
            counts[ident] = counts.get(ident, 0) + 1
    seen = set()
    out = []
    for it in items:
        ident = status(it)
        if ident is None:
            out.append(it)
        elif ident in seen:
            continue
        else:
            seen.add(ident)
            out.append(repeated(it, counts[ident]) if counts[ident] > 1 else it)
    return out


def live_rows_project(rows):
    """DictationLiveRows.project — DictationLiveRows.kt:150-166."""
    last_track = {}
    for i, r in enumerate(rows):
        t = r.get("trackId")
        if t is not None:
            last_track[t] = i
    ordered = {}
    for i, r in enumerate(rows):
        t = r.get("trackId")
        if t is not None and (t == "" or last_track[t] != i):
            continue
        s = r.get("streamId")
        if s is not None and s == "":
            continue
        p = r.get("provisionalStreamId")
        if p is not None and (p == "" or not r.get("trackId")):
            continue
        key = r["key"]
        if r.get("sourceState") != "ENDED" and (r.get("hasText") or r.get("showProgress")):
            ordered[key] = r
        elif t is None or (ordered.get(key) or {}).get("trackId") == t:
            ordered.pop(key, None)
    return list(ordered.values())


def word_delta_update(previous, shown, tokens):
    """LiveWordDeltaReducer.update — LiveWordStream.kt:82-100 (words() at 103-113)."""
    words = []
    open_ = False
    for start, text in tokens:
        starts = text.startswith(" ") or text.startswith("\u2581")
        body = text.lstrip(" \u2581")
        if starts:
            open_ = False
        if not body:
            continue
        if not open_:
            words.append([start, body])
        else:
            words[-1][1] += body
        open_ = True
    if not words:
        return previous, shown, None
    texts = [w[1] for w in words]
    same = 0
    while same < len(texts) - 1 and same < len(previous) and texts[same] == previous[same]:
        same += 1
    nxt = [(w[1], i < same, w[0]) for i, w in enumerate(words)]
    if nxt == shown:
        return texts, shown, None
    return texts, nxt, nxt


class SpeakerTurns:
    """LiveSpeakerTurns — LiveSpeakerRows.kt:8-61 (unit-sum cosine, threshold .45, max 6)."""

    def __init__(self, join=JOIN, max_speakers=MAX_SPEAKERS):
        self.join = join
        self.max_speakers = max_speakers
        self.sums: list[list[float]] = []

    @staticmethod
    def _unit(v):
        n = math.sqrt(sum(x * x for x in v))
        return [x / n for x in v] if n > 0 and math.isfinite(n) else None

    @staticmethod
    def _cos(a, b):
        if len(a) != len(b):
            return float("-inf")
        dot = sum(x * y for x, y in zip(a, b))
        na = math.sqrt(sum(x * x for x in a))
        return dot / na if na > 0 else float("-inf")

    def peek(self, emb, threshold=None):
        th = self.join if threshold is None else threshold
        voice = self._unit(emb)
        if voice is None:
            return None
        best, best_c = None, float("-inf")
        for i, s in enumerate(self.sums):
            c = self._cos(s, voice)
            if c > best_c:
                best, best_c = i, c
        if best is not None and best_c >= th:
            return best + 1
        return len(self.sums) + 1 if len(self.sums) < self.max_speakers else None

    def assign(self, emb):
        num = self.peek(emb)
        if num is None:
            return None
        voice = self._unit(emb)
        if num - 1 == len(self.sums):
            self.sums.append(list(voice))
        else:
            known = self.sums[num - 1]
            for i in range(len(known)):
                known[i] += voice[i]
        return num

    def reset(self):
        self.sums = []


def utterances_speakers_voice(named, utterance, number, max_named=NAMED_MAX):
    """LiveUtteranceSpeakers.voice — LiveSpeakerRows.kt:83-84:
    named = (named + (utterance to number)).entries.sortedBy { it.key }.takeLast(MAX_NAMED).associate { ... }"""
    named = dict(named)
    named[utterance] = number
    items = sorted(named.items(), key=lambda kv: kv[0])
    items = items[-max_named:]
    return {k: v for k, v in items}


class SavedSentenceSpeakersPort:
    """SavedSentenceSpeakers — SavedSentenceSpeakers.kt:7-34."""

    def __init__(self, bound=512):
        self.bound = bound
        self.saved = {}

    def link(self, key, number):
        e = {"number": number, "last": number() if callable(number) else number}
        self.saved[key] = e
        while len(self.saved) > self.bound:
            self.saved.pop(next(iter(self.saved)))

    def label(self, key):
        e = self.saved.get(key)
        if e is None:
            return None
        n = e["number"]() if callable(e["number"]) else e["number"]
        if n is not None:
            e["last"] = n
        return e["last"]


class PcmRing:
    """DictationPcmRing — AsyncDictationPump.kt:9-111 (bounded ring, tail drop, gap flag)."""

    def __init__(self, capacity=RING_CAPACITY):
        self.capacity = capacity
        self.buf = [None] * capacity
        self.head = 0
        self.size = 0
        self.next_seq = 0
        self.expected = 0
        self.lost = 0
        self.invalidated = 0
        self.dropped_frames = 0
        self.pending_samples = 0
        self.peak_samples = 0
        self.closed = False

    def invalidate(self):
        if self.size == 0:
            return
        self.invalidated += self.pending_samples
        self.pending_samples = 0
        self.buf = [None] * self.capacity
        self.head = 0
        self.size = 0
        self.next_seq = 0
        self.expected = 0

    def offer(self, count, platform_gap=False):
        if self.closed:
            return "CLOSED"
        if platform_gap:
            self.next_seq += 1
        seq = self.next_seq
        self.next_seq += 1
        if self.size == self.capacity:
            self.lost += count
            self.dropped_frames += 1
            return "FULL"
        idx = (self.head + self.size) % self.capacity
        self.buf[idx] = (seq, count)
        self.size += 1
        self.pending_samples += count
        self.peak_samples = max(self.peak_samples, self.pending_samples)
        return "ACCEPTED"

    def poll(self):
        if self.closed or self.size == 0:
            return None
        seq, count = self.buf[self.head]
        self.buf[self.head] = None
        self.head = (self.head + 1) % self.capacity
        self.size -= 1
        self.pending_samples -= count
        gap_before = seq != self.expected
        self.expected = seq + 1
        return {"sequence": seq, "count": count, "gapBefore": gap_before}

    def metrics(self):
        return {"pendingFrames": self.size, "lostSamples": self.lost, "invalidatedSamples": self.invalidated,
                "pendingSamples": self.pending_samples, "peakSamples": self.peak_samples,
                "droppedFrames": self.dropped_frames}


class DeferredQueuePort:
    """Only the ordering/bounds logic of DeferredRecognitionQueue.offer — DeferredRecognitionQueue.kt:153-195."""

    def __init__(self, max_entries=3, max_samples=288000):
        self.max_entries = max_entries
        self.max_samples = max_samples
        self.pending = deque()
        self.pending_samples = 0
        self.last_admitted = -1
        self.active = None
        self.rejected_sequence = 0
        self.evicted = 0
        self.admitted = 0

    def offer(self, sequence, count, active=False):
        if sequence <= self.last_admitted or active or self.active is not None:
            self.rejected_sequence += 1
            return False
        self.pending.append((sequence, count))
        self.pending_samples += count
        self.admitted += 1
        while len(self.pending) > self.max_entries or self.pending_samples > self.max_samples:
            _, c = self.pending.popleft()
            self.pending_samples -= c
            self.evicted += 1
        self.last_admitted = sequence
        return True


class StatusEventsPort:
    """DictationStatusEvents — DictationStatusTimeline.kt:6-60 (bounded 64, weakCandidates indexOfFirst)."""

    def __init__(self, cap=STATUS_MAX):
        self.events = deque(maxlen=cap)
        self.sequence = 0
        self.weak_count = 0
        self.weak_event_id = None
        self.last_loss = None
        self.evicted = 0

    def add(self, at, text, error=False, kind="OTHER"):
        if len(self.events) == self.events.maxlen:
            self.evicted += 1
        self.sequence += 1
        ev = {"id": self.sequence, "at": at, "text": text, "error": error, "kind": kind}
        self.events.append(ev)
        if error:
            self.last_loss = ev
        return ev

    def weak_candidates(self, count):
        if count == self.weak_count:
            return
        if count <= 0:
            self.weak_event_id = None
        else:
            idx = next((i for i, e in enumerate(self.events) if e["id"] == self.weak_event_id), -1)
            text = "weak acoustic cue %d" % count
            if idx >= 0:
                self.events[idx] = dict(self.events[idx], text=text)
            elif self.weak_count <= 0 or self.weak_event_id is None:
                ev = self.add(self.events[-1]["at"] if self.events else 0, text, kind="WEAK")
                self.weak_event_id = ev["id"]
        self.weak_count = count

    def snapshot(self):
        rows = list(self.events)
        loss = self.last_loss
        if loss is not None and not any(e["id"] == loss["id"] for e in rows):
            return [loss] + rows
        return rows


def live_window_rms_gate(levels_int16):
    """LiveWindowAsr.start() gate — LiveWindowAsr.kt:24-110: HEARD 15 of last 20 level frames
    >= max(quietest, 1.0) * STANDS_OUT(2.0)."""
    quietest = min(levels_int16) if levels_int16 else 0.0
    thr = max(quietest, 1.0) * 2.0
    recent = levels_int16[-20:]
    return sum(1 for v in recent if v >= thr) >= 15


class FinalQueuePort:
    """DictationFinalQueue — DictationFinalQueue.kt:54-150: waiting ArrayDeque, drain applies the head
    strictly in end order; later finished decodes wait behind a slow head (head-of-line)."""

    def __init__(self):
        self.waiting = deque()
        self.finished = {}

    def submit(self, order, decode_ms):
        self.waiting.append(order)
        return order

    def set_done(self, order):
        self.finished[order] = True

    def drain(self, now_ms):
        applied = []
        while self.waiting and self.finished.get(self.waiting[0]):
            applied.append((self.waiting.popleft(), now_ms))
        return applied


# ---------------------------------------------------------------------------
# Pure-Python port self-test (mirrors existing unit tests)
# ---------------------------------------------------------------------------
def _self_test() -> int:
    ok = True
    # LiveSpeakerTurns example from LiveSpeakerRowsTest.kt:74-86
    t = SpeakerTurns(.5, 2)
    a, b = [1.0, 0.0, 0.0], [0.0, 1.0, 0.0]
    checks = [t.peek(a) == 1, t.peek(b) == 1, t.assign(a) == 1, t.peek(b) == 2, t.assign(b) == 2,
              t.assign([.9, .1, 0.0]) == 1, t.assign([0.0, 0.0, 1.0]) is None]
    t.reset()
    checks.append(t.assign(b) == 1)
    if not all(checks):
        print("FAIL SpeakerTurns port", checks)
        ok = False
    # DictationFeedOrder comparator: at desc, session asc, sequence desc, id asc
    k1 = FeedRowKey("a", 100, "s", 1)
    k2 = FeedRowKey("b", 100, "s", 2)
    k3 = FeedRowKey("c", 200)
    keys = [feed_comparator(k1), feed_comparator(k2), feed_comparator(k3)]
    if sorted([k1, k2, k3], key=feed_comparator) != [k3, k2, k1]:
        print("FAIL feed comparator")
        ok = False
    # coalesceAdjacentStatus
    items = [{"k": 1, "s": ("x", False)}, {"k": 2, "s": ("x", False)}, {"k": 3, "s": ("y", True)}]
    out = coalesce_adjacent_status(items, lambda it: it["s"], lambda it, n: {"k": it["k"], "n": n})
    if not (len(out) == 2 and out[0]["n"] == 2):
        print("FAIL coalesceAdjacentStatus")
        ok = False
    # PCM ring: tail drop when full, gap flag on next accepted frame
    r = PcmRing(capacity=2)
    r.offer(320); r.offer(320); r.offer(320)
    f1 = r.poll(); f2 = r.poll(); f3 = r.poll()
    if not (f1["sequence"] == 0 and f2["sequence"] == 1 and f3 is None and r.dropped_frames == 1):
        print("FAIL PcmRing")
        ok = False
    # Feed rows compact keeps at most 9 sentences
    rows = [{"key": FeedRowKey("s%d" % i, i, "sess", i)} for i in range(12)]
    if len(feed_rows(rows, compact=True)) != 9 or len(feed_rows(rows, compact=False)) != 12:
        print("FAIL feed_rows compact")
        ok = False
    print("rt_stress self-test PASS" if ok else "rt_stress self-test FAIL")
    return 0 if ok else 1


# ---------------------------------------------------------------------------
# Stress scenarios
# ---------------------------------------------------------------------------
def pct(values, q):
    if not values:
        return None
    s = sorted(values)
    return s[min(len(s) - 1, max(0, int(math.ceil(q * len(s))) - 1))]


def _timed(fn, samples):
    t = time.perf_counter_ns()
    r = fn()
    samples.append(time.perf_counter_ns() - t)
    return r


def _row(id_, at, session=None, sequence=None):
    return {"key": FeedRowKey(id_, at, session, sequence)}


def scenario_burst_spike(rng):
    """High-rate burst: 40,000 keyed events arrive in a 20x burst window, flushed at the real 10 Hz poll."""
    n = 40000
    events = []
    for i in range(n):
        lane = i % 5
        t = 1000 + i * 0.5  # ms event time
        if lane in (0, 1):  # ko / en final sentences
            events.append(("sentence", {"key": FeedRowKey("s:%d" % i, int(t), "sess%d" % (i % 3), i), "lane": "ko" if lane == 0 else "en"}))
        elif lane == 2:
            events.append(("status", {"id": i, "at": int(t), "text": "phase", "error": False, "kind": "PHASE"}))
        elif lane == 3:
            events.append(("word", ([0.0, " 안녕"], [0.2, "하세요"])))
        else:
            events.append(("speaker", (i // 5, 1 + (i % 6), [1.0] + [0.0] * 20)))
    ingest_ns, flush_ns = [], []
    feed, status = [], StatusEventsPort()
    turns = SpeakerTurns()
    named = {}
    prev_words, shown_words = [], []
    flushes = 0
    max_len = 0
    t_wall = time.perf_counter()
    last_flush = 0.0
    for kind, payload in events:
        if kind == "sentence":
            feed.append(payload)
        elif kind == "status":
            status.add(payload["at"], payload["text"])
        elif kind == "word":
            prev_words, shown_words, _ = word_delta_update(prev_words, shown_words, payload)
        else:
            utt, num, emb = payload
            _t = time.perf_counter_ns()
            turns.assign(emb)
            named = utterances_speakers_voice(named, utt, num)
            ingest_ns.append(time.perf_counter_ns() - _t)
        t = payload.get("key").at if kind == "sentence" else (payload["at"] if kind == "status" else 0)
        if t - last_flush >= 100:  # 10 Hz poll like PrivateDictationTimeline
            last_flush = t
            flushes += 1
            max_len = max(max_len, len(feed) + len(status.events))
            items = list(feed) + [{"key": FeedRowKey("status:%d" % e["id"], e["at"]), "status": e} for e in status.snapshot()]
            _timed(lambda: coalesce_adjacent_status(feed_rows(items), lambda it: it.get("status") and (it["status"]["text"], it["status"]["error"]), lambda it, c: it), flush_ns)
    wall = time.perf_counter() - t_wall
    return {
        "scenario": "burst_spike", "events": n, "flushes": flushes,
        "throughput_events_per_sec": round(n / wall, 0),
        "ingest_speaker_update_us_p50": round(pct(ingest_ns, .5) / 1000, 2) if ingest_ns else None,
        "ingest_speaker_update_us_p95": round(pct(ingest_ns, .95) / 1000, 2) if ingest_ns else None,
        "ingest_speaker_update_us_p99": round(pct(ingest_ns, .99) / 1000, 2) if ingest_ns else None,
        "flush_feed_rows_us_p50": round(pct(flush_ns, .5) / 1000, 2),
        "flush_feed_rows_us_p95": round(pct(flush_ns, .95) / 1000, 2),
        "flush_feed_rows_us_p99": round(pct(flush_ns, .99) / 1000, 2),
        "flush_feed_rows_us_max": round(max(flush_ns) / 1000, 2),
        "peak_feed_items": max_len,
        "named_map_size": len(named),
    }


def scenario_out_of_order(rng):
    """Event-time order vs arrival jitter 0..300 ms; deferred queue monotonic guard; ring gap flags."""
    n = 20000
    jitter_ms = 300
    arrivals = []
    for i in range(n):
        at = 1000 + i  # strictly increasing event time (1 ms apart)
        arrivals.append((at + rng.uniform(0, jitter_ms), i, at))
    arrivals.sort()  # arrival order after jitter
    feed = []
    flush_ns = []
    churn = []
    prev_order = []
    last_flush = -1e9
    flushes = 0
    late_above_shown = 0
    shown_max_at = None
    shown_count_at_flush = 0
    reorder_flushes = 0
    for arr, seq, at in arrivals:
        if shown_max_at is not None and at < shown_max_at:
            late_above_shown += 1
        feed.append({"key": FeedRowKey("s:%d" % seq, at, "sess", seq)})
        if arr - last_flush >= 100:
            last_flush = arr
            flushes += 1
            ordered = _timed(lambda: feed_rows(list(reversed(feed))), flush_ns)  # snapshot list arrives newest-first
            new_order = [it["key"].sequence for it in ordered]
            if prev_order:
                common = set(new_order) & set(prev_order)
                prev_common = [s for s in prev_order if s in common]
                new_common = [s for s in new_order if s in common]
                if prev_common != new_common:
                    reorder_flushes += 1
                moved = sum(1 for a, b in zip(prev_common, new_common) if a != b)
                churn.append(moved / max(1, len(prev_common)))
            prev_order = new_order
            shown_max_at = ordered[0]["key"].at if ordered else None
            shown_count_at_flush = len(ordered)
    # final full-order check (descending at: an inversion is a< b where a precedes b)
    final = feed_rows(feed)
    inversions = sum(1 for a, b in zip(final, final[1:]) if a["key"].at < b["key"].at)
    # deferred queue monotonic guard under the same jittered arrival order
    dq = DeferredQueuePort()
    rejected = sum(0 if dq.offer(seq, 16000) else 1 for _, seq, _ in arrivals)
    # PCM ring: camera/frame producer still paced at 50 fps, consumer alive; platform gap events
    ring = PcmRing()
    gaps = dropped = 0
    for i in range(4500 * 3):
        if i % 500 == 499:
            ring.offer(FRAME_SAMPLES, platform_gap=True)
        else:
            ring.offer(FRAME_SAMPLES)
        f = ring.poll()
        if f and f["gapBefore"]:
            gaps += 1
    return {
        "scenario": "out_of_order_jitter", "events": n, "jitter_ms": jitter_ms,
        "arrival_pairs_out_of_event_order": round(sum(1 for a, b in zip(arrivals, arrivals[1:]) if a[1] > b[1]) / n, 4),
        "flush_feed_rows_us_p50": round(pct(flush_ns, .5) / 1000, 2),
        "flush_feed_rows_us_p95": round(pct(flush_ns, .95) / 1000, 2),
        "order_inversions_after_feed_rows": inversions,
        "late_rows_inserted_above_already_shown": late_above_shown,
        "late_rows_inserted_fraction": round(late_above_shown / n, 4),
        "flushes_with_relative_order_change": reorder_flushes,
        "row_churn_per_flush_mean": round(statistics.fmean(churn), 4) if churn else None,
        "row_churn_per_flush_max": round(max(churn), 4) if churn else None,
        "deferred_offer_rejected_by_monotonic_guard": rejected,
        "deferred_offer_rejected_fraction": round(rejected / n, 4),
        "pcm_ring_gapBefore_frames": gaps,
        "pcm_ring_dropped_frames": ring.dropped_frames,
    }


def scenario_duplicates_overlap(rng):
    """Duplicate revisions and overlapping partial text through LiveRows.project + LiveWordDeltaReducer."""
    n = 10000
    latest_rows = []
    prev_words, shown = [], []
    updates = retractions = same_updates = duplicates = 0
    reducer_ns = []
    stable_before = {}
    base_words = {u: ["토큰%d" % k for k in range(6)] for u in range(n // 3 + 1)}
    cur_utt = -1
    for i in range(n):
        utt = i // 3
        revision = i % 3
        if utt != cur_utt:
            cur_utt = utt
            prev_words, shown = [], []  # LiveWordDeltaReducer is per utterance (StreamingLiveWords.begin resets)
        # a revision widens the prefix (the previous words stay a prefix); every 5th delivery
        # repeats the previous revision verbatim (duplicate / partial overlap)
        words_all = base_words[utt]
        text_words = words_all[: 2 + revision]
        if i % 5 == 4:
            text_words = words_all[: 2 + max(0, revision - 1)]
            duplicates += 1
        tokens = [[0.1 * k, (" " if k else "") + w] for k, w in enumerate(text_words)]
        t0 = time.perf_counter_ns()
        prev_words, shown, changed = word_delta_update(prev_words, shown, tokens)
        reducer_ns.append(time.perf_counter_ns() - t0)
        if changed is None:
            same_updates += 1
        retractions += sum(1 for w_prev in stable_before.get(utt, []) if w_prev not in text_words)
        stable_before[utt] = [w[1] for w in (changed or []) if w[1] and w[2]]
        ended = revision == 2 and utt % 20 == 19
        row = {"key": "utt-%d" % utt, "trackId": "trk-%d" % utt, "streamId": "st-%d" % utt,
               "sourceState": "ENDED" if ended else "ACTIVE", "hasText": True, "showProgress": False,
               "revision": revision, "text": " ".join(text_words), "utterance": utt}
        latest_rows.append(row)
        if len(latest_rows) > 4000:  # snapshot window like a poll over the recent live set
            latest_rows = latest_rows[-4000:]
    projected = live_rows_project(latest_rows)
    keys = [r["key"] for r in projected]
    return {
        "scenario": "duplicates_overlap", "events": n, "snapshot_rows_in": len(latest_rows),
        "projected_rows": len(projected),
        "duplicate_keys_remaining": len(keys) - len(set(keys)),
        "duplicate_deliveries": duplicates,
        "row_reducer_no_change_updates": same_updates,
        "row_reducer_no_change_fraction": round(same_updates / n, 4),
        "stable_word_retractions": retractions,
        "reducer_us_p50": round(pct(reducer_ns, .5) / 1000, 2),
        "reducer_us_p95": round(pct(reducer_ns, .95) / 1000, 2),
    }


def scenario_multi_source(rng):
    """Six lanes (ko final, en final, Rank15 late revision, speaker, rhythm, noise aggregate) -> the
    existing merge path: LiveRows.project + DictationFeedOrder.rows + coalesce on a 10 Hz flush."""
    per_lane = 10000
    events = []
    for i in range(per_lane):
        t = 1000 + i * 2.0
        # ko/en final rows (lanes never merged; lane is kept in id/session)
        events.append((t, "sentence", {"key": FeedRowKey("ko:%d" % i, int(t), "ko", i), "lane": "ko"}))
        events.append((t + 1, "sentence", {"key": FeedRowKey("en:%d" % i, int(t + 1), "en", i), "lane": "en"}))
        # Rank15 revisits a late result for an older utterance (out of order by design)
        events.append((t + 50 if i % 7 == 0 else t, "rank15", {"utterance": i, "rate_bucket": ("1", "1.5", "2", "3")[i % 4], "top1": False}))
        # speaker join result (utterance -> anonymous number), delivered after the final
        events.append((t + 40, "speaker", (i, 1 + (i % 4), [1.0] + [0.0] * 19)))
        # rhythm update on the existing DictationLiveProgress field (5..23 frames)
        events.append((t + 5, "rhythm", {"utterance": i, "estimatedSyllableFrames": 8 + (i % 8)}))
        # noise token aggregate (per second, via the existing bounded status events)
        if i % 50 == 0:
            events.append((t, "noise_status", {"at": int(t), "text": "<noise:white> 12", "hint": "DIFFUSE"}))
    events.sort(key=lambda e: e[0])
    feed, status = [], StatusEventsPort()
    live_snapshot = []
    named = {}
    turns = SpeakerTurns()
    flush_ns, project_ns, speaker_ns = [], [], []
    inversions = 0
    flushes = 0
    last_flush = -1e9
    rank15_seen = {}
    total = len(events)
    for t, kind, payload in events:
        if kind == "sentence":
            feed.append(payload)
            live_snapshot.append({"key": payload["key"].id, "trackId": payload["key"].id, "sourceState": "ACTIVE",
                                  "hasText": True, "showProgress": False, "at": int(t)})
            if len(feed) > ARCHIVE_PAGE * 3:
                feed = feed[-ARCHIVE_PAGE * 3:]  # recent page + live window (bounded like historyPage)
        elif kind == "rank15":
            rank15_seen[payload["utterance"]] = payload["rate_bucket"]  # late revision overwrites (last wins)
        elif kind == "speaker":
            utt, num, emb = payload
            t0 = time.perf_counter_ns()
            turns.assign(emb)
            named = utterances_speakers_voice(named, utt, num)
            speaker_ns.append(time.perf_counter_ns() - t0)
        elif kind == "rhythm":
            pass  # carried on DictationLiveProgress; no re-sort
        elif kind == "noise_status":
            status.add(payload["at"], payload["text"])
        if t - last_flush >= 100:
            last_flush = t
            flushes += 1
            items = list(feed) + [{"key": FeedRowKey("status:%d" % e["id"], e["at"]), "status": e} for e in status.snapshot()]
            t0 = time.perf_counter_ns()
            ordered = feed_rows(items)
            coalesce_adjacent_status(ordered, lambda it: it.get("status") and (it["status"]["text"], it["status"]["error"]), lambda it, c: it)
            flush_ns.append(time.perf_counter_ns() - t0)
            _timed(lambda: live_rows_project(live_snapshot[-500:]), project_ns)
            inv = sum(1 for a, b in zip(ordered, ordered[1:]) if a["key"].at < b["key"].at)
            inversions += inv
    wall = 0.0
    return {
        "scenario": "multi_source_mix", "events": total, "flushes": flushes,
        "lanes": ["ko_final", "en_final", "rank15_late", "speaker", "rhythm", "noise_status"],
        "flush_us_p50": round(pct(flush_ns, .5) / 1000, 2),
        "flush_us_p95": round(pct(flush_ns, .95) / 1000, 2),
        "flush_us_p99": round(pct(flush_ns, .99) / 1000, 2),
        "project_us_p50": round(pct(project_ns, .5) / 1000, 2),
        "speaker_update_us_p50": round(pct(speaker_ns, .5) / 1000, 2),
        "speaker_update_us_p95": round(pct(speaker_ns, .95) / 1000, 2),
        "order_inversions_after_merge": inversions,
        "named_map_size": len(named),
        "feed_bound": ARCHIVE_PAGE * 3,
    }


def scenario_noise_storm(rng):
    """Long noise storm: 100,000 20 ms noise tokens. Tests the two real consumers: the bounded PCM
    ring (tail drop) and the bounded status deque; plus the cost if noise tokens were appended to the
    feed list passed to DictationFeedOrder.rows (the naive hook we must NOT use)."""
    n = 100000
    ring = PcmRing()
    status = StatusEventsPort()
    frames_ok = 0
    # consumer polls 50/s with the same rate; storm means the consumer only polls 1 in 50 frames
    for i in range(n):
        ring.offer(FRAME_SAMPLES)
        if i % 50 == 0 and ring.poll() is not None:
            frames_ok += 1
        if i % 50 == 0:
            status.add(i * 20, "<noise:white>")  # aggregate at 1 Hz
    # cost curve of feed_rows when noise tokens are in the feed list (wrong placement)
    curve = []
    feed = []
    for k in range(1, 50001):
        feed.append({"key": FeedRowKey("noise:%d" % k, k * 20)})
        if k in (1000, 5000, 10000, 20000, 50000):
            t0 = time.perf_counter_ns()
            feed_rows(feed)
            dt = time.perf_counter_ns() - t0
            curve.append({"rows": k, "feed_rows_us": round(dt / 1000, 1)})
    return {
        "scenario": "noise_storm", "noise_token_frames": n,
        "ring_capacity": RING_CAPACITY,
        "ring_dropped_frames": ring.dropped_frames,
        "ring_lost_samples": ring.lost,
        "ring_dropped_fraction": round(ring.dropped_frames / n, 4),
        "ring_peak_samples": ring.peak_samples,
        "ring_frames_delivered": frames_ok,
        "status_events_bounded": len(status.events),
        "status_evicted": status.evicted,
        "feed_rows_cost_if_noise_in_feed": curve,
    }


def scenario_speaker_named_churn(rng):
    """LiveUtteranceSpeakers.voice named-map update (sortedBy+takeLast 256 per update) at cap."""
    n = 3000
    named = {}
    sort_ns = []
    for i in range(n):
        t0 = time.perf_counter_ns()
        named = utterances_speakers_voice(named, i, 1 + (i % 6))
        sort_ns.append(time.perf_counter_ns() - t0)
    # size of the dict copy/insert alone, for comparison (cost of line 84 only)
    plain_ns = []
    plain = {}
    for i in range(n):
        t0 = time.perf_counter_ns()
        plain[i] = 1 + (i % 6)
        if len(plain) > NAMED_MAX:
            plain.pop(next(iter(plain)))
        plain_ns.append(time.perf_counter_ns() - t0)
    return {
        "scenario": "speaker_named_churn", "updates": n, "named_max": NAMED_MAX,
        "voice_update_us_p50": round(pct(sort_ns, .5) / 1000, 2),
        "voice_update_us_p95": round(pct(sort_ns, .95) / 1000, 2),
        "voice_update_us_max": round(max(sort_ns) / 1000, 2),
        "plain_bounded_dict_insert_us_p50": round(pct(plain_ns, .5) / 1000, 2),
        "note": "diagnostic only: plain dict is NOT a replacement, it isolates the cost of LiveSpeakerRows.kt:83-84 sortedBy",
    }


def scenario_final_queue_bound(rng):
    """DictationFinalQueue — DictationFinalQueue.kt:65-133. Single decode thread (ThreadPoolExecutor(1,1)),
    sentences end once per second, each owns ~2.5 s of PCM; boundSamples = 120 s (1,920,000 samples).
    A slow-decode stretch (1.3 s per utterance for 100 utterances) makes owned audio exceed the bound.
    The submit loop then (a) applies a finished head, (b) waits for an unpreviewed head
    (waitedAtBound, blocking the frame worker), or (c) archives a previewed head from its live words
    and abandons its decode (archivedFromLive)."""
    bound = 120 * 16000
    per_utt = 40000  # 2.5 s
    waiting = deque()  # entries: dict(order, done_at, live_text, started, abandoned)
    worker_free = 0.0
    decode_done = {}
    t = 0.0
    stats = {"archived_from_live": 0, "waited_at_bound": 0, "applied": 0, "applied_from_live_words": 0}
    max_waiting = 0
    max_owned_sec = 0.0
    worker_blocked_ms = 0.0
    for order in range(300):
        end_at = order * 1000.0
        dur = 1500.0 if 100 <= order < 280 else (900.0 if order % 7 == 6 else 120.0)
        live_text = None if order % 11 == 3 else "live words %d" % order
        # decode starts on the single worker when it is free; submit order is the end order
        start = max(worker_free, end_at)
        done_at = start + dur
        worker_free = done_at
        entry = {"order": order, "done_at": done_at, "live_text": live_text}
        waiting.append(entry)
        # submit-time bound loop (DictationFinalQueue.kt:67-91)
        owned = len(waiting) * per_utt
        while owned + per_utt > bound:
            oldest = waiting[0]
            if oldest["done_at"] <= end_at:
                waiting.popleft(); stats["applied"] += 1; owned -= per_utt
            elif oldest["live_text"] is None:
                # the head has no live words -> the frame worker waits for its decode (blocking)
                stats["waited_at_bound"] += 1
                worker_blocked_ms += max(0.0, oldest["done_at"] - end_at)
                end_at = max(end_at, oldest["done_at"])
                waiting.popleft(); stats["applied"] += 1; owned -= per_utt
            else:
                waiting.popleft(); stats["archived_from_live"] += 1; owned -= per_utt
        max_waiting = max(max_waiting, len(waiting))
        max_owned_sec = max(max_owned_sec, len(waiting) * per_utt / 16000.0)
    # drain remaining at the end (decodes finish in submit order)
    while waiting:
        e = waiting.popleft()
        stats["applied"] += 1
        if e["live_text"] is not None and e["done_at"] > 300000.0 + 30000.0:
            pass
    return {"scenario": "final_queue_bound", "utterances": 300, "slow_stretch": "order 100..279 at 1500 ms each",
            "bound_seconds": 120, "per_utterance_seconds": 2.5,
            "archived_from_live": stats["archived_from_live"], "waited_at_bound": stats["waited_at_bound"],
            "applied": stats["applied"], "max_waiting": max_waiting, "max_owned_seconds": round(max_owned_sec, 1),
            "worker_blocked_ms_total": round(worker_blocked_ms, 1)}


def run_all():
    rng = random.Random(SEED)
    out = {"schema": "audio-tokens-v2-rt-stress-1", "seed": SEED,
           "scope": "Host CPython line-faithful ports of existing AppBot Kotlin functions; relative cost only, not ART/phone latency",
           "python": sys.version.split()[0]}
    out["burst_spike"] = scenario_burst_spike(rng)
    out["out_of_order_jitter"] = scenario_out_of_order(rng)
    out["duplicates_overlap"] = scenario_duplicates_overlap(rng)
    out["multi_source_mix"] = scenario_multi_source(rng)
    out["noise_storm"] = scenario_noise_storm(rng)
    out["speaker_named_churn"] = scenario_speaker_named_churn(rng)
    out["final_queue_bound"] = scenario_final_queue_bound(rng)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--run", action="store_true", help="run the stress bench (pure Python, no numpy)")
    ap.add_argument("--out", type=Path, default=HERE / "results-rt-stress.json")
    args = ap.parse_args()
    if not args.run:
        sys.exit(_self_test())
    res = run_all()
    args.out.write_text(json.dumps(res, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("wrote", args.out)
    for k in ("burst_spike", "out_of_order_jitter", "duplicates_overlap", "multi_source_mix", "noise_storm",
              "speaker_named_churn", "final_queue_bound"):
        print(k, json.dumps(res[k], ensure_ascii=False)[:400])


if __name__ == "__main__":
    main()
