'use strict';
// tools/wkjs/guards/pre/busy-fleet-queue.js -- a2 seam module (promoted from .tmp/a1/a1-queue-block.js).
// Pure verdict: a queued owner message with no sector window open => busy-fleet AND stop lint both block.
// state: { queuedOwner: boolean|number, sectorWindowOpen: boolean }. Bad input fails open: both allow.
// queuedOwnerCount(transcriptPath) counts enqueued owner messages written after the newest dispatch
// (Agent, Task, send_message, create_session), reading only the last 400 KB. Fails open to 0.
const fs = require('fs');
const { wkLap } = require('../../contract');
const { isShellModeInput } = require('./intent-lock/harness-notice');

const ALLOW = Object.freeze({ busyFleet: 'allow', stopLint: 'allow' });
const TAIL_BYTES = 409600;
const DISPATCH_RE = /"name"\s*:\s*"(?:Agent|Task|mcp__claude-code-remote__send_message|mcp__claude-code-remote__create_session)"/;

function decide(state) {
  wkLap('busy-fleet-queue: decide');
  try {
    if (!state || typeof state !== 'object') return { busyFleet: 'allow', stopLint: 'allow' };
    const qRaw = state.queuedOwner;
    const wRaw = state.sectorWindowOpen;
    const queued = typeof qRaw === 'boolean' ? qRaw : (typeof qRaw === 'number' && Number.isFinite(qRaw) ? qRaw > 0 : null);
    const window = typeof wRaw === 'boolean' ? wRaw : null;
    if (queued === null || window === null) return { busyFleet: 'allow', stopLint: 'allow' };
    if (queued && !window) return { busyFleet: 'block', stopLint: 'block' };
    return { busyFleet: 'allow', stopLint: 'allow' };
  } catch (_) {
    return { busyFleet: 'allow', stopLint: 'allow' };
  }
}

function lintLine(decision, lintClean) {
  wkLap('busy-fleet-queue: lintLine');
  try {
    if (!decision || typeof decision !== 'object') return 'LINT PASS (fail-open: bad input)';
    if (decision.stopLint === 'block') {
      return 'LINT REFUSED (fast): an owner message is queued with no sector window open; dispatch a sector first, then lint';
    }
    if (lintClean === false) return 'LINT FAIL: stop lint found problems in the draft';
    return 'LINT PASS: no queued owner message without a sector window; stop lint clean';
  } catch (_) {
    return 'LINT PASS (fail-open: bad input)';
  }
}

function queuedOwnerCount(transcriptPath) {
  wkLap('busy-fleet-queue: queuedOwnerCount');
  let fd = null;
  try {
    if (!transcriptPath || !fs.existsSync(transcriptPath)) return 0;
    fd = fs.openSync(transcriptPath, 'r');
    const size = fs.fstatSync(fd).size;
    const start = Math.max(0, size - TAIL_BYTES);
    const buf = Buffer.alloc(size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    const lines = buf.toString('utf8').split('\n');
    if (start > 0) lines.shift();
    let lastDispatch = -1;
    const enqueued = [];
    for (let i = 0; i < lines.length; i++) {
      const ln = lines[i];
      if (ln.indexOf('"queue-operation"') !== -1 && /"operation"\s*:\s*"enqueue"/.test(ln)) {
        let row = null;
        try { row = JSON.parse(ln); } catch (_) { continue; }
        const t = (row && typeof row.content === 'string') ? row.content.trim() : '';
        if (t && !t.startsWith('<') && !isShellModeInput(t)) enqueued.push({ i, key: t.replace(/\s+/g, ' ').trim() });  // a queued !cmd is a shell command, not an owner message
      } else if (DISPATCH_RE.test(ln)) {
        lastDispatch = i;
      } else if (ln.indexOf('"type":"user"') !== -1 && ln.indexOf('tool_result') === -1) {
        let row = null;
        try { row = JSON.parse(ln); } catch (_) { row = null; }
        const c = row && row.message && row.message.content;
        const ut = typeof c === 'string' ? c : (Array.isArray(c) ? c.filter((x) => x && x.type === 'text').map((x) => String(x.text || '')).join(' ') : '');
        const uk = ut.replace(/\s+/g, ' ').trim();
        if (uk) for (let j = enqueued.length - 1; j >= 0; j--) if (uk.indexOf(enqueued[j].key) !== -1) enqueued.splice(j, 1);  // a delivered queued line is no longer queued (seat 1127)
      }
    }
    return enqueued.filter((e) => e.i > lastDispatch).length;
  } catch (_) {
    return 0;
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) { /* already closed */ } }
  }
}

module.exports = { decide, lintLine, queuedOwnerCount, ALLOW };
