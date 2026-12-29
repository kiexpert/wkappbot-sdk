// trace_ring.mjs — wk_host/1 trace.span · profile_mark · mandatory_span fixed-size ring
// (Node 24, zero external deps, ESM).
//
// One monotonic time axis for every thread (microseconds). Every recorded span is structural
// metadata only, in a fixed field order:
//   { seq, tid, span_id, parent_id, name, start_us, dur_us, status, mandatory }
// No argument values, no payload/body text and no secret value can enter a span: the API takes
// no payload, the name is sanitized to a fixed charset, and the status is a closed set.
//
// Fixed-size ring: capacity slots are allocated once in the constructor and overwritten in
// place. A full ring overwrites its oldest span and counts it in dropped_spans (no growth).
//
// Mandatory spans (MANDATORY_SPANS) are always recorded, even while the ring is OFF
// (enabled:false, requested by the guest). An ordinary span while OFF returns one shared
// frozen no-op handle: O(1), one branch, zero allocation.

import { performance } from 'node:perf_hooks';
import { threadId as mainThreadId } from 'node:worker_threads';

export const TRACE_SCHEMA = 'wk_host.trace.span/1';
export const SPAN_FIELDS = Object.freeze([
  'seq', 'tid', 'span_id', 'parent_id', 'name', 'start_us', 'dur_us', 'status', 'mandatory',
]);
// Fixed mandatory set: recorded regardless of the guest's enabled:false request.
export const MANDATORY_SPANS = Object.freeze([
  'gate.check', 'asr.decode', 'vault.inject', 'http.fetch',
]);
export const SPAN_STATUSES = Object.freeze(['ok', 'error', 'denied', 'cancelled']);
export const DEFAULT_CAPACITY = 1024;
export const MAX_CAPACITY = 65536;

const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
// A long uninterrupted alphanumeric run is token-shaped (secret/API key): reject it.
const LONG_RUN_RE = /[A-Za-z0-9]{16,}/;
const MANDATORY_SET = new Set(MANDATORY_SPANS);

/** Single monotonic clock for every thread, in microseconds. */
export function monotonicUs() {
  return Math.round(performance.now() * 1000);
}

export function isMandatorySpan(name) {
  return typeof name === 'string' && MANDATORY_SET.has(name);
}

// Shared frozen handle returned for an ordinary span started while OFF (zero allocation).
const NOOP_HANDLE = Object.freeze({
  span_id: 0,
  name: 'noop',
  tid: 0,
  mandatory: false,
  end() { return false; },
});

const safeName = (name) => (typeof name === 'string' && NAME_RE.test(name) && !LONG_RUN_RE.test(name)
  ? name
  : 'invalid');
const safeTid = (tid, fallback) => (Number.isInteger(tid) && tid >= 0 ? tid : fallback);
const safeStatus = (status) => (SPAN_STATUSES.includes(status) ? status : 'ok');

function newSlot() {
  return {
    seq: 0, tid: 0, span_id: 0, parent_id: null, name: '',
    start_us: 0, dur_us: 0, status: 'ok', mandatory: false,
  };
}

class TraceRingImpl {
  #capacity;
  #slots;
  #head = 0;          // next write index
  #count = 0;         // stored spans, <= capacity
  #seq = 0;           // total spans recorded (monotonic, never reset by wrap)
  #nextSpanId = 0;
  #dropped = 0;       // spans overwritten because the ring was full
  #enabled;
  #clock;
  #defaultTid;
  #stacks = new Map(); // tid -> stack of open span_id (parent linkage)
  #slotAllocations;

  constructor({
    capacity = DEFAULT_CAPACITY,
    enabled = true,
    clock = monotonicUs,
    tid = mainThreadId,
  } = {}) {
    const cap = Number.isInteger(capacity) && capacity >= 1 && capacity <= MAX_CAPACITY
      ? capacity
      : DEFAULT_CAPACITY;
    this.#capacity = cap;
    this.#slots = new Array(cap);
    for (let i = 0; i < cap; i++) this.#slots[i] = newSlot();
    this.#slotAllocations = cap; // the only buffer allocation of this ring's lifetime
    this.#enabled = enabled === true;
    this.#clock = typeof clock === 'function' ? clock : monotonicUs;
    this.#defaultTid = Number.isInteger(tid) && tid >= 0 ? tid : 0;
  }

