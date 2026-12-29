// kernel_bus.mjs — wk-kernel-bus reference implementation (schema wk_kernel.bus/1).
//
// Four kernel buses (audio.mix · input.bus · pty.session · timer.watch) on a
// deterministic virtual clock, plus an append-only replay timeline whose rows
// carry ONLY {seq, tid, mono_us, bus, op, payload_hash, redacted}:
// no secret value, no raw audio, no transcript body is ever stored (0 B).
//
// External dependencies: 0 (node:crypto only). Node 24 ESM.
//
// Quick tour:
//   const clock = createVirtualClock();
//   const bus = createKernelBus({ clock, gate });
//   bus.audio.openInput(); bus.audio.subscribe('dictation', onFrame);
//   bus.audio.push(pcmFrame);
//   bus.audio.output(signal);            // audio.out + 0-latency reference loopback
//   bus.input.send({ source: 'wkhush', kind: 'text', text: '...' });
//   bus.pty.spawn({ cols: 80, rows: 24 }); bus.pty.output(id, '...');
//   bus.timer.watch({ after_us: 1000 }, cb); clock.advance(1000);
//   const events = bus.record();
//   bus.replay(events, handlers);        // same seq / mono_us order, same state

import { createHash } from 'node:crypto';

export const SCHEMA = 'wk_kernel.bus/1';
export const RECORD_SCHEMA = 'wk_kernel.bus.event/1';
export const REPLAY_SCHEMA = 'wk_kernel.replay/1';

export const BUS_NAMES = Object.freeze(['audio.mix', 'input.bus', 'pty.session', 'timer.watch']);
export const RECORD_FIELDS = Object.freeze(['seq', 'tid', 'mono_us', 'bus', 'op', 'payload_hash', 'redacted']);
export const INPUT_SOURCES = Object.freeze(['keyboard', 'wkhush', 'wkweb']);
export const INPUT_KINDS = Object.freeze(['key', 'text', 'fill']);

const TOKEN_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$/;
const OP_RE = /^[a-z][a-z0-9_.-]{0,31}$/;
const HEX64_RE = /^[0-9a-f]{64}$/;
const VAULT_ALIAS_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$/;
const REDACTED = '[redacted]';
const DEFAULT_RECORD_CAPACITY = 8192;
const MAX_CSI_PARAMS = 256;

export class KernelBusError extends Error {
  constructor(code, message) {
    super(message || code);
    this.name = 'KernelBusError';
    this.code = code;
  }
}

// ─────────────────────────────────────────────────────────────── helpers

export function canonicalJson(value) {
  if (value === null || typeof value !== 'object') {
    if (value === undefined) return 'null';
    if (typeof value === 'number' && !Number.isFinite(value)) return 'null';
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) return '[' + value.map((v) => canonicalJson(v)).join(',') + ']';
  const keys = Object.keys(value).filter((k) => value[k] !== undefined).sort();
  return '{' + keys.map((k) => JSON.stringify(k) + ':' + canonicalJson(value[k])).join(',') + '}';
}

export function sha256Hex(input) {
  const h = createHash('sha256');
  if (typeof input === 'string') h.update(input, 'utf8');
  else h.update(input);
  return h.digest('hex');
}

function hashJson(value) {
  return sha256Hex(canonicalJson(value));
}

function dataBytes(data) {
  if (typeof data === 'string') return Buffer.from(data, 'utf8');
  if (ArrayBuffer.isView(data)) return Buffer.from(data.buffer, data.byteOffset, data.byteLength);
  if (data instanceof ArrayBuffer) return Buffer.from(data);
  if (Array.isArray(data)) {
    for (const v of data) {
      if (typeof v !== 'number' || !Number.isFinite(v)) {
        throw new KernelBusError('ERR_DATA', 'array data must be finite numbers');
      }
    }
    return Buffer.from(JSON.stringify(data), 'utf8');
  }
  throw new KernelBusError('ERR_DATA', 'unsupported data type');
}

function normalizeToken(value, fallback = null) {
  return typeof value === 'string' && TOKEN_RE.test(value) ? value : fallback;
}

function clampInt(value, min, max, fallback) {
  if (!Number.isInteger(value)) return fallback;
  return Math.max(min, Math.min(max, value));
}

function deny() {
  return { ok: false, err: 'gate_denied' };
}

function pickEvent(raw) {
  if (raw === null || typeof raw !== 'object' || Array.isArray(raw)) {
    throw new KernelBusError('ERR_REPLAY_EVENT', 'event is not an object');
  }
  const { seq, tid, mono_us, bus, op, payload_hash, redacted } = raw;
  if (!Number.isInteger(seq) || seq < 1) throw new KernelBusError('ERR_REPLAY_EVENT', 'seq must be integer >= 1');
  if (!Number.isInteger(tid) || tid < 0) throw new KernelBusError('ERR_REPLAY_EVENT', 'tid must be integer >= 0');
  if (!Number.isInteger(mono_us) || mono_us < 0) throw new KernelBusError('ERR_REPLAY_EVENT', 'mono_us must be integer >= 0');
  if (!BUS_NAMES.includes(bus)) throw new KernelBusError('ERR_REPLAY_EVENT', 'unknown bus');
  if (typeof op !== 'string' || !OP_RE.test(op)) throw new KernelBusError('ERR_REPLAY_EVENT', 'bad op');
  if (typeof payload_hash !== 'string' || !HEX64_RE.test(payload_hash)) throw new KernelBusError('ERR_REPLAY_EVENT', 'bad payload_hash');
  if (typeof redacted !== 'boolean') throw new KernelBusError('ERR_REPLAY_EVENT', 'redacted must be boolean');
  return { seq, tid, mono_us, bus, op, payload_hash, redacted };
}

function cloneJson(value) {
  if (value === undefined) return undefined;
  return JSON.parse(JSON.stringify(value));
}

// ─────────────────────────────────────────────────────── virtual clock

