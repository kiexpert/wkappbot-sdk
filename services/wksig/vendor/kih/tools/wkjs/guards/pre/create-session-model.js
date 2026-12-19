'use strict';
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: create-session-model.selftest.js, the refused and passed cases
// tools/wkjs/guards/pre/create-session-model.js -- owner order 2026-11-13: a create_session with an omitted model inherits the spokesman's Opus
// (one retired seat burned 59 USD that way). A create_session whose model is missing, empty or names opus is REFUSED, with one line that
// names the road: set model to claude-sonnet-5-5 or haiku. The one exemption: the newest REAL owner message in the transcript names opus,
// so the owner asked for it. Relay, notification and tool-result rows never exempt. An unreadable transcript never exempts (DENY);
// only an outer error in check() fails open, so a broken guard never bricks the fleet.
// WK_CREATE_SESSION_MODEL_GUARD=0 turns it off.
const fs = require('fs');
const { wkLap } = require('../../contract');

const TOOL = 'mcp__claude-code-remote__create_session';
const DENY_TEXT = "[create-session-model] set model: claude-sonnet-5-5 (or haiku) -- an omitted model inherits the spokesman's Opus.";
const OPUS_RE = /opus/i;
const TAIL_BYTES = 1024 * 1024;
const TAIL_LINES = 300;
const NOT_OWNER_PREFIXES = ['<system-reminder', '<task-notification', '[SYSTEM NOTIFICATION', '<cross-session-message', 'Stop hook', 'Another Claude session'];

// Returns the text of one user row when it is a real owner message, else null.
function ownerText(row) {
  wkLap('create-session-model: ownerText');
  if (!row || typeof row !== 'object') return null;
  const msg = row.message && typeof row.message === 'object' ? row.message : row;
  if (row.type !== 'user' && msg.role !== 'user') return null;
  const c = msg.content;
  let text = null;
  if (typeof c === 'string') {
    text = c;
  } else if (Array.isArray(c)) {
    if (c.some((b) => b && b.type === 'tool_result')) return null;
    const parts = c.filter((b) => b && b.type === 'text' && typeof b.text === 'string').map((b) => b.text);
    if (!parts.length) return null;
    text = parts.join('\n');
  }
  if (text === null) return null;
  const head = text.trimStart();
  if (NOT_OWNER_PREFIXES.some((p) => head.startsWith(p))) return null;
  return text;
}

// Reads the tail of the transcript and returns the text of the newest real owner message, or null when none is in the tail.
// Throws on an unreadable path; the caller fails open.
function newestOwnerText(transcriptPath) {
  wkLap('create-session-model: newestOwnerText');
  const fd = fs.openSync(transcriptPath, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    const len = Math.min(size, TAIL_BYTES);
    const buf = Buffer.alloc(len);
    fs.readSync(fd, buf, 0, len, size - len);
    const tail = buf.toString('utf8').split('\n').slice(-TAIL_LINES);
    for (let i = tail.length - 1; i >= 0; i--) {
      const line = tail[i].trim();
      if (!line) continue;
      let row;
      try { row = JSON.parse(line); } catch (_) { continue; }
      const t = ownerText(row);
      if (t !== null) return t;
    }
    return null;
  } finally {
    fs.closeSync(fd);
  }
}

module.exports = {
  name: 'create-session-model',
  event: 'pre',
  tag: 'create-session-model',
  order: 13,
  check(ctx) {
    wkLap('create-session-model: check');
    try {
      if (process.env.WK_CREATE_SESSION_MODEL_GUARD === '0') return { verdict: 'allow' };
      if (String((ctx || {}).toolName || '') !== TOOL) return { verdict: 'allow' };
      const model = String(((ctx || {}).toolInput || {}).model || '').trim();
      if (model && !OPUS_RE.test(model)) return { verdict: 'allow' };
      // A failed transcript read means no proven owner exemption: owner = null falls through to DENY.
      let owner = null;
      try {
        owner = newestOwnerText(String(ctx.transcriptPath || ''));
      } catch (_) {
        owner = null;
      }
      if (owner !== null && OPUS_RE.test(owner)) return { verdict: 'allow' };
      return { verdict: 'deny', text: DENY_TEXT };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  ownerText,
  newestOwnerText,
};
