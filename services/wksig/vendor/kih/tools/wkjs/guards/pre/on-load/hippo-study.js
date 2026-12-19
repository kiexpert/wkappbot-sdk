'use strict';
// tools/wkjs/guards/pre/on-load/hippo-study.js -- detects whether the session transcript holds a hippocampus study: a Bash
// command running `wkhippo reflex --remote --since <N>` with N of at least 3 days, or `wkhippo reflex --all --since <N>`
// (N >= 3 days) with --cwd and --summary. Scans the WHOLE transcript, so a compaction row never re-arms the requirement.
// Auto-remote (owner 2026-12-14, kih PR 789): a plain `wkhippo reflex --since <N>` (no --remote) also reads the remote
// history by itself when git access works, so it counts too, unless it ran with --local or WKHIPPO_NO_REMOTE_FALLBACK=1,
// or its own tool_result says the remote read was skipped ("[reflex] remote history skipped").
// Accepted --since forms: 3d, 72h, 4320m (and --since=VALUE). Rejected: 2d, 48h, 90m.
// Parity: raw text comes from the caller (on-load passes T.transcriptText(ctx)), so this module stays pure.
const C = require('../../../contract');
const T = require('./transcript');

const MIN_DAYS = 3;

// Days represented by a --since token. Unknown shapes return 0 (never a study).
function sinceDays(token) {
  C.wkLap('hippo-study: sinceDays');
  const m = /^(\d+(?:\.\d+)?)(d|h|m)$/i.exec(String(token || '').trim());
  if (!m) return 0;
  const n = parseFloat(m[1]);
  const unit = m[2].toLowerCase();
  if (unit === 'd') return n;
  if (unit === 'h') return n / 24;
  return n / 1440;
}

// The --since value of a command line, in days (0 when absent).
function sinceOf(cmd) {
  C.wkLap('hippo-study: sinceOf');
  const m = /--since(?:=|\s+)(\S+)/i.exec(String(cmd || ''));
  return m ? sinceDays(m[1].replace(/^["']+|["']+$/g, '')) : 0;
}

const AUTO_REMOTE_SKIPPED = '[reflex] remote history skipped';

// One Bash command line that counts as the hippocampus study.
function isStudyCommand(cmd) {
  C.wkLap('hippo-study: isStudyCommand');
  const s = String(cmd || '');
  if (!/\bwkhippo\s+reflex\b/.test(s)) return false;
  if (sinceOf(s) < MIN_DAYS - 1e-9) return false;
  if (/--remote\b/.test(s)) return true;
  return /--all\b/.test(s) && /--cwd\b/.test(s) && /--summary\b/.test(s);
}

// A `wkhippo reflex --since <N>` line (N >= 3 days) that reads the remote history by itself: no --remote, no --local,
// no WKHIPPO_NO_REMOTE_FALLBACK=1. Whether git access worked shows only in its result (see autoRemoteRead).
function isAutoRemoteCommand(cmd) {
  C.wkLap('hippo-study: isAutoRemoteCommand');
  const s = String(cmd || '');
  if (!/\bwkhippo\s+reflex\b/.test(s)) return false;
  if (sinceOf(s) < MIN_DAYS - 1e-9) return false;
  if (/--local\b/.test(s) || /\bWKHIPPO_NO_REMOTE_FALLBACK=["']?1\b/.test(s)) return false;
  return true;
}

// The text of a tool_result block (string content, or the text parts of an array).
function resultText(b) {
  C.wkLap('hippo-study: resultText');
  const c = b && b.content;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.map((x) => (x && typeof x.text === 'string' ? x.text : '')).join('\n');
  return '';
}

// True when an auto-remote reflex call read the remote history: its result does not say the remote read was skipped.
function autoRemoteRead(result) {
  C.wkLap('hippo-study: autoRemoteRead');
  return !String(result || '').includes(AUTO_REMOTE_SKIPPED);
}

// True when any tool_use command in the whole transcript is a qualifying study. ctx is accepted for the guard signature.
function studied(raw, ctx) {
  C.wkLap('hippo-study: studied');
  void ctx;
  const entries = T.parseLines(raw);
  const results = new Map();
  for (const e of entries) {
    const content = e.message && e.message.content;
    if (!Array.isArray(content)) continue;
    for (const b of content) {
      if (b && b.type === 'tool_result' && b.tool_use_id) results.set(b.tool_use_id, resultText(b));
    }
  }
  for (const e of entries) {
    const content = e.message && e.message.content;
    if (!Array.isArray(content)) continue;
    for (const b of content) {
      if (!(b && b.type === 'tool_use' && b.input && typeof b.input.command === 'string')) continue;
      if (isStudyCommand(b.input.command)) return true;
      if (isAutoRemoteCommand(b.input.command) && autoRemoteRead(results.get(b.id))) return true;
    }
  }
  return false;
}

// The one-line refusal: names the exact study command and the fallback.
function text() {
  C.wkLap('hippo-study: text');
  return '[on-load] BLOCKED -- hippocampus study missing: run `wkhippo reflex --remote --since 3d` first (no history branch: `wkhippo reflex --all --since 3d --cwd REPO --summary`); wkhippo commands are exempt, so this will run. -> wkappbot skill read on-load';
}

module.exports = { studied, text, isStudyCommand, isAutoRemoteCommand, autoRemoteRead, sinceDays, sinceOf, MIN_DAYS, AUTO_REMOTE_SKIPPED };