// Deterministic discrete-event clock in integer microseconds.
// Timers fire in (due_us, registration order) order while time is advanced;
// during a timer callback clock.nowUs() === due_us.
export function createVirtualClock(options = {}) {
  let now = Number.isSafeInteger(options.start_us) && options.start_us >= 0 ? options.start_us : 0;
  let nextId = 1;
  let order = 0;
  const timers = new Map(); // id -> { id, due_us, order, fn }

  function schedule(due_us, fn) {
    if (!Number.isSafeInteger(due_us) || due_us < 0) throw new KernelBusError('ERR_CLOCK_ARG', 'due_us must be an integer >= 0');
    if (typeof fn !== 'function') throw new KernelBusError('ERR_CLOCK_ARG', 'timer fn must be a function');
    if (due_us < now) throw new KernelBusError('ERR_CLOCK_PAST', `due_us ${due_us} is before now ${now}`);
    const id = nextId++;
    timers.set(id, { id, due_us, order: order++, fn });
    return id;
  }

  function cancel(id) {
    return timers.delete(id);
  }

  function earliest(limitUs) {
    let best = null;
    for (const t of timers.values()) {
      if (t.due_us > limitUs) continue;
      if (best === null || t.due_us < best.due_us || (t.due_us === best.due_us && t.order < best.order)) best = t;
    }
    return best;
  }

  function advanceTo(target) {
    if (!Number.isSafeInteger(target)) throw new KernelBusError('ERR_CLOCK_ARG', 'target must be an integer');
    if (target < now) throw new KernelBusError('ERR_CLOCK_BACKWARD', `clock cannot go backward (${target} < ${now})`);
    const from = now;
    let fired = 0;
    for (;;) {
      const t = earliest(target);
      if (t === null) break;
      timers.delete(t.id);
      if (t.due_us > now) now = t.due_us;
      fired += 1;
      t.fn(now);
    }
    now = Math.max(now, target); // a callback may have advanced further
    return { from_us: from, to_us: target, fired };
  }

  function advance(delta_us) {
    if (!Number.isInteger(delta_us) || delta_us < 0) throw new KernelBusError('ERR_CLOCK_ARG', 'delta_us must be an integer >= 0');
    return advanceTo(now + delta_us);
  }

  // Replay/seek only: move the clock to an absolute time without firing timers.
  function seekTo(us) {
    if (!Number.isInteger(us) || us < 0) throw new KernelBusError('ERR_CLOCK_ARG', 'us must be an integer >= 0');
    if (us < now) throw new KernelBusError('ERR_CLOCK_BACKWARD', `clock cannot go backward (${us} < ${now})`);
    now = us;
    return now;
  }

  return {
    nowUs: () => now,
    schedule,
    cancel,
    advance,
    advanceTo,
    seekTo,
    pending: () => timers.size,
  };
}

// ────────────────────────────────────────────────────── ANSI screen

// One-screen projection of an ANSI stream (cols x rows). SGR and other
// non-cursor sequences are ignored; cursor moves, clear/erase, CR/LF/BS/TAB
// and line wrap/scroll are modelled.
function createScreen(cols, rows) {
  const grid = Array.from({ length: rows }, () => new Array(cols).fill(' '));
  let r = 0;
  let c = 0;
  let saved = { r: 0, c: 0 };

  function scrollUp() {
    grid.shift();
    grid.push(new Array(cols).fill(' '));
  }

  function newline() {
    r += 1;
    if (r >= rows) {
      scrollUp();
      r = rows - 1;
    }
  }

  function put(ch) {
    if (c >= cols) {
      c = 0;
      newline();
    }
    grid[r][c] = ch;
    c += 1;
  }

  function applyCsi(params, final) {
    // Private (< = > ?) and intermediate-byte forms are different commands;
    // only DECSED/DECSEL (?J, ?K) still erase.
    if (/^[<=>]|[ -/]/.test(params) || (params[0] === '?' && final !== 'J' && final !== 'K')) return;
    const nums = params
      .replace(/[?>=!]/g, '')
      .split(';')
      .map((s) => Number.parseInt(s, 10));
    const p0 = Number.isFinite(nums[0]) ? nums[0] : 0;
    switch (final) {
      case 'H':
      case 'f': {
        const pr = (Number.isFinite(nums[0]) && nums[0] > 0 ? nums[0] : 1) - 1;
        const pc = (Number.isFinite(nums[1]) && nums[1] > 0 ? nums[1] : 1) - 1;
        r = Math.max(0, Math.min(rows - 1, pr));
        c = Math.max(0, Math.min(cols - 1, pc));
        break;
      }
      case 'A':
        r = Math.max(0, r - (p0 || 1));
        break;
      case 'B':
        r = Math.min(rows - 1, r + (p0 || 1));
        break;
      case 'C':
        c = Math.min(cols - 1, c + (p0 || 1));
        break;
      case 'D':
        c = Math.max(0, c - (p0 || 1));
        break;
      case 'G':
        c = Math.max(0, Math.min(cols - 1, (p0 || 1) - 1));
        break;
      case 'd':
        r = Math.max(0, Math.min(rows - 1, (p0 || 1) - 1));
        break;
      case 'J':
        if (p0 === 2 || p0 === 3) {
          for (const row of grid) row.fill(' ');
          r = 0;
          c = 0;
        } else if (p0 === 0) {
          for (let cc = c; cc < cols; cc += 1) grid[r][cc] = ' ';
          for (let rr = r + 1; rr < rows; rr += 1) grid[rr].fill(' ');
        } else if (p0 === 1) {
          for (let rr = 0; rr < r; rr += 1) grid[rr].fill(' ');
          for (let cc = 0; cc < cols && cc <= c; cc += 1) grid[r][cc] = ' ';
        }
        break;
      case 'K':
        if (p0 === 0) {
          for (let cc = c; cc < cols; cc += 1) grid[r][cc] = ' ';
        } else if (p0 === 1) {
          for (let cc = 0; cc < cols && cc <= c; cc += 1) grid[r][cc] = ' ';
        } else if (p0 === 2) {
          grid[r].fill(' ');
        }
        break;
      case 's':
        saved = { r, c };
        break;
      case 'u':
        r = saved.r;
        c = saved.c;
        break;
      default:
        // m (SGR), h/l (modes), r (scroll region), ... ignored on purpose
        break;
    }
  }

  // Escape parser state survives chunk boundaries and stays bounded.
  let mode = 'ground'; // ground | esc | nf | csi | str
  let params = '';

  function escapeByte(ch) {
    if (mode === 'str') {
      // OSC/DCS/SOS/PM/APC payload: swallow until BEL, CAN or SUB (ESC ends it too).
      if (ch === '\x07' || ch === '\x18' || ch === '\x1a') mode = 'ground';
    } else if (mode === 'csi') {
      if (ch >= '@' && ch <= '~') {
        if (params.length <= MAX_CSI_PARAMS) applyCsi(params, ch);
        mode = 'ground';
      } else if (params.length <= MAX_CSI_PARAMS) {
        params += ch;
      }
    } else if (mode === 'esc' && ch === '[') {
      mode = 'csi';
      params = '';
    } else if (mode === 'esc' && ']PX^_'.includes(ch)) {
      mode = 'str';
    } else {
      // ESC intermediates (e.g. ESC ( B) then one final byte: ignored.
      mode = ch >= ' ' && ch <= '/' ? 'nf' : 'ground';
    }
  }

  function feed(text) {
    let i = 0;
    while (i < text.length) {
      const ch = text[i];
      if (ch === '\x1b') {
        mode = 'esc';
        i += 1;
        continue;
      }
      if (mode !== 'ground') {
        escapeByte(ch);
        i += 1;
        continue;
      }
      if (ch === '\n') {
        newline();
        i += 1;
        continue;
      }
      if (ch === '\r') {
        c = 0;
        i += 1;
        continue;
      }
      if (ch === '\b') {
        if (c > 0) c -= 1;
        i += 1;
        continue;
      }
      if (ch === '\t') {
        c = Math.min(cols - 1, (Math.floor(c / 8) + 1) * 8);
        i += 1;
        continue;
      }
      if (ch === '\x07') {
        i += 1;
        continue;
      }
      const cp = text.codePointAt(i);
      const s = String.fromCodePoint(cp);
      put(s);
      i += s.length;
    }
  }

  return {
    feed,
    lines: () => grid.map((row) => row.join('').replace(/\s+$/u, '')),
    cursor: () => ({ row: r, col: c }),
  };
}

