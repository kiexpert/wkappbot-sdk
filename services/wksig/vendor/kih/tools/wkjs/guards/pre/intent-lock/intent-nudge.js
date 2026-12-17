'use strict';
const { wkLap } = require('../../../contract');
// tools/wkjs/guards/pre/intent-lock/intent-nudge.js -- the interim-report nudge for owner messages queued mid-turn.
// Wired by tools/wkjs/guards/pre/intent-lock.js (nudgeFor -> nudgeOnce). Live since 407f24f; the PROTO header was stale.
// Exports:
//   queueSize(rows, turnFirstTs)  -> number of owner prompts queued after the turn's first prompt and not yet delivered
//   nudgeLine(n)                  -> the one-line nudge text
//   nudgeFor(input, memo)         -> '' or the nudge line; memo = { key } kept by the caller (once per queue size per turn)
//   nudgeOnce(input, memoPath)    -> same, with memo persisted in a JSON file (each hook call is a new process)
// MEMO KEY (fix, 2026-11-15): the key is queue size AND the turn's first prompt. The old memo keyed on size alone, so a
// later turn that queued the same number of messages stayed silent for the whole session (measured: memo {"size":5}).
// Fail direction: any bad input or I/O error returns '' (never blocks, never throws).
const fs = require('fs');

function keyOf(t) {
  wkLap('intent-nudge: keyOf');
  return String(t).replace(/\\\|/g, '|').replace(/\s+/g, ' ').trim().slice(0, 1000);
}

function tsMs(ts) {
  wkLap('intent-nudge: tsMs');
  const m = Date.parse(String(ts || ''));
  return Number.isNaN(m) ? NaN : m;
}

// rows: transcript rows in order, each { type: 'queue-operation' | 'user' | 'assistant', operation?, ts, text }.
// A queue-operation enqueue is a queued owner prompt; the later user row with the same text is its delivery and
// closes it (the same pairing as gather.js dedupeQueued). Only enqueues stamped after turnFirstTs count.
function queueSize(rows, turnFirstTs) {
  wkLap('intent-nudge: queueSize');
  const start = tsMs(turnFirstTs);
  if (Number.isNaN(start) || !Array.isArray(rows)) return 0;
  const pending = new Map();
  for (const r of rows) {
    if (!r || typeof r.text !== 'string') continue;
    const k = keyOf(r.text);
    if (!k) continue;
    const t = tsMs(r.ts);
    if (r.type === 'queue-operation' && r.operation === 'enqueue') {
      if (Number.isNaN(t) || t <= start) continue;
      pending.set(k, (pending.get(k) || 0) + 1);
    } else if (r.type === 'user' && (pending.get(k) || 0) > 0) {
      pending.set(k, pending.get(k) - 1);
    }
  }
  let total = 0;
  for (const v of pending.values()) total += v;
  return total;
}

// The one nudge line. It names the interim report order explicitly.
function nudgeLine(n) {
  wkLap('intent-nudge: nudgeLine');
  const noun = n === 1 ? 'owner message is' : 'owner messages are';
  return '[intent-nudge] ' + n + ' ' + noun + ' queued mid-turn. Send the owner a quick interim report now '
    + '(one or two lines: what is done, what is next), then carry on. The queued words wait for the next turn.';
}

function memoKey(n, turnFirstTs) {
  wkLap('intent-nudge: memoKey');
  return n + '@' + String(turnFirstTs || '');
}

// memo: plain object { key }. Prints once per (queue size, turn); a drained queue (size 0) resets the memo.
function nudgeFor(input, memo) {
  wkLap('intent-nudge: nudgeFor');
  try {
    const n = queueSize(input && input.rows, input && input.turnFirstTs);
    const m = memo && typeof memo === 'object' ? memo : {};
    if (n === 0) { m.key = ''; return ''; }
    const key = memoKey(n, input.turnFirstTs);
    if (m.key === key) return '';
    m.key = key;
    // The turn tag keeps the text unique per turn: contract.js dedupeNotice (sha1 of the text, per session) would
    // otherwise turn a second turn's identical line into the pointer "(same notice as before: intent-lock)".
    return nudgeLine(n) + ' [turn ' + String(input.turnFirstTs || '') + ']';
  } catch (_) {
    return '';
  }
}

// Same rule, memo kept in a JSON file so a second hook process sees the key the first one printed.
function nudgeOnce(input, memoPath) {
  wkLap('intent-nudge: nudgeOnce');
  let memo = {};
  try { memo = JSON.parse(fs.readFileSync(memoPath, 'utf8')) || {}; } catch (_) { memo = {}; }
  const before = memo.key;
  const out = nudgeFor(input, memo);
  if (memo.key !== before) {
    try { fs.writeFileSync(memoPath, JSON.stringify({ key: memo.key })); } catch (_) { /* fail open */ }
  }
  return out;
}

module.exports = { queueSize, nudgeLine, nudgeFor, nudgeOnce };
