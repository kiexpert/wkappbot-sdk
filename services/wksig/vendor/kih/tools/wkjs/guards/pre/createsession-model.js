'use strict';
// createsession-model guard (ROOT I, owner 2026-11-06). Owner words 2026-11-06: 'next root with no model is launched on
// sonnet'. A claude-code-remote create_session call that names no model is rewritten to claude-sonnet-5-5 through the
// PreToolUse updatedInput path; a call that names any non-empty model string is left alone. Order 5 runs after askonly
// (order 4), so a call that askonly refuses is never rewritten. Module shape: tools/wkjs/guards/pre/askonly.js.
//
// ONE ROOT PER REPO (owner 2026-11-26): a create_session whose source_url equals the source_url of a live child this
// caller's own transcript created is DENIED, with one line naming send_message to that child. A child is live until a
// later archive_session names its session id. source_revision is not compared, so a different revision of the same
// source_url is still denied. A call with a different source_url is allowed. Any unreadable transcript or error fails open.
//
// Parity: ctx.caseState.transcriptLines (the lines of the transcript). Live: the file at ctx.input.transcript_path.
// Canonical placement: tools/wkjs/guards/pre/createsession-model.js, reached through ../../contract.

const fs = require('fs');
const { wkLap } = require('../../contract');

const RE_CREATE_SESSION = /^mcp__claude-code-remote__create_session$/i;
const RE_ARCHIVE_SESSION = /^mcp__claude-code-remote__archive_session$/i;
const RE_SESSION_ID = /\bsession_[A-Za-z0-9]{6,}/;
const DEFAULT_MODEL = 'claude-sonnet-5-5';
const REWRITE_TEXT = 'owner 2026-11-06: a root with no model runs on sonnet';

// The denial names send_message to the live child. One line only.
function denyText(sid) {
  wkLap('createsession-oneroot: denyText');
  return '[createsession-oneroot] live child ' + sid + ' already runs on this source_url: send_message to ' + sid +
    ' instead of a second create_session (one root per repo; archive_session ' + sid + ' only when it is finished).';
}

// Text of a tool_result content field: a plain string, or an array of text blocks.
function resultText(content) {
  wkLap('createsession-oneroot: resultText');
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) return content.map((b) => (b && typeof b.text === 'string' ? b.text : '')).join('\n');
  return '';
}

// The session id a create_session result carries: the session_id field when the text is JSON, else the first session_ id.
function resultSid(text) {
  wkLap('createsession-oneroot: resultSid');
  try {
    const j = JSON.parse(text);
    if (j && typeof j.session_id === 'string' && RE_SESSION_ID.test(j.session_id)) return j.session_id;
  } catch (_) { /* plain text result */ }
  const m = RE_SESSION_ID.exec(text);
  return m ? m[0] : '';
}

// Walks the transcript in order. Returns the children this caller created, [{sid, source_url}], minus every session id
// named by an archive_session tool_use. A create_session counts only once its tool_result carries a session_ id.
function liveChildren(lines) {
  wkLap('createsession-oneroot: liveChildren');
  const pending = new Map();
  const children = [];
  const archived = new Set();
  for (const raw of lines) {
    const ln = String(raw || '').trim();
    if (!ln) continue;
    let row;
    try { row = JSON.parse(ln); } catch (_) { continue; }
    const msg = row && typeof row === 'object' && row.message && typeof row.message === 'object' ? row.message : null;
    const blocks = msg && Array.isArray(msg.content) ? msg.content : [];
    for (const b of blocks) {
      if (!b || typeof b !== 'object') continue;
      if (b.type === 'tool_use') {
        const input = b.input && typeof b.input === 'object' ? b.input : {};
        if (RE_CREATE_SESSION.test(String(b.name || ''))) pending.set(b.id, String(input.source_url || ''));
        else if (RE_ARCHIVE_SESSION.test(String(b.name || ''))) archived.add(String(input.session_id || ''));
      } else if (b.type === 'tool_result' && pending.has(b.tool_use_id)) {
        const sid = resultSid(resultText(b.content));
        if (sid) children.push({ sid, source_url: pending.get(b.tool_use_id) });
        pending.delete(b.tool_use_id);
      }
    }
  }
  return children.filter((c) => !archived.has(c.sid));
}

// The caller's transcript lines. Throws when there is no readable transcript; the caller fails open on a throw.
function transcriptLines(ctx) {
  wkLap('createsession-oneroot: transcriptLines');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    if (!Array.isArray(cs.transcriptLines)) throw new Error('no transcriptLines in parity case');
    return cs.transcriptLines;
  }
  const p = String((ctx.input && ctx.input.transcript_path) || '');
  if (!p) throw new Error('no transcript_path');
  return fs.readFileSync(p, 'utf8').split(/\r?\n/);
}

// Returns the session id of a live child on the same source_url, or null when the call may proceed.
function oneRootBlocker(ctx, sourceUrl) {
  wkLap('createsession-oneroot: oneRootBlocker');
  let live;
  try { live = liveChildren(transcriptLines(ctx)); } catch (_) { return null; }
  const hit = live.find((c) => c.source_url === sourceUrl);
  return hit ? hit.sid : null;
}

module.exports = {
  name: 'createsession-model',
  event: 'pre',
  tag: 'createsession-model',
  order: 5,
  check(ctx) {
    wkLap('createsession-model: check');
    try {
      if (!RE_CREATE_SESSION.test(String((ctx && ctx.toolName) || ''))) return { verdict: 'allow' };
      const ti = (ctx && ctx.toolInput) || {};
      const sid = oneRootBlocker(ctx, String(ti.source_url || ''));
      if (sid) return { verdict: 'deny', text: denyText(sid) };
      if (typeof ti.model === 'string' && ti.model.length > 0) return { verdict: 'allow' };
      return { verdict: 'rewrite', updatedInput: { ...ti, model: DEFAULT_MODEL }, text: REWRITE_TEXT };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
  denyText,
  liveChildren,
};