  get enabled() { return this.#enabled; }
  set enabled(v) { this.#enabled = v === true; }

  /** Guest-facing toggle: configure({ enabled: false }) still records mandatory spans. */
  configure(patch = {}) {
    if (patch && typeof patch === 'object' && Object.prototype.hasOwnProperty.call(patch, 'enabled')) {
      this.#enabled = patch.enabled === true;
    }
    return this.#enabled;
  }

  get capacity() { return this.#capacity; }
  get count() { return this.#count; }
  get seq() { return this.#seq; }
  get total_spans() { return this.#seq; }
  get dropped_spans() { return this.#dropped; }
  /** Number of slot objects allocated so far — stays equal to capacity for the ring's lifetime. */
  get allocations() { return this.#slotAllocations; }

  /** Begin a span. OFF + non-mandatory returns the shared no-op handle (O(1), zero allocation). */
  startSpan(name, opts = {}) {
    const mandatory = MANDATORY_SET.has(name) || opts?.mandatory === true;
    if (!this.#enabled && !mandatory) return NOOP_HANDLE;
    return this.#begin(name, opts, mandatory);
  }

  /** Alias of startSpan (begin/end naming). */
  beginSpan(name, opts = {}) {
    return this.startSpan(name, opts);
  }

  #begin(name, opts, mandatory) {
    const tid = safeTid(opts?.tid, this.#defaultTid);
    const spanId = ++this.#nextSpanId;
    const stack = this.#stacks.get(tid);
    let parent = null;
    if (opts && Object.prototype.hasOwnProperty.call(opts, 'parent_id')) {
      parent = Number.isInteger(opts.parent_id) ? opts.parent_id : null;
    } else if (stack && stack.length) {
      parent = stack[stack.length - 1];
    }
    if (!stack) this.#stacks.set(tid, [spanId]);
    else stack.push(spanId);
    const start = this.#clock();
    const nm = safeName(name);
    const ring = this;
    let ended = false;
    return {
      span_id: spanId,
      name: nm,
      tid,
      mandatory,
      end(status = 'ok') {
        if (ended) return false;
        ended = true;
        ring.#finish(tid, spanId, parent, nm, start, mandatory, safeStatus(status));
        return true;
      },
    };
  }

  #finish(tid, spanId, parent, nm, start, mandatory, status) {
    const stack = this.#stacks.get(tid);
    if (stack) {
      for (let i = stack.length - 1; i >= 0; i--) {
        if (stack[i] === spanId) { stack.splice(i, 1); break; }
      }
      if (stack.length === 0) this.#stacks.delete(tid);
    }
    if (!this.#enabled && !mandatory) return; // ordinary span turned OFF before it ended
    const dur = Math.max(0, Math.round(this.#clock() - start));
    this.#commit(tid, spanId, parent, nm, start, dur, status, mandatory);
  }

  /** profile_mark: zero-duration span at the current monotonic instant. */
  mark(name, opts = {}) {
    const mandatory = MANDATORY_SET.has(name) || opts?.mandatory === true;
    if (!this.#enabled && !mandatory) return null; // O(1) OFF skip
    const tid = safeTid(opts?.tid, this.#defaultTid);
    const nm = safeName(name);
    const spanId = ++this.#nextSpanId;
    const stack = this.#stacks.get(tid);
    let parent = null;
    if (opts && Object.prototype.hasOwnProperty.call(opts, 'parent_id')) {
      parent = Number.isInteger(opts.parent_id) ? opts.parent_id : null;
    } else if (stack && stack.length) {
      parent = stack[stack.length - 1];
    }
    const now = this.#clock();
    this.#commit(tid, spanId, parent, nm, now, 0, 'ok', mandatory);
    return spanId;
  }

  /** Async span helper: records ok / error (rethrows) around fn(span_id). */
  async span(name, fn, opts = {}) {
    const h = this.startSpan(name, opts);
    try {
      const result = await fn(h.span_id);
      h.end('ok');
      return result;
    } catch (e) {
      h.end('error');
      throw e;
    }
  }

  /** Synchronous span helper. */
  spanSync(name, fn, opts = {}) {
    const h = this.startSpan(name, opts);
    try {
      const result = fn(h.span_id);
      h.end('ok');
      return result;
    } catch (e) {
      h.end('error');
      throw e;
    }
  }

  #commit(tid, spanId, parent, nm, start, dur, status, mandatory) {
    const idx = this.#head;
    const s = this.#slots[idx];
    this.#seq++;
    s.seq = this.#seq;
    s.tid = tid;
    s.span_id = spanId;
    s.parent_id = parent;
    s.name = nm;
    s.start_us = start;
    s.dur_us = dur;
    s.status = status;
    s.mandatory = mandatory;
    this.#head = (idx + 1) % this.#capacity;
    if (this.#count < this.#capacity) this.#count++;
    else this.#dropped++;
  }

  /** Stored spans, oldest first, as fresh plain objects in SPAN_FIELDS order. */
  snapshot() {
    const out = [];
    const first = (this.#head - this.#count + this.#capacity) % this.#capacity;
    for (let i = 0; i < this.#count; i++) {
      const s = this.#slots[(first + i) % this.#capacity];
      out.push({
        seq: s.seq,
        tid: s.tid,
        span_id: s.span_id,
        parent_id: s.parent_id,
        name: s.name,
        start_us: s.start_us,
        dur_us: s.dur_us,
        status: s.status,
        mandatory: s.mandatory,
      });
    }
    return out;
  }

  toJsonl() {
    return this.snapshot().map((s) => JSON.stringify(s)).join('\n');
  }

  /** Per-thread view of the stored window: { [tid]: { tid, count, total_us, max_us, avg_us } }. */
  summarizeByThread() {
    const acc = new Map();
    const first = (this.#head - this.#count + this.#capacity) % this.#capacity;
    for (let i = 0; i < this.#count; i++) {
      const s = this.#slots[(first + i) % this.#capacity];
      let e = acc.get(s.tid);
      if (!e) {
        e = { tid: s.tid, count: 0, total_us: 0, max_us: 0, avg_us: 0 };
        acc.set(s.tid, e);
      }
      e.count++;
      e.total_us += s.dur_us;
      if (s.dur_us > e.max_us) e.max_us = s.dur_us;
    }
    const out = {};
    for (const tid of [...acc.keys()].sort((a, b) => a - b)) {
      const e = acc.get(tid);
      e.avg_us = Math.round((e.total_us / e.count) * 1000) / 1000;
      out[String(tid)] = e;
    }
    return out;
  }

  /** Clear the stored window and open-span stacks. seq and span_id stay monotonic. */
  reset() {
    this.#head = 0;
    this.#count = 0;
    this.#dropped = 0;
    this.#stacks.clear();
  }
}

export class TraceRing extends TraceRingImpl {}
export { NOOP_HANDLE };
