// wkappbot skill read harness-stop-guard  # Usage: the Stop gate FIRST-REPORT for a spokesman seat (proto, not yet wired)
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical tools/wkjs/guards/stop/
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: first-report.selftest.js run from a scratch layout
// first-report -- Stop gate: a SPOKESMAN seat whose own '## Seat:' line in SPOKESMAN.md is dated on or after the
// day of the session's first owner message must send one reply holding BOTH impression and vow (or 소감 and 다짐)
// AND at least one commit hash (7-40 hex chars) before it may stop.
// The seat heading (seatLine) is the proof of the spokesman seat; stop-lint.js is not consulted.
// FAIL DIRECTION: any missing file, parse trouble or throw returns '' (allow), same as stop-lint.js.
// Zero npm dependencies. Node 18+ CommonJS.
'use strict';

let wkLap = function () {};
for (const p of ['../../contract', '../../tools/wkjs/contract']) {
  try { const c = require(p); if (c && typeof c.wkLap === 'function') { wkLap = c.wkLap; break; } } catch (_) {}
}
const fs = require('fs');
const path = require('path');

// seat 1125: --all --rows read only this machine's transcripts (0 predecessors on a fresh cloud seat) and floods the session;
// --remote lists the archived sessions, --summary opens one at a glance, and a sector never does this study.
const REFUSAL = 'first report owed: study yourself, never through a sector: wkhippo reflex --remote --since 3d lists the predecessor sessions, wkhippo reflex --remote SID --summary opens each; then one impression and one vow per predecessor mission with a hash .';
const RE_HASH = /\b[0-9a-f]{7,40}\b/i;
const RE_DATE = /(\d{4}-\d{2}-\d{2})/;
const RE_ISO_DAY = /^(\d{4}-\d{2}-\d{2})/;

// Session ids appear as 'session_<id>', 'cse_<id>' or a bare uuid; compare the bare id.
function normSid(s) {
  wkLap('first-report: normSid');
  return String(s == null ? '' : s).toLowerCase().trim().replace(/^cse_/, '').replace(/^session_/, '');
}

// Every id this session may appear under: the sid argument, the payload session id, and the env id
// (CLAUDE_CODE_REMOTE_SESSION_ID, as Get-WkStopFrameVerdict reads it). Each is normalised to its bare
// form; a needle is kept only when the bare id is at least 8 chars, and both the bare id and
// 'session_'+bare are tried against the heading.
function seatNeedles(ids) {
  wkLap('first-report: seatNeedles');
  const out = [];
  for (const raw of ids) {
    const bare = normSid(raw);
    if (bare.length < 8) continue;
    for (const needle of [bare, 'session_' + bare]) {
      if (out.indexOf(needle) < 0) out.push(needle);
    }
  }
  return out;
}

