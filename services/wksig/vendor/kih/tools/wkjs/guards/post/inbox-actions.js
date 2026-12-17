'use strict';
// .tmp/post-ports/inbox-actions.js -- PROTO (not wired). Bookkeeping half of the live root inbox duty:
//   tools/wkharness-claude-post.ps1 line 814 -> Get-WkRootLiveInboxContext, tools/wkroot-inbox-live.ps1 lines 33-47
//   (the function spans lines 2-54; its peek and announce-once check stay in inbox-suggest.js).
// Input: the record that inbox-suggest.js announceRecord() returns: {seenFile, seenContent, deliveredFile, auditLine}.
// Output: {actions, mkdirs, refused}. actions are post-actions.js run() action objects (setMark, appendLine).
// mkdirs is a request list for the caller: it is not an executor kind, and run() already creates the parent
// folder of every file it writes, so mkdirs is informational. refused lists inputs the adapter will not turn into actions.
// Decides only: no fs, no process module, no clock. Only path.join is used. ROOT wires the caller.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const path = require('path');

const TAG = 'inbox-actions';
// The ps1 keeps the delivered folder beside the inbox folder (DeliveredDir default .tmp/wkroot-inbox-delivered).
const DELIVERED_NAME = 'wkroot-inbox-delivered';
const NAME_RE = /^[A-Za-z0-9_.-]+$/;
const TERMINATOR_RE = /\r?\n$/;
const AUDIT_RE = /^\[[^\]]*\] ([\s\S]*)$/;

// Checks the RAW string, because path.join has already removed any '..' segment by the time the path exists.
function hasDotDot(raw) {
  wkLap('inbox-actions: hasDotDot');
  return String(raw).split(/[\\/]+/).indexOf('..') >= 0;
}

// A file name built from a session id: no separators, no dot-dot.
function safeName(name) {
  wkLap('inbox-actions: safeName');
  const s = String(name || '');
  return NAME_RE.test(s) && s.indexOf('..') < 0;
}

// Sibling of the inbox folder, so a path under .tmp/wkroot-inbox gives .tmp/wkroot-inbox-delivered.
function deliveredDirOf(inboxDir) {
  wkLap('inbox-actions: deliveredDirOf');
  return path.join(path.dirname(inboxDir), DELIVERED_NAME);
}

// The audit line without its one terminator. Returns the joined text after the timestamp, or '' when nothing was announced.
function auditBody(auditLine) {
  wkLap('inbox-actions: auditBody');
  const m = AUDIT_RE.exec(String(auditLine || '').replace(TERMINATOR_RE, ''));
  return m ? m[1].trim() : '';
}

// The line the executor appends: it adds its own bare LF, so the record's terminator is removed first.
function auditLineOf(auditLine) {
  wkLap('inbox-actions: auditLineOf');
  return String(auditLine).replace(TERMINATOR_RE, '');
}

function toActions(record, inboxDir) {
  wkLap('inbox-actions: toActions');
  const out = { actions: [], mkdirs: [], refused: [] };
  if (!record || typeof record !== 'object' || typeof inboxDir !== 'string' || !inboxDir) return out;
  if (hasDotDot(inboxDir)) { out.refused.push({ inboxDir: inboxDir, reason: 'dot-dot segment' }); return out; }
  if (!safeName(record.seenFile) || !safeName(record.deliveredFile)) {
    out.refused.push({ record: String(record.seenFile), reason: 'unsafe file name' });
    return out;
  }
  if (!auditBody(record.auditLine)) return out;
  const delivered = deliveredDirOf(inboxDir);
  out.mkdirs.push(delivered);
  out.actions.push({ kind: 'setMark', path: path.join(delivered, record.seenFile), line: String(record.seenContent) });
  out.actions.push({ kind: 'appendLine', path: path.join(delivered, record.deliveredFile), line: auditLineOf(record.auditLine) });
  return out;
}

module.exports = {
  name: TAG,
  toActions,
  deliveredDirOf,
  auditBody,
  _internals: { hasDotDot, safeName, auditLineOf, DELIVERED_NAME },
};
