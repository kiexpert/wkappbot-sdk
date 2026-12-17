'use strict';
// PROTO (not wired) - JS twin of the forced-like PAYMENT duty in tools/wkharness-claude-post.ps1 (call sites at lines 837, 970
// and 1000). The function it mirrors is tools/wkharness-common-forcedlike/Add-WkForcedLikePayment.ps1 lines 4-71.
// Event: post. For a shell call whose command is `wkappbot skill edit ID ... --like` (ps1 line 8), when the tool result has a
// [SKILL line naming a step, pulse, update, move or add with no refusal word (ps1 lines 40-44), it appends the liked id to
// .tmp/forced-like-<sid>.txt, one id per line, unless that id is already there (ps1 line 67 -notin, case-insensitive).
// tools/wkjs/guards/pre/forced-like.js reads that ledger with ledgerIds(). It never creates .tmp: a missing folder is a silent
// skip (ps1 line 57). The ps1 prints no notice, so this twin returns no text. ctx.repoRoot overrides the repo folder for tests
// (ps1 line 56 uses Get-Location). ctx.sid is the session id (ps1 lines 47-50).
// Parity 1214 (ps-shim): the command is Get-wkharnessCommandText (the caller's $cmd / $_pcCmd: input alias, top-level
// payload, CommandLine before command); the output candidates are tested with PowerShell truth and cast with [string],
// the top-level output and stdout included; the ledger is read as Get-Content reads it (a byte-order mark dropped, lines
// split on CRLF or LF, blank lines dropped, no trim) and the new line ends in [Environment]::NewLine (CRLF on Windows).
// Left as is: a new file is written without a byte-order mark; when the existing ledger lacks a final newline one is added
// first, so the new id is not glued onto the last line (the ps1 would glue it, a ps1 bug); the ledger folder is
// ctx.repoRoot/.tmp where the ps1 uses Get-Location/.tmp, because the pre forced-like reader (mode js) uses repoRoot and
// the two must share one folder.
// Not ported: the ps1 has no transcript scan. The pre guard's transcriptLikes() is the second paid-like source and stays there.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark: this proto sits outside tools/wkjs until ROOT wires it */ }

const TAG = 'forced-like-pay';
const LEDGER_DIR = '.tmp'; // ps1 line 56
const LIKE_GATE_RE = /wkappbot\s+skill\s+edit\b.*--like\b/i; // ps1 line 8
const SKILL_ID_RE = /wkappbot\s+skill\s+edit\s+([A-Za-z0-9\-_]+)/i; // ps1 line 11
const SKILL_LINE_RE = /^\s*\[SKILL/i; // ps1 line 40
const REFUSAL_RE = /(?:refused|blocked|denied|no suggestion found|no step matched)/i; // ps1 line 43
const SUCCESS_RE = /(?:step\s+\d+|pulse|updated|moved|added)/i; // ps1 line 44

// ps1 lines 8 and 11: the command text of the shell call. Missing or non-string command = empty.
function commandOf(ctx) {
  wkLap('forced-like-pay: commandOf');
  return ps.commandText(ps.payloadOf(ctx));
}

// ps1 lines 33-38: the first truthy candidate wins, in the ps1 order, cast with [string]. $ToolOutput is the caller's
// [string]$j.tool_response.output (ps1 line 970); the rest are read from the hook payload.
function outputOf(ctx) {
  wkLap('forced-like-pay: outputOf');
  const j = ps.payloadOf(ctx);
  const r = j.tool_response;
  const field = (src, name) => { const k = ps.propKey(src, name); return k === undefined ? undefined : src[k]; };
  const cands = [ctx.toolOutput, field(r, 'output'), field(r, 'stdout'), r, field(j, 'output'), field(j, 'stdout'),
    ctx.output, ctx.stdout];
  for (const c of cands) {
    if (ps.psTruthy(c)) return ps.psString(c);
  }
  return '';
}

// ps1 lines 39-44: true only when the [SKILL result lines show a success word and no refusal word.
function resultVerdict(out) {
  wkLap('forced-like-pay: resultVerdict');
  if (!out || !out.trim()) return false;
  const lines = out.split('\n').filter((l) => SKILL_LINE_RE.test(l));
  if (lines.length === 0) return false;
  const text = lines.join('\n');
  if (REFUSAL_RE.test(text)) return false;
  return SUCCESS_RE.test(text);
}

// ps1 lines 56-69: append skillId to .tmp/forced-like-<sid>.txt unless already present. Returns true when a line was written.
function recordLike(repoRoot, sid, skillId, eol) {
  wkLap('forced-like-pay: recordLike');
  const dir = path.join(repoRoot, LEDGER_DIR);
  if (!fs.existsSync(dir)) return false; // ps1 line 57: skip, never create
  const file = path.join(dir, 'forced-like-' + sid + '.txt');
  let raw = '';
  try { raw = fs.readFileSync(file, 'utf8'); } catch (_) { raw = ''; } // ps1 lines 61-64: unreadable = empty set
  // Get-Content: BOM dropped, lines split on CRLF, LF or CR, no trim; Where-Object drops blank and whitespace-only lines.
  const paid = ps.stripBom(raw).split(/\r\n|\n|\r/).filter((l) => l.trim() !== '');
  const low = skillId.toLowerCase();
  if (paid.some((p) => p.toLowerCase() === low)) return false; // -notin compares without case
  const nl = eol || '\n';
  const sep = raw && !/[\r\n]$/.test(raw) ? nl : '';
  fs.appendFileSync(file, sep + skillId + nl, 'utf8');
  return true;
}

// ps1 lines 1-71 as one function. Returns allow in every case; the ledger write is the only effect.
function check(ctx) {
  wkLap('forced-like-pay: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    const cmd = commandOf(ctx);
    if (!cmd || !LIKE_GATE_RE.test(cmd)) return { verdict: 'allow' };
    const m = SKILL_ID_RE.exec(cmd);
    if (!m) return { verdict: 'allow' };
    if (!resultVerdict(outputOf(ctx))) return { verdict: 'allow' };
    const j = ps.payloadOf(ctx);
    const sid = ctx.sid ? String(ctx.sid) : ps.psString(j.session_id || j.sessionId || '');
    if (!sid) return { verdict: 'allow' }; // ps1 line 50
    recordLike(String(ctx.repoRoot || process.cwd()), sid, m[1], ps.eolOf(ctx));
    return { verdict: 'allow' };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { commandOf, outputOf, resultVerdict, recordLike, LEDGER_DIR },
};
