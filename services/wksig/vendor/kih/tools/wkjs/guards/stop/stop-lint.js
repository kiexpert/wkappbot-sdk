// wkappbot skill read harness-stop-guard  # Usage: the Stop gates this file ports, and their order
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: selftest and ps1-vs-js parity run from canonical
// stop-lint -- JS port of the Stop-hook lint-first gate for a SPOKESMAN seat.
// Ports: tools/wkharness-claude-stop/Get-WkStopLintFirstReason.ps1 (lintFirstReason, lintTailReason,
// textOf, norm) and tools/wkharness-claude-stop/Test-WkSpokesmanSeat.ps1 (isSpokesmanSeat).
// FAIL DIRECTION: any missing file, parse trouble or throw returns '' (allow) or null (allow).
// Zero npm dependencies. Node 18+ CommonJS. Refusal texts are byte-identical to the ps1 strings
// with KihRoot and SessionId substituted.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const fs = require('fs');
const path = require('path');
const { StringDecoder } = require('string_decoder');

const RE_MSG = /"type"\s*:\s*"(?:user|assistant)"/;
const RE_ASST = /"type"\s*:\s*"assistant"/;
const RE_USER = /"type"\s*:\s*"user"/;
const RE_STR_CONTENT = /"content"\s*:\s*"/;
const RE_LINT_CMD = /wk-stop-lint\.ps1/i;
const RE_DRAFT = /-DraftFile\s+("[^"]+"|\S+)/;
const RE_LINT_CLEAN = /LINT CLEAN/i;
const RE_SEAT_ID = /^(?:agent-)?([0-9a-fA-F-]{8,})$/;
let lastVerbatimNotice = '';

function str(x) {
  wkLap('str');
  return x == null ? '' : String(x);
}

function ieq(a, b) {
  wkLap('ieq');
  return str(a).toLowerCase() === str(b).toLowerCase();
}

function toArray(x) {
  wkLap('toArray');
  if (x == null) return [];
  return Array.isArray(x) ? x : [x];
}

function containsCI(line, needleLower) {
  wkLap('containsCI');
  return line.toLowerCase().indexOf(needleLower) >= 0;
}

// owner 2026-12-08: a LINT CLEAN stop is allowed; the notice lists only the draft paragraphs the reply left out.
function verbatimNotice(draftRel, draft, reply) {
  wkLap('verbatimNotice');
  const r = norm(reply);
  const miss = str(draft).split(/\n\s*\n/).map((p) => p.trim()).filter(Boolean).filter((p) => !r.includes(norm(p)));
  if (!miss.length) return '[stop-lint-verbatim] allowed: the reply holds every paragraph of the linted draft (' + draftRel + ').';
  return '[stop-lint-verbatim] allowed: the linted draft (' + draftRel + ') passed; ' + miss.length + ' paragraph(s) of it were left out of the reply:\n' + miss.join('\n\n');
}

function tryParse(line) {
  wkLap('tryParse');
  try {
    const v = JSON.parse(line);
    return v && typeof v === 'object' ? v : null;
  } catch (_) {
    return null;
  }
}

function readAllLines(file) {
  wkLap('readAllLines');
  const text = fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');
  return text.split(/\r\n|\r|\n/);
}

// First maxLines lines only, read in 64 KB chunks so a huge transcript costs nothing here.
function readHeadLines(file, maxLines) {
  wkLap('readHeadLines');
  const fd = fs.openSync(file, 'r');
  const decoder = new StringDecoder('utf8');
  const buf = Buffer.alloc(65536);
  let text = '';
  let newlines = 0;
  try {
    let pos = 0;
    for (;;) {
      const n = fs.readSync(fd, buf, 0, buf.length, pos);
      if (n <= 0) break;
      pos += n;
      const piece = decoder.write(buf.subarray(0, n));
      text += piece;
      newlines += piece.split('\n').length - 1;
      if (newlines > maxLines) break;
    }
    text += decoder.end();
  } finally {
    fs.closeSync(fd);
  }
  return text.replace(/^\uFEFF/, '').split(/\r\n|\r|\n/).slice(0, maxLines);
}

function hasBlockType(row, type) {
  wkLap('hasBlockType');
  for (const b of toArray(row && row.message && row.message.content)) {
    if (b && ieq(b.type, type)) return true;
  }
  return false;
}

// text of a message row's content: a plain string, or the joined text of text and tool_result blocks
function textOf(content) {
  wkLap('textOf');
  if (typeof content === 'string') return content;
  const parts = [];
  for (const b of toArray(content)) {
    if (b == null) continue;
    if (ieq(b.type, 'text')) parts.push(str(b.text));
    else if (ieq(b.type, 'tool_result')) parts.push(textOf(b.content));
  }
  return parts.join(' ');
}