// The one '## Seat:' heading that names this session by any of its ids, or null.
function seatLine(kihRoot, sid, payloadSid) {
  wkLap('first-report: seatLine');
  const needles = seatNeedles([sid, payloadSid, process.env.CLAUDE_CODE_REMOTE_SESSION_ID]);
  if (needles.length === 0) return null;
  const text = fs.readFileSync(path.join(kihRoot, 'SPOKESMAN.md'), 'utf8').replace(/^﻿/, '');
  for (const line of text.split(/\r\n|\r|\n/)) {
    if (!/^## Seat:/.test(line)) continue;
    const low = line.toLowerCase();
    if (needles.some((n) => low.indexOf(n) >= 0)) return line;
  }
  return null;
}

function tryParse(line) {
  wkLap('first-report: tryParse');
  try {
    const v = JSON.parse(line);
    return v && typeof v === 'object' ? v : null;
  } catch (_) {
    return null;
  }
}

function textBlocks(row) {
  wkLap('first-report: textBlocks');
  const c = row && row.message && row.message.content;
  if (typeof c === 'string') return [c];
  const out = [];
  for (const b of Array.isArray(c) ? c : []) {
    if (b && typeof b.type === 'string' && b.type.toLowerCase() === 'text') out.push(String(b.text == null ? '' : b.text));
  }
  return out;
}

// True when one text block holds one impression/vow pair per predecessor mission: at least two impression
// words (소감 or impression), at least two vow words (다짐 or vow), and at least two distinct commit hashes.
// A status note that mentions 'impressions and vows' once fails.
function blockHasReport(text) {
  wkLap('first-report: blockHasReport');
  const countOf = (re) => (text.match(re) || []).length;
  const impressions = countOf(/소감/g) + countOf(/impression/gi);
  const vows = countOf(/다짐/g) + countOf(/vow/gi);
  const hashes = new Set((text.match(new RegExp(RE_HASH.source, 'gi')) || []).map((h) => h.toLowerCase()));
  return impressions >= 2 && vows >= 2 && hashes.size >= 2;
}

// The gate. Returns REFUSAL text, or '' to allow.
function firstReportReason(transcriptPath, sessionId, kihRoot, payloadSid) {
  wkLap('first-report: firstReportReason');
  try {
    if (!transcriptPath || !String(transcriptPath).trim()) return '';
    if (!kihRoot || !fs.existsSync(transcriptPath)) return '';
    if (!fs.existsSync(path.join(kihRoot, 'SPOKESMAN.md'))) return '';
    // A seat heading naming this session is itself proof of the spokesman seat, so it runs first and
    // stop-lint.isSpokesmanSeat (which needs the word 'spokesman' or 대변인 with 업무/이어) is skipped.
    // Korean-only starts such as '대변인 1116 시작하시오' were skipped by that predicate.
    const heading = seatLine(kihRoot, sessionId, payloadSid);
    if (!heading) return '';
    const seatDate = RE_DATE.exec(heading);
    if (!seatDate) return '';

    const text = fs.readFileSync(transcriptPath, 'utf8').replace(/^﻿/, '');
    const lines = text.split(/\r\n|\r|\n/);
    let ownerIdx = -1;
    let ownerTs = '';
    let ownerText = '';
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (!line || !line.trim()) continue;
      const r = tryParse(line);
      if (!r) return ''; // corrupt transcript row: allow
      if (ownerIdx >= 0) continue;
      if (r.type !== 'user') continue;
      const c = r.message && r.message.content;
      if (typeof c !== 'string') continue;
      const t = c.trimStart();
      if (t.startsWith('<') || t.startsWith('Stop hook feedback')) continue;
      ownerIdx = i;
      ownerTs = String(r.timestamp || '');
      ownerText = c;
    }
    if (ownerIdx < 0) return '';
    // The seat heading proves the seat only when the seat was opened by naming it (spokesman or 대변인).
    if (!/spokesman|대변인/i.test(ownerText)) return '';
    const ownerDay = RE_ISO_DAY.exec(ownerTs);
    if (!ownerDay) return ''; // no owner timestamp: cannot order the seat line, allow
    if (seatDate[1] < ownerDay[1]) return ''; // seat line older than the session's first owner message

    for (let i = ownerIdx + 1; i < lines.length; i++) {
      const line = lines[i];
      if (!line || (line.indexOf('"assistant"') < 0 && line.indexOf('"user"') < 0)) continue;
      const r = tryParse(line);
      if (!r) continue;
      if (r.type === 'user' && typeof (r.message && r.message.content) === 'string' && !/^\s*(<|Stop hook feedback)/.test(r.message.content)) return ''; // a later owner turn: the first-report window has passed (seat 1208e, JS-only gate first enforced)
      if (r.type !== 'assistant') continue;
      for (const block of textBlocks(r)) {
        if (blockHasReport(block)) return '';
      }
    }
    return REFUSAL;
  } catch (_) {
    return '';
  }
}

// Stop-hook check entry, same shape as stop-lint.js. Returns null (allow) or { deny: <refusal text> }.
function check(ctx) {
  wkLap('first-report: check');
  try {
    const input = (ctx && ctx.input) || {};
    if (input.hook_event_name === 'SubagentStop' || input.agent_id) return null;
    const sid = (ctx && ctx.sid) || input.session_id;
    const r = firstReportReason(input.transcript_path, sid, ctx && ctx.repoRoot, input.session_id);
    return r ? { deny: r } : null;
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'first-report', event: 'stop', tag: 'first-report', order: 35, check, firstReportReason, REFUSAL };