// ───────────────────────────────────────────────────────── kernel bus

export function createKernelBus(options = {}) {
  const clock =
    options.clock && typeof options.clock.nowUs === 'function' && typeof options.clock.advanceTo === 'function'
      ? options.clock
      : createVirtualClock();
  const gate = typeof options.gate === 'function' ? options.gate : null;
  const tid = Number.isInteger(options.tid) && options.tid >= 0 ? options.tid : 0;
  const capacity = Number.isInteger(options.record_capacity) && options.record_capacity > 0 ? options.record_capacity : DEFAULT_RECORD_CAPACITY;

  // journal ───────────────────────────────────────────────────────────
  const journal = [];
  let droppedRecords = 0;
  let seq = 0;

  function record(bus, op, payloadHash, redacted) {
    seq += 1;
    const ev = { seq, tid, mono_us: clock.nowUs(), bus, op, payload_hash: payloadHash, redacted: redacted === true };
    if (journal.length >= capacity) {
      journal.shift();
      droppedRecords += 1;
    }
    journal.push(ev);
    return ev;
  }

  function recordSnapshot() {
    return journal.map((e) => ({ ...e }));
  }

  function jsonl() {
    return journal.map((e) => JSON.stringify(e)).join('\n');
  }

  function gateAllows(bus, op, meta = {}) {
    if (!gate) return true;
    try {
      const decision = gate({ bus, op, tid, meta: { ...meta } });
      if (decision === true) return true;
      if (decision && typeof decision === 'object' && decision.allow === true) return true;
      return false;
    } catch {
      return false; // fail closed
    }
  }

  // ── audio.mix ───────────────────────────────────────────────────
  const audio = {
    input_open: false,
    input_source: null,
    muted: false,
    subscribers: new Map(), // consumer -> { onFrame, frames }
    outSubs: new Map(),
    refTaps: new Map(),
    frame_seq: 0,
    output_seq: 0,
    ref_seq: 0,
    frames: 0,
    delivered_total: 0,
    outputs: 0,
    refs: 0,
  };

  const audioApi = {
    openInput(opts = {}) {
      if (!gateAllows('audio.mix', 'open', {})) return deny();
      if (audio.input_open) return { ok: false, err: 'audio_in_already_open' };
      const source = opts.source === undefined ? 'mic' : normalizeToken(opts.source, 'unknown') ?? 'unknown';
      audio.input_open = true;
      audio.input_source = source;
      record('audio.mix', 'open', hashJson({ source }), false);
      return { ok: true, source };
    },

    closeInput() {
      if (!gateAllows('audio.mix', 'close', {})) return deny();
      if (!audio.input_open) return { ok: false, err: 'audio_in_not_open' };
      const source = audio.input_source;
      audio.input_open = false;
      audio.input_source = null;
      record('audio.mix', 'close', hashJson({ source }), false);
      return { ok: true };
    },

    subscribe(consumer, onFrame) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (typeof onFrame !== 'function') return { ok: false, err: 'bad_handler' };
      if (!gateAllows('audio.mix', 'subscribe', { consumer: name })) return deny();
      if (audio.subscribers.has(name)) return { ok: false, err: 'consumer_exists' };
      audio.subscribers.set(name, { onFrame, frames: 0 });
      record('audio.mix', 'subscribe', hashJson({ consumer: name }), false);
      const self = audioApi;
      return {
        ok: true,
        consumer: name,
        unsubscribe: () => self.unsubscribe(name),
      };
    },

    unsubscribe(consumer) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (!gateAllows('audio.mix', 'unsubscribe', { consumer: name })) return deny();
      if (!audio.subscribers.has(name)) return { ok: false, err: 'no_such_consumer' };
      audio.subscribers.delete(name);
      record('audio.mix', 'unsubscribe', hashJson({ consumer: name }), false);
      return { ok: true, removed: true };
    },

    push(frame, _opts = {}) {
      if (!gateAllows('audio.mix', 'frame', {})) return deny();
      if (!audio.input_open) return { ok: false, err: 'audio_in_not_open' };
      let bytes;
      try {
        bytes = dataBytes(frame);
      } catch {
        return { ok: false, err: 'bad_frame' };
      }
      if (bytes.length === 0) return { ok: false, err: 'empty_frame' };
      audio.frame_seq += 1;
      audio.frames += 1;
      const fseq = audio.frame_seq;
      const mono_us = clock.nowUs();
      if (audio.muted) {
        // Muted: raw audio is neither delivered nor hashed — only the fact is recorded.
        record('audio.mix', 'frame', hashJson({ frame_seq: fseq, bytes: bytes.length, muted: true }), false);
        return { ok: true, frame_seq: fseq, delivered: 0, muted: true, consumers: [] };
      }
      record('audio.mix', 'frame', sha256Hex(bytes), false);
      let delivered = 0;
      const consumers = [];
      const errors = [];
      for (const [name, sub] of [...audio.subscribers]) {
        delivered += 1;
        sub.frames += 1;
        consumers.push(name);
        try {
          sub.onFrame({ frame_seq: fseq, mono_us, bytes: bytes.length, data: frame }, { consumer: name });
        } catch {
          errors.push(name);
        }
      }
      audio.delivered_total += delivered;
      return { ok: true, frame_seq: fseq, delivered, muted: false, consumers, errors };
    },

    mute(reason = 'user') {
      const why = normalizeToken(reason, 'user') ?? 'user';
      if (!gateAllows('audio.mix', 'mute', { reason: why })) return deny();
      if (audio.muted) return { ok: true, muted: true, changed: false };
      audio.muted = true;
      record('audio.mix', 'mute', hashJson({ reason: why }), false);
      return { ok: true, muted: true, changed: true };
    },

    unmute() {
      if (!gateAllows('audio.mix', 'unmute', {})) return deny();
      if (!audio.muted) return { ok: true, muted: false, changed: false };
      audio.muted = false;
      record('audio.mix', 'unmute', hashJson({}), false);
      return { ok: true, muted: false, changed: true };
    },

    get muted() {
      return audio.muted;
    },

    output(signal, _opts = {}) {
      if (!gateAllows('audio.mix', 'output', {})) return deny();
      let bytes;
      try {
        bytes = dataBytes(signal);
      } catch {
        return { ok: false, err: 'bad_signal' };
      }
      if (bytes.length === 0) return { ok: false, err: 'empty_signal' };
      audio.output_seq += 1;
      const oseq = audio.output_seq;
      audio.outputs += 1;
      const mono_us = clock.nowUs();
      record('audio.mix', 'output', sha256Hex(bytes), false);
      const outTargets = [...audio.outSubs];
      const refTargets = [...audio.refTaps];
      let deliveredOut = 0;
      const outErrors = [];
      for (const [name, fn] of outTargets) {
        deliveredOut += 1;
        try {
          fn({ output_seq: oseq, mono_us, bytes: bytes.length, data: signal }, { consumer: name });
        } catch {
          outErrors.push(name);
        }
      }
      audio.ref_seq += 1;
      const rseq = audio.ref_seq;
      let deliveredRef = 0;
      const refErrors = [];
      for (const [name, fn] of refTargets) {
        deliveredRef += 1;
        try {
          // Reference loopback: same signal, same monotonic instant, delay 0.
          fn({ ref_seq: rseq, output_seq: oseq, mono_us, delay_us: 0, bytes: bytes.length, data: signal }, { consumer: name });
        } catch {
          refErrors.push(name);
        }
      }
      audio.refs += deliveredRef;
      return { ok: true, output_seq: oseq, mono_us, delivered_out: deliveredOut, delivered_ref: deliveredRef, delay_us: 0, out_errors: outErrors, ref_errors: refErrors };
    },

    subscribeOutput(consumer, onSignal) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (typeof onSignal !== 'function') return { ok: false, err: 'bad_handler' };
      if (!gateAllows('audio.mix', 'subscribe_out', { consumer: name })) return deny();
      if (audio.outSubs.has(name)) return { ok: false, err: 'consumer_exists' };
      audio.outSubs.set(name, onSignal);
      record('audio.mix', 'subscribe_out', hashJson({ consumer: name }), false);
      const self = audioApi;
      return { ok: true, consumer: name, unsubscribe: () => self.unsubscribeOutput(name) };
    },

    unsubscribeOutput(consumer) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (!gateAllows('audio.mix', 'unsubscribe_out', { consumer: name })) return deny();
      if (!audio.outSubs.has(name)) return { ok: false, err: 'no_such_consumer' };
      audio.outSubs.delete(name);
      record('audio.mix', 'unsubscribe_out', hashJson({ consumer: name }), false);
      return { ok: true, removed: true };
    },

    tapReference(consumer, onRef) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (typeof onRef !== 'function') return { ok: false, err: 'bad_handler' };
      if (!gateAllows('audio.mix', 'tap_ref', { consumer: name })) return deny();
      if (audio.refTaps.has(name)) return { ok: false, err: 'consumer_exists' };
      audio.refTaps.set(name, onRef);
      record('audio.mix', 'tap_ref', hashJson({ consumer: name }), false);
      const self = audioApi;
      return { ok: true, consumer: name, unsubscribe: () => self.untapReference(name) };
    },

    untapReference(consumer) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (!gateAllows('audio.mix', 'untap_ref', { consumer: name })) return deny();
      if (!audio.refTaps.has(name)) return { ok: false, err: 'no_such_consumer' };
      audio.refTaps.delete(name);
      record('audio.mix', 'untap_ref', hashJson({ consumer: name }), false);
      return { ok: true, removed: true };
    },

    stats() {
      return {
        input_open: audio.input_open,
        input_source: audio.input_source,
        muted: audio.muted,
        input_subscribers: [...audio.subscribers.keys()],
        output_subscribers: [...audio.outSubs.keys()],
        reference_taps: [...audio.refTaps.keys()],
        frames: audio.frames,
        delivered_total: audio.delivered_total,
        outputs: audio.outputs,
        refs: audio.refs,
      };
    },
  };

  // ── input.bus ───────────────────────────────────────────────────
  const input = {
    subscribers: new Map(),
    vaultSink: null,
    counts: { key: 0, text: 0, fill: 0 },
    masked: 0,
    delivered_total: 0,
    vault_injections: 0,
  };

  const inputApi = {
    // Single ingress for keyboard, wkhush whisper and wkweb fill.
    send(entry, _opts = {}) {
      if (entry === null || typeof entry !== 'object' || Array.isArray(entry)) return { ok: false, err: 'bad_input' };
      const source = entry.source;
      if (!INPUT_SOURCES.includes(source)) return { ok: false, err: 'bad_source' };
      const kind = entry.kind;
      if (!INPUT_KINDS.includes(kind)) return { ok: false, err: 'bad_kind' };
      // Read each caller property once, and fail closed on odd secret/vault types.
      const flag = entry.secret;
      const vault = entry.vault;
      const secret = Boolean(flag) || (vault !== undefined && vault !== null && vault !== false);
      const alias = typeof vault === 'string' && VAULT_ALIAS_RE.test(vault) ? vault : null;
      if (!gateAllows('input.bus', kind, { source, kind })) return deny();

      const fields = {};
      for (const f of ['target', 'key', 'text', 'value']) {
        const v = entry[f];
        if (v === undefined) continue;
        if (typeof v !== 'string') return { ok: false, err: 'bad_field' };
        fields[f] = v;
      }
      const secretValue = fields.value ?? fields.text ?? fields.key ?? null;
      if (secret) {
        for (const k of ['key', 'text', 'value']) if (k in fields) fields[k] = REDACTED;
      }
      const maskedPayload = { source, kind, ...fields };
      if (secret) maskedPayload.masked = true;
      if (alias) maskedPayload.vault = alias;

      const ev = record('input.bus', kind, hashJson(maskedPayload), secret);
      input.counts[kind] += 1;
      if (secret) input.masked += 1;
      const targets = [...input.subscribers];

      // The one vault injection point: the raw secret goes here and nowhere else.
      if (secret && input.vaultSink) {
        input.vault_injections += 1;
        try {
          const pending = input.vaultSink({ source, kind, target: fields.target ?? null, alias }, secretValue);
          if (typeof pending?.then === 'function') pending.then(undefined, () => {});
        } catch {
          // a failing sink must not leak the value into the bus journal
        }
      }

      const deliveredEvent = { seq: ev.seq, mono_us: ev.mono_us, source, kind, ...fields };
      if (alias) deliveredEvent.vault = alias;
      if (secret) deliveredEvent.masked = true;

      let delivered = 0;
      for (const [name, fn] of targets) {
        delivered += 1;
        try {
          fn({ ...deliveredEvent }, { consumer: name });
        } catch {
          // a failing subscriber does not block the others
        }
      }
      input.delivered_total += delivered;
      return { ok: true, seq: ev.seq, masked: secret, delivered };
    },

    subscribe(consumer, fn) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (typeof fn !== 'function') return { ok: false, err: 'bad_handler' };
      if (!gateAllows('input.bus', 'subscribe', { consumer: name })) return deny();
      if (input.subscribers.has(name)) return { ok: false, err: 'consumer_exists' };
      input.subscribers.set(name, fn);
      record('input.bus', 'subscribe', hashJson({ consumer: name }), false);
      const self = inputApi;
      return { ok: true, consumer: name, unsubscribe: () => self.unsubscribe(name) };
    },

    unsubscribe(consumer) {
      const name = normalizeToken(consumer, null);
      if (!name) return { ok: false, err: 'bad_consumer' };
      if (!gateAllows('input.bus', 'unsubscribe', { consumer: name })) return deny();
      if (!input.subscribers.has(name)) return { ok: false, err: 'no_such_consumer' };
      input.subscribers.delete(name);
      record('input.bus', 'unsubscribe', hashJson({ consumer: name }), false);
      return { ok: true, removed: true };
    },

    setVaultSink(fn) {
      if (typeof fn !== 'function') {
        input.vaultSink = null;
        return { ok: true, cleared: true };
      }
      input.vaultSink = fn;
      return { ok: true };
    },

    stats() {
      return {
        subscribers: [...input.subscribers.keys()],
        counts: { ...input.counts },
        masked: input.masked,
        delivered_total: input.delivered_total,
        vault_injections: input.vault_injections,
      };
    },
  };

  // ── pty.session ─────────────────────────────────────────────────
  const pty = {
    opened: 0,
    writes: 0,
    chunks: 0,
    exits: 0,
    timeouts: 0,
    kills: 0,
    next_id: 1,
  };
  const ptySessions = new Map(); // active + exited (screen retained)
  const reclaimed = new Set(); // timeout/kill: everything freed

  function ptyLookup(id) {
    const s = ptySessions.get(id);
    if (s) return { ok: true, s };
    if (reclaimed.has(id)) return { ok: false, err: 'session_reclaimed' };
    return { ok: false, err: 'no_such_session' };
  }

  function ptyOnTimeout(id) {
    const s = ptySessions.get(id);
    if (!s || s.state !== 'running') return;
    s.timeoutTimer = null;
    s.state = 'timeout';
    pty.timeouts += 1;
    record('pty.session', 'timeout', hashJson({ session_id: id }), false);
    const listeners = [...s.exitListeners];
    s.exitListeners.clear();
    s.dataListeners.clear();
    ptySessions.delete(id);
    reclaimed.add(id);
    for (const fn of listeners) {
      try {
        fn({ session_id: id, code: null, reason: 'timeout' });
      } catch {
        // listener errors never block reclamation
      }
    }
  }

  const ptyApi = {
    spawn(opts = {}) {
      const cols = clampInt(opts.cols, 1, 500, 80);
      const rows = clampInt(opts.rows, 1, 200, 24);
      let timeout_us = null;
      if (opts.timeout_us !== undefined && opts.timeout_us !== null) {
        if (!Number.isInteger(opts.timeout_us) || opts.timeout_us < 0 || !Number.isSafeInteger(clock.nowUs() + opts.timeout_us)) return { ok: false, err: 'bad_timeout' };
        timeout_us = opts.timeout_us;
      }
      const cmd = typeof opts.cmd === 'string' ? opts.cmd : 'pty';
      if (!gateAllows('pty.session', 'spawn', { cols, rows, timeout: timeout_us !== null })) return deny();
      const id = pty.next_id;
      pty.next_id += 1;
      const s = {
        session_id: id,
        cols,
        rows,
        state: 'running',
        exit_code: null,
        reason: null,
        chunks: 0,
        bytes: 0,
        writes: 0,
        screen: createScreen(cols, rows),
        decoder: new TextDecoder('utf-8', { ignoreBOM: true }),
        dataListeners: new Set(),
        exitListeners: new Set(),
        timeoutTimer: null,
        timeout_us,
      };
      ptySessions.set(id, s);
      pty.opened += 1;
      record('pty.session', 'spawn', hashJson({ cols, rows, timeout_us, cmd }), false);
      if (timeout_us !== null) {
        s.timeoutTimer = clock.schedule(clock.nowUs() + timeout_us, () => ptyOnTimeout(id));
      }
      return { ok: true, session_id: id, cols, rows, timeout_us };
    },

    write(id, data) {
      if (!gateAllows('pty.session', 'write', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      let bytes;
      try {
        bytes = dataBytes(data);
      } catch {
        return { ok: false, err: 'bad_data' };
      }
      pty.writes += 1;
      s.writes += 1;
      // keys arrive one at a time and a plain hash of one key can be reversed: the ledger keeps the size only
      record('pty.session', 'write', hashJson({ bytes: bytes.length }), false);
      return { ok: true, session_id: id, bytes: bytes.length };
    },

    output(id, chunk) {
      if (!gateAllows('pty.session', 'output', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      if (typeof chunk !== 'string' && !ArrayBuffer.isView(chunk) && !(chunk instanceof ArrayBuffer)) return { ok: false, err: 'bad_chunk' };
      let raw;
      try {
        raw = dataBytes(chunk);
      } catch {
        return { ok: false, err: 'bad_chunk' };
      }
      if (raw.length === 0) return { ok: false, err: 'empty_chunk' };
      s.chunks += 1;
      s.bytes += raw.length;
      pty.chunks += 1;
      const chunkSeq = s.chunks;
      const mono_us = clock.nowUs();
      // A string chunk flushes any partial UTF-8 sequence left by byte chunks.
      s.screen.feed(typeof chunk === 'string' ? s.decoder.decode() + chunk : s.decoder.decode(raw, { stream: true }));
      record('pty.session', 'output', hashJson({ bytes: raw.length }), false); // echo of typed keys: size only
      let delivered = 0;
      for (const fn of [...s.dataListeners]) {
        delivered += 1;
        try {
          fn(chunk, { session_id: id, chunk_seq: chunkSeq, mono_us });
        } catch {
          // a failing listener does not stop the stream
        }
      }
      return { ok: true, session_id: id, chunk_seq: chunkSeq, bytes: raw.length, delivered };
    },

    onData(id, fn) {
      if (typeof fn !== 'function') return { ok: false, err: 'bad_handler' };
      if (!gateAllows('pty.session', 'on_data', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      s.dataListeners.add(fn);
      return {
        ok: true,
        unsubscribe: () => {
          s.dataListeners.delete(fn);
          return { ok: true };
        },
      };
    },

    onExit(id, fn) {
      if (typeof fn !== 'function') return { ok: false, err: 'bad_handler' };
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      s.exitListeners.add(fn);
      return {
        ok: true,
        unsubscribe: () => {
          s.exitListeners.delete(fn);
          return { ok: true };
        },
      };
    },

    exit(id, code = 0) {
      if (!gateAllows('pty.session', 'exit', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      const exitCode = Number.isInteger(code) ? code : 0;
      s.state = 'exited';
      s.exit_code = exitCode;
      s.reason = 'exit';
      if (s.timeoutTimer !== null) {
        clock.cancel(s.timeoutTimer);
        s.timeoutTimer = null;
      }
      pty.exits += 1;
      record('pty.session', 'exit', hashJson({ session_id: id, code: exitCode }), false);
      const listeners = [...s.exitListeners];
      s.exitListeners.clear();
      s.dataListeners.clear();
      for (const fn of listeners) {
        try {
          fn({ session_id: id, code: exitCode, reason: 'exit' });
        } catch {
          // ignore listener errors
        }
      }
      return { ok: true, session_id: id, state: 'exited', code: exitCode };
    },

    kill(id) {
      if (!gateAllows('pty.session', 'kill', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      if (s.state !== 'running') return { ok: false, err: 'session_not_running' };
      if (s.timeoutTimer !== null) {
        clock.cancel(s.timeoutTimer);
        s.timeoutTimer = null;
      }
      s.state = 'killed';
      s.reason = 'killed';
      pty.kills += 1;
      record('pty.session', 'kill', hashJson({ session_id: id }), false);
      const listeners = [...s.exitListeners];
      s.exitListeners.clear();
      s.dataListeners.clear();
      ptySessions.delete(id);
      reclaimed.add(id);
      for (const fn of listeners) {
        try {
          fn({ session_id: id, code: null, reason: 'killed' });
        } catch {
          // ignore listener errors
        }
      }
      return { ok: true, session_id: id, state: 'killed' };
    },

    session(id) {
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      return {
        ok: true,
        session_id: s.session_id,
        state: s.state,
        cols: s.cols,
        rows: s.rows,
        chunks: s.chunks,
        bytes: s.bytes,
        writes: s.writes,
        exit_code: s.exit_code,
        reason: s.reason,
      };
    },

    screen(id) {
      if (!gateAllows('pty.session', 'screen', { session_id: id })) return deny();
      const found = ptyLookup(id);
      if (!found.ok) return { ok: false, err: found.err };
      const s = found.s;
      return {
        ok: true,
        session_id: id,
        state: s.state,
        cols: s.cols,
        rows: s.rows,
        lines: s.screen.lines(),
        cursor: s.screen.cursor(),
      };
    },

    stats() {
      let active = 0;
      for (const s of ptySessions.values()) if (s.state === 'running') active += 1;
      return {
        active,
        opened: pty.opened,
        writes: pty.writes,
        chunks: pty.chunks,
        exits: pty.exits,
        timeouts: pty.timeouts,
        kills: pty.kills,
      };
    },
  };

  // ── timer.watch ─────────────────────────────────────────────────
  const timerWatchers = new Map(); // id -> watcher
  const timerStats = { watches: 0, fires: 0, cancels: 0, dones: 0 };
  let timerSeq = 0;

  function timerFinish(w) {
    if (w.timerId !== null) {
      clock.cancel(w.timerId);
      w.timerId = null;
    }
    w.active = false;
    timerWatchers.delete(w.id);
    timerStats.dones += 1;
    record('timer.watch', 'done', hashJson({ id: w.id, attempts: w.attempt }), false);
  }

  function timerFire(id) {
    const w = timerWatchers.get(id);
    if (!w || !w.active) return;
    w.timerId = null;
    w.attempt += 1;
    const mono = clock.nowUs();
    timerStats.fires += 1;
    record('timer.watch', 'fire', hashJson({ id, attempt: w.attempt }), false);
    let ret;
    if (w.handler) {
      try {
        ret = w.handler({
          id,
          attempt: w.attempt,
          due_us: w.due_us,
          mono_us: mono,
          retries_left: Math.max(0, w.retries - (w.attempt - 1)),
        });
      } catch {
        // a failing handler counts as "no answer", like other bus listeners
      }
    }
    if (timerWatchers.get(id) !== w) return; // cancelled (or replaced) by the handler
    if (ret === 'stop') {
      timerFinish(w);
      return;
    }
    // Re-arm, or finish when the next deadline is not an exact future integer.
    const rearm = (delay) => {
      const due = Math.max(clock.nowUs(), mono + delay);
      if (!Number.isSafeInteger(due)) return timerFinish(w);
      w.due_us = due;
      w.timerId = clock.schedule(due, () => timerFire(id));
    };
    if (w.repeat_us > 0) {
      rearm(w.repeat_us);
      return;
    }
    if (ret === 'retry' && w.attempt <= w.retries) {
      let delay = w.backoff_us === 0 ? 0 : w.backoff_us * 2 ** (w.attempt - 1);
      if (w.max_backoff_us !== null) delay = Math.min(delay, w.max_backoff_us);
      rearm(delay);
      return;
    }
    timerFinish(w);
  }

  const timerApi = {
    watch(spec = {}, handler = null) {
      if (spec === null || typeof spec !== 'object' || Array.isArray(spec)) return { ok: false, err: 'bad_timer' };
      if (!Number.isInteger(spec.after_us) || spec.after_us < 0 || !Number.isSafeInteger(clock.nowUs() + spec.after_us)) return { ok: false, err: 'bad_timer' };
      let repeat = 0;
      if (spec.repeat_us !== undefined && spec.repeat_us !== null) {
        if (!Number.isSafeInteger(spec.repeat_us) || spec.repeat_us <= 0) return { ok: false, err: 'bad_timer' };
        repeat = spec.repeat_us;
      }
      let retries = 0;
      if (spec.retries !== undefined && spec.retries !== null) {
        if (!Number.isSafeInteger(spec.retries) || spec.retries < 0) return { ok: false, err: 'bad_timer' };
        retries = spec.retries;
      }
      let backoff = 0;
      if (spec.backoff_us !== undefined && spec.backoff_us !== null) {
        if (!Number.isSafeInteger(spec.backoff_us) || spec.backoff_us < 0) return { ok: false, err: 'bad_timer' };
        backoff = spec.backoff_us;
      }
      let maxBackoff = null;
      if (spec.max_backoff_us !== undefined && spec.max_backoff_us !== null) {
        if (!Number.isSafeInteger(spec.max_backoff_us) || spec.max_backoff_us < 0) return { ok: false, err: 'bad_timer' };
        maxBackoff = spec.max_backoff_us;
      }
      const given = normalizeToken(spec.id, null);
      let auto = timerSeq + 1;
      while (timerWatchers.has(`t${auto}`)) auto += 1;
      const id = given ?? `t${auto}`;
      if (timerWatchers.has(id)) return { ok: false, err: 'timer_exists' };
      if (!gateAllows('timer.watch', 'watch', { id })) return deny();
      timerSeq += 1;
      const now = clock.nowUs();
      const w = {
        id,
        handler: typeof handler === 'function' ? handler : null,
        repeat_us: repeat,
        retries,
        backoff_us: backoff,
        max_backoff_us: maxBackoff,
        attempt: 0,
        active: true,
        timerId: null,
        due_us: now + spec.after_us,
      };
      timerWatchers.set(id, w);
      timerStats.watches += 1;
      record('timer.watch', 'watch', hashJson({ id, after_us: spec.after_us, repeat_us: repeat, retries }), false);
      w.timerId = clock.schedule(w.due_us, () => timerFire(id));
      return { ok: true, id, due_us: w.due_us };
    },

    cancel(id) {
      const key = typeof id === 'string' ? id : null;
      if (!gateAllows('timer.watch', 'cancel', { id: key })) return deny();
      const w = key !== null ? timerWatchers.get(key) : null;
      if (!w || !w.active) return { ok: false, err: 'no_such_timer' };
      if (w.timerId !== null) {
        clock.cancel(w.timerId);
        w.timerId = null;
      }
      w.active = false;
      timerWatchers.delete(key);
      timerStats.cancels += 1;
      record('timer.watch', 'cancel', hashJson({ id: key }), false);
      return { ok: true, id: key };
    },

    stats() {
      return { active: timerWatchers.size, ...timerStats };
    },
  };

  // ── summary (live operational state; replay re-derives the same shape) ──
  function summary() {
    return {
      seq,
      audio: {
        input_open: audio.input_open,
        muted: audio.muted,
        subscribers: audio.subscribers.size,
        out_subscribers: audio.outSubs.size,
        ref_taps: audio.refTaps.size,
        frames: audio.frames,
        delivered_total: audio.delivered_total,
        outputs: audio.outputs,
        refs: audio.refs,
      },
      input: {
        subscribers: input.subscribers.size,
        key: input.counts.key,
        text: input.counts.text,
        fill: input.counts.fill,
        masked: input.masked,
        delivered_total: input.delivered_total,
      },
      pty: {
        active: ptyApi.stats().active,
        opened: pty.opened,
        writes: pty.writes,
        chunks: pty.chunks,
        exits: pty.exits,
        timeouts: pty.timeouts,
        kills: pty.kills,
      },
      timer: {
        active: timerWatchers.size,
        watches: timerStats.watches,
        fires: timerStats.fires,
        cancels: timerStats.cancels,
        dones: timerStats.dones,
      },
    };
  }

  function replay(events, handlers, opts) {
    return replayTimeline(events, handlers, opts);
  }

  return {
    schema: SCHEMA,
    clock,
    get seq() {
      return seq;
    },
    get recordCount() {
      return journal.length;
    },
    get droppedRecords() {
      return droppedRecords;
    },
    record: recordSnapshot,
    jsonl,
    summary,
    replay,
    audio: audioApi,
    input: inputApi,
    pty: ptyApi,
    timer: timerApi,
  };
}

// ─────────────────────────────────────────────────── deterministic replay

// Replays a recorded timeline on a fresh virtual clock.
// - events are processed in recorded order; seq must be contiguous (+1) and
//   mono_us must be non-decreasing; the clock is seeked to every mono_us.
// - `handlers` is a function (event, ctx) or an object keyed by bus name.
//   Handlers may mutate ctx.state; return values go to `outputs`.
// - opts: { from_seq, to_seq, initial_state } — seek to a seq boundary and/or
//   step up to a seq boundary.
export function replayTimeline(events, handlers = null, opts = {}) {
  if (!Array.isArray(events)) throw new KernelBusError('ERR_REPLAY_EVENTS', 'events must be an array');
  const fromSeq = Number.isInteger(opts.from_seq) ? opts.from_seq : null;
  const toSeq = Number.isInteger(opts.to_seq) ? opts.to_seq : null;
  const clock = createVirtualClock();
  const state = opts.initial_state !== undefined ? cloneJson(opts.initial_state) : { counts: {}, last_seq: null };
  if (state === null || typeof state !== 'object' || Array.isArray(state)) {
    throw new KernelBusError('ERR_REPLAY_STATE', 'initial_state must be a plain object');
  }
  if (state.counts === undefined) state.counts = {};
  const outputs = [];
  const normalized = [];
  const fnHandler = typeof handlers === 'function' ? handlers : null;
  const mapHandlers = handlers && typeof handlers === 'object' && !Array.isArray(handlers) ? handlers : null;

  let prevSeq = null;
  let prevMono = -1;
  let steps = 0;
  let firstSeq = null;
  let lastSeq = null;

  for (let i = 0; i < events.length; i += 1) {
    let ev;
    try {
      ev = pickEvent(events[i]);
    } catch (err) {
      if (err instanceof KernelBusError) throw new KernelBusError(err.code, `event ${i}: ${err.message}`);
      throw err;
    }
    normalized.push(ev);
    if (prevSeq !== null && ev.seq !== prevSeq + 1) {
      throw new KernelBusError('ERR_REPLAY_SEQ', `seq ${ev.seq} after ${prevSeq} at event ${i}`);
    }
    if (ev.mono_us < prevMono) {
      throw new KernelBusError('ERR_REPLAY_CLOCK', `mono_us ${ev.mono_us} < ${prevMono} at seq ${ev.seq}`);
    }
    prevSeq = ev.seq;
    prevMono = ev.mono_us;
    if (fromSeq !== null && ev.seq < fromSeq) continue;
    if (toSeq !== null && ev.seq > toSeq) continue;
    clock.seekTo(ev.mono_us);

    if (state.counts && typeof state.counts === 'object' && !Array.isArray(state.counts)) {
      const key = `${ev.bus}.${ev.op}`;
      state.counts[key] = (state.counts[key] ?? 0) + 1;
    }
    state.last_seq = ev.seq;

    const h = fnHandler ?? (mapHandlers && typeof mapHandlers[ev.bus] === 'function' ? mapHandlers[ev.bus] : null);
    if (h) {
      const r = h({ ...ev }, { clock, state, index: steps });
      outputs.push(r === undefined ? null : cloneJson(r));
    }

    steps += 1;
    if (firstSeq === null) firstSeq = ev.seq;
    lastSeq = ev.seq;
  }

  return {
    schema: REPLAY_SCHEMA,
    steps,
    from_seq: firstSeq,
    to_seq: lastSeq,
    clock_end_us: clock.nowUs(),
    events_hash: sha256Hex(canonicalJson(normalized)),
    state_hash: sha256Hex(canonicalJson(state)),
    outputs,
    state,
  };
}

export default createKernelBus;
