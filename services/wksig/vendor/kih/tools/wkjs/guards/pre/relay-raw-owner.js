'use strict';
// wkappbot skill read spokesman-root-command-constitution  # Usage: a relay carries the corrected chain or the intent fact
// wkappbot skill read intent-lock  # Impl: the same sentence split the intent lock uses (road.js sentencesOf)
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: relay-raw-owner.selftest.js, RED with a pass-through stub
// tools/wkjs/guards/pre/relay-raw-owner.js -- a relay to another session carries the corrected chain or the intent fact, never the
// owner's raw words (owner 2026-11-23: pass my orders on as corrected chains or intent facts, not with their typos and noise).
// WHO: a non-subagent seat sending mcp__claude-code-remote__send_message to a session other than @parent (a spokesman relaying to a root).
// WHAT: refuse when the message holds, verbatim, an owner sentence of 12 or more characters from the last 20 real owner prompts.
// FAIL DIRECTION: any missing file, parse trouble or throw allows (the contract rule for guards).
const fs = require('fs');
const path = require('path');
const WK = process.env.KIH_WKJS_DIR || path.join(__dirname, '..', '..');
const { wkLap } = require(path.join(WK, 'contract'));
const { isUserInstall } = require(path.join(WK, 'guards', 'pre', 'userinstall'));
// ONE shared splitter for the harness trailer: the intent-lock gatherer owns it, every owner-text reader strips through it.
const { stripReminders } = require(path.join(WK, 'guards', 'pre', 'intent-lock', 'gather'));

const TOOL = 'mcp__claude-code-remote__send_message';
const MIN = 12;
const MAX_PROMPTS = 20;
const TAIL = 8 * 1024 * 1024;

const str = (x) => (x == null ? '' : String(x));
const norm = (t) => str(t).replace(/\s+/g, ' ').trim();
const tryParse = (line) => { try { const v = JSON.parse(line); return v && typeof v === 'object' ? v : null; } catch (_) { return null; } };

// A real owner prompt: a user row whose content is typed text, not a tool result, a meta row or a tag-wrapped harness notice.
function promptText(row) {
  wkLap('relay-raw-owner: promptText');
  // A compaction summary is a user row the harness wrote from the session's own text, never owner words (1207: it refused a relay
  // for quoting the seat's own queue list).
  if (!row || row.type !== 'user' || row.isMeta || row.isCompactSummary) return '';
  const c = row.message && row.message.content;
  let t = '';
  if (typeof c === 'string') t = c;
  else if (Array.isArray(c)) {
    if (c.some((b) => b && b.type === 'tool_result')) return '';
    t = c.filter((b) => b && b.type === 'text').map((b) => str(b.text)).join('\n');
  }
  t = stripReminders(t).trim(); // the harness trailer of a mid-turn message is never owner words (spokesman 1214, 2026-12-14)
  if (t === '' || t.startsWith('<') || t.startsWith('[')) return '';
  return t;
}

// The last MAX_PROMPTS owner prompts, read from the transcript tail only.
function ownerPrompts(transcriptPath) {
  wkLap('relay-raw-owner: ownerPrompts');
  const size = fs.statSync(transcriptPath).size;
  const start = Math.max(0, size - TAIL);
  const fd = fs.openSync(transcriptPath, 'r');
  let text = '';
  try { const buf = Buffer.alloc(size - start); fs.readSync(fd, buf, 0, buf.length, start); text = buf.toString('utf8'); } finally { fs.closeSync(fd); }
  const out = [];
  for (const line of text.split(/\r?\n/)) {
    if (!line || !/"type"\s*:\s*"user"/.test(line)) continue;
    const t = promptText(tryParse(line));
    if (t) out.push(t);
  }
  return out.slice(-MAX_PROMPTS);
}

// The owner sentences of a prompt: split at a sentence stop followed by a space and at every line break (as road.js does).
function sentencesOf(text) {
  wkLap('relay-raw-owner: sentencesOf');
  return str(text).split(/(?<=[.!?。])\s+|\r?\n+/).map(norm).filter((s) => s.length >= MIN);
}

// The first owner sentence the message copies verbatim, or ''.
function rawHit(message, prompts) {
  wkLap('relay-raw-owner: rawHit');
  const m = norm(message);
  for (const p of prompts || []) {
    for (const s of sentencesOf(p)) if (m.includes(s)) return s;
  }
  return '';
}

function refusalFor(ctx) {
  wkLap('relay-raw-owner: refusalFor');
  const input = ctx.input || {};
  const tp = str(input.transcript_path);
  if (!tp || !fs.existsSync(tp)) return '';
  const target = str(ctx.toolInput && ctx.toolInput.session_id);
  if (target === '' || target === '@parent') return '';
  const hit = rawHit(ctx.toolInput && ctx.toolInput.message, ownerPrompts(tp));
  if (!hit) return '';
  return '[relay-raw-owner] this relay copies the owner\'s raw words: "' + hit.slice(0, 80) + '". Relay his order as the CORRECTED chain from your intent search or as the intent fact in plain English, never his raw text with its typos (owner 2026-11-23). Rewrite that part and send again. -> wkappbot skill read spokesman-root-command-constitution';
}

module.exports = {
  name: 'relay-raw-owner',
  event: 'pre',
  tag: 'relay-raw-owner',
  order: 28.8,
  check(ctx) {
    wkLap('relay-raw-owner: check');
    try {
      if (!ctx || ctx.toolName !== TOOL) return { verdict: 'allow' };
      if (ctx.isSubagent || isUserInstall(ctx)) return { verdict: 'allow' };
      const text = refusalFor(ctx);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  refusalFor,
  rawHit,
  sentencesOf,
  promptText,
};