function norm(text) {
  wkLap('norm');
  return str(text).replace(/\s+/g, ' ').trim();
}

// Get-WkStopLintDraftRel (ps1 line 16): the -DraftFile of the lint run on record; else .tmp/draft.md when
// that file exists under the repo root; else .tmp/draft.txt.
function lintDraftRel(kihRoot, lintBlock) {
  wkLap('lintDraftRel');
  if (lintBlock) {
    const m = RE_DRAFT.exec(str(lintBlock.input && lintBlock.input.command));
    if (m) return m[1].replace(/^"+|"+$/g, '');
  }
  if (str(kihRoot) && fs.existsSync(path.join(str(kihRoot), '.tmp', 'draft.md'))) return '.tmp/draft.md';
  return '.tmp/draft.txt';
}

// Get-WkStopSeatDraftRel (ps1 line 29): the -DraftFile of the lint run on record; else a real seat id
// (8 or more hex or uuid chars, an agent- prefix allowed) names .tmp/draft-<first 8 hex chars>.md; any
// other id falls back to lintDraftRel.
function seatDraftRel(seatId, kihRoot, lintBlock) {
  wkLap('seatDraftRel');
  if (lintBlock) {
    const m = RE_DRAFT.exec(str(lintBlock.input && lintBlock.input.command));
    if (m) return m[1].replace(/^"+|"+$/g, '');
  }
  const sid = RE_SEAT_ID.exec(str(seatId));
  if (sid) {
    const hex = sid[1].replace(/-/g, '');
    if (hex.length >= 8) return '.tmp/draft-' + hex.substring(0, 8).toLowerCase() + '.md';
  }
  return lintDraftRel(kihRoot, lintBlock);
}

// ps1 line 79: the spokesman-stop refusal, built from seatDraftRel with no lint block.
function firstRefusal(kihRoot, sid) {
  wkLap('firstRefusal');
  return "[stop-lint-first] spokesman stop without a lint run since the owner's newest message. Write the reply to a draft path you choose, passed as -DraftFile (any path, e.g. " + seatDraftRel(sid, kihRoot, null) + "), run pwsh -NoProfile -File " + str(kihRoot) + "/tools/wkharness-claude-stop/wk-stop-lint.ps1 -DraftFile YOUR-DRAFT -SessionId " + str(sid) + " until it prints LINT CLEAN, then send that text. -> wkappbot skill read harness-stop-guard";
}

// Test-WkSpokesmanSeat: true when this session is an owner-appointed spokesman.
function isSpokesmanSeat(transcriptPath, sid, rootsJson) {
  wkLap('isSpokesmanSeat');
  try {
    if (rootsJson && sid) {
      const r = JSON.parse(rootsJson);
      for (const s of toArray(r && r.spokesmen)) {
        if (s && ieq(s.sid, sid)) return true;
      }
    }
    if (!transcriptPath || !fs.existsSync(transcriptPath)) return false;
    const kSpk = '\uB300\uBCC0\uC778';
    const kDuty = '\uC5C5\uBB34';
    const kCont = '\uC774\uC5B4';
    const kStart = '\uC2DC\uC791';
    for (const line of readHeadLines(transcriptPath, 400)) {
      if (!RE_USER.test(line)) continue;
      const j = tryParse(line);
      if (!j) continue;
      const c = j.message && j.message.content;
      if (typeof c !== 'string') continue;
      if (/\bspokesman\b/i.test(c)) return true;
      if (c.includes(kSpk) && (c.includes(kDuty) || c.includes(kCont) || c.includes(kStart))) return true;
    }
    return false;
  } catch (_) {
    return false;
  }
}

// Called only when the newest lint RUN is found at lintIndex. Two checks on the trailing rows:
// LAST-3: the reply must follow a LINT CLEAN tool_result of that lint run, and no other tool call
//         may sit between the lint and the reply.
// VERBATIM: the whitespace-collapsed reply must equal the whitespace-collapsed -DraftFile linted.
function lintTailReason(lines, lintIndex, lintBlock, kihRoot, sessionId) {
  wkLap('lintTailReason');
  const replyTexts = [];
  const windowRows = [];
  let inReply = true;
  let j = lines.length - 1;
  while (j > lintIndex && windowRows.length < 3) {
    const line = lines[j];
    j--;
    if (!line || !RE_MSG.test(line)) continue;
    const r = tryParse(line);
    if (!r) return '';
    if (inReply && ieq(r.type, 'assistant') && !hasBlockType(r, 'tool_use')) {
      replyTexts.unshift(textOf(r.message && r.message.content));
      continue;
    }
    inReply = false;
    windowRows.push(r);
  }
  let verdict = 'refuse';
  for (const r of windowRows) {
    if (ieq(r.type, 'assistant') && hasBlockType(r, 'tool_use')) break;
    if (ieq(r.type, 'user') && hasBlockType(r, 'tool_result')) {
      for (const b of toArray(r.message && r.message.content)) {
        if (b && ieq(b.type, 'tool_result') && ieq(b.tool_use_id, lintBlock && lintBlock.id)) {
          if (RE_LINT_CLEAN.test(textOf(b.content))) verdict = 'pass';
        }
      }
      break;
    }
  }
  // Get-WkStopLintTailReason line 150: the seat draft path (its -DraftFile, else the per-seat draft), computed BEFORE the refusal.
  const draftRel = seatDraftRel(sessionId, kihRoot, lintBlock);
  if (verdict !== 'pass') {
    // the script path comes FIRST: the seat sees this line cut at 170 characters (stop-brief.js)
    return '[stop-lint-last] Until LINT CLEAN, run pwsh -NoProfile -File ' + str(kihRoot) + '/tools/wkharness-claude-stop/wk-stop-lint.ps1 -DraftFile ' + draftRel + ', then send it unchanged. -> wkappbot skill read harness-stop-guard';
  }
  const draftPath = path.isAbsolute(draftRel) ? draftRel : path.join(str(kihRoot), draftRel);
  if (!fs.existsSync(draftPath)) return '';
  const draft = fs.readFileSync(draftPath, 'utf8');
  const reply = replyTexts.join(' ');
  if (norm(draft) !== norm(reply)) {
    lastVerbatimNotice = verbatimNotice(draftRel, draft, reply);
    return '[stop-lint-verbatim] the sent reply differs from the linted draft (' + draftRel + '). Send the linted text exactly, without splitting or rewording. -> wkappbot skill read harness-stop-guard';
  }
  return '';
}

// Lint-first gate for a spokesman stop. Returns the refusal line, or '' to allow.
function lintFirstReason(transcriptPath, sessionId, kihRoot) {
  wkLap('lintFirstReason');
  try {
    if (!transcriptPath || !String(transcriptPath).trim()) return '';
    if (!fs.existsSync(transcriptPath)) return '';
    if (!isSpokesmanSeat(transcriptPath, sessionId, '')) return '';
    const lines = readAllLines(transcriptPath);
    for (let i = lines.length - 1; i >= 0; i--) {
      const line = lines[i];
      if (!line) continue;
      // a lint RUN: an assistant Bash tool_use whose command names wk-stop-lint.ps1
      if (containsCI(line, 'wk-stop-lint.ps1') && RE_ASST.test(line)) {
        const r = tryParse(line);
        if (r) {
          for (const b of toArray(r.message && r.message.content)) {
            if (b == null) continue;
            if (ieq(b.type, 'tool_use') && ieq(b.name, 'Bash') && RE_LINT_CMD.test(str(b.input && b.input.command))) {
              return lintTailReason(lines, i, b, kihRoot, sessionId);
            }
          }
        }
        continue;
      }
      // QUEUED OWNER LINE (owner 2026-12-02, seat 1202): an owner message enqueued after the newest lint or owner row
      // makes this stop the plain interim the queued-interim gate demands; the queued line is answered next turn.
      if (line.includes('"queue-operation"') && line.includes('"enqueue"')) {
        const q = tryParse(line);
        if (q && q.type === 'queue-operation' && q.operation === 'enqueue') return '';
      }
      // the owner's newest row: a user row whose content is a plain string, not '<...' and not stop feedback
      if (RE_USER.test(line) && RE_STR_CONTENT.test(line)) {
        const r = tryParse(line);
        if (r && ieq(r.type, 'user') && typeof (r.message && r.message.content) === 'string') {
          const t = r.message.content.trimStart();
          if (!(t.startsWith('<') || t.startsWith('Stop hook feedback'))) {
            return firstRefusal(kihRoot, sessionId);
          }
        }
      }
    }
    return '';
  } catch (_) {
    return '';
  }
}

// Stop-hook check entry. Returns null (allow) or { deny: <refusal text> } or { verdict: 'context', text: <notice> }. Fails open.
function check(ctx) {
  wkLap('check');
  try {
    const input = (ctx && ctx.input) || {};
    if (input.hook_event_name === 'SubagentStop' || input.agent_id) return null;
    const sid = (ctx && ctx.sid) || input.session_id;
    lastVerbatimNotice = '';
    const r = lintFirstReason(input.transcript_path, sid, ctx && ctx.repoRoot);
    if (r && r.startsWith('[stop-lint-verbatim]') && lastVerbatimNotice) return { verdict: 'context', text: lastVerbatimNotice };
    return r ? { deny: r } : null;
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'stop-lint', event: 'stop', tag: 'stop-lint', order: 30, check, lintFirstReason, isSpokesmanSeat, lintTailReason };
