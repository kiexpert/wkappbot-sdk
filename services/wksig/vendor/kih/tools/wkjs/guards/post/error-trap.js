'use strict';
// .tmp/post-ports/error-trap.js -- PROTO (not wired). JS twin of the PostToolUse error trap in
// tools/wkharness-claude-post.ps1: the trap body at lines 53-61 (record, then self-protect, then exit 0),
// the record writer tools/wkharness-common-posthookerrorrecord.ps1 lines 5-26, the self-protect wrapper
// tools/wkharness-common-postinitrollback.ps1 lines 131-139, and the summary print
// tools/wkharness-common-posthook/Show-WkPostHookErrorSummary.ps1 lines 1-21, called at host line 157.
// Event: post. The module is pure: every read goes through ctx.readText(path) and every append goes
// through ctx.appendLine(path, line). Self-protect and the summary mark are returned as actions for the
// runner to perform (see the report); this module never calls a revert or an overwrite itself.
// Fail-open: a throw inside the record drops only that record, and check() never throws.
// order: placeholder 90. ROOT sets the real slot against the post-hook order table before wiring.
// AUDIT 1214 (sector C) fixes, each pinned by error-trap.selftest.js:
//   - the unread summary is STDERR, not context: Show ps1 line 17 writes [Console]::Error, so the line must
//     never reach the model as additionalContext (it did before 1214).
//   - the record ts is the .NET round-trip 'o' form of UtcNow (record ps1 line 18): 7 fraction digits and
//     +00:00, not the JS toISOString Z form, since ps1 and twin append to the same hook-errors.jsonl.
//   - the trap cwd prefers $env:PWD, then the location (host lines 150-151 and 57), so env.PWD wins over ctx.cwd.
//   - the line count splits on CR, LF and CRLF (Get-Content reads with StreamReader.ReadLine).
//   - the mark is written with the trailing newline Set-Content adds (ctx.newline, else LF).
//   - IsNullOrWhiteSpace and the mark regex use .NET whitespace/digit classes; a non-ASCII digit in the mark
//     makes the ps1 [int] cast throw, which its catch turns into a silent summary.
// KNOWN DIFFERENCES (kept on purpose):
//   - the self-protect revert bodies (Invoke-WkPostInitRollback, Invoke-WkPostHarnessSourceRollback) are not
//     ported; selfProtect is an action that post-actions.js reports as skipped.
//   - the tool name comes from payload.tool_name; the ps1 trap reads $script:_wkPostToolName, which is empty
//     for an error raised before host line 150.
//   - the trap error comes from payload.trap_error, an interface of this twin (the ps1 trap catches its own errors).
//   - ps1 defect on Linux/macOS: $env:USERPROFILE and $env:TEMP are unset there, so the ps1 Join-Path throws and
//     both the record and the summary are silent; the twin uses ctx.home (USERPROFILE, else HOME) and ctx.tempDir.
//   - ConvertTo-Json escaping depends on the PowerShell version (5.1 escapes < > & ' as \u003c..., 7 escapes
//     U+0085, U+2028 and U+2029); the twin writes JSON.stringify output. The values are the same JSON.
//   - the appended line ends with LF (post-actions.js appendLine); Add-Content ends it with CRLF on Windows and,
//     on Windows PowerShell 5.1, starts a new file with a BOM.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'error-trap';
const HOOK_NAME = 'PostToolUse';                           // record ps1 line 19
const LOG_NAME = 'hook-errors.jsonl';                      // record ps1 line 16
const LOG_DIR = '.claude';                                 // record ps1 line 12
const MARK_NAME = 'wkharness_hook_errors_reported.count';  // summary ps1 line 9
const SELF_PROTECT_REASON = 'posthook initialization error'; // host ps1 line 58
const INT32_MAX = 2147483647;                              // [int] cast limit, summary ps1 line 13
// .NET regex \s: [\f\n\r\t\v\x85\p{Z}] (JS \s adds U+FEFF and lacks U+0085). Used with the u flag.
const NET_WS_CLASS = '[\\f\\n\\r\\t\\v\\x85\\p{Z}]';
// char.IsWhiteSpace: the same set (String.IsNullOrWhiteSpace).
const NET_BLANK_RE = new RegExp('^' + NET_WS_CLASS + '*$', 'u');
const MARK_RE = new RegExp('^' + NET_WS_CLASS + '*(\\p{Nd}+)', 'u');

// ps1 Join-Path: the separator follows the base path's style (backslash only when the base has no slash).
function joinPath(base, parts) {
  wkLap('error-trap: joinPath');
  const b = String(base);
  const sep = (b.indexOf('\\') >= 0 && b.indexOf('/') < 0) ? '\\' : '/';
  return b.replace(/[\\/]+$/, '') + sep + parts.join(sep);
}

// host lines 55: the message is $_.Exception.Message when present, else the error text itself.
function errorTextOf(payload) {
  wkLap('error-trap: errorTextOf');
  const e = payload ? payload.trap_error : null;
  if (e === null || e === undefined) return '';
  if (typeof e === 'object') return e.message ? String(e.message) : '';
  return String(e);
}

// Get-WkPostHookCommandText (postinitrollback ps1 lines 33-39): first non-blank command field wins.
function commandTextOf(payload) {
  wkLap('error-trap: commandTextOf');
  if (!payload) return '';
  const ti = payload.tool_input || {};
  const inp = payload.input || {};
  const cands = [ti.command, inp.command, payload.command, ti.CommandLine];
  for (const v of cands) {
    if (v && !NET_BLANK_RE.test(String(v))) return String(v);
  }
  return '';
}

// record ps1 line 18: [DateTimeOffset]::UtcNow.ToString('o') -> 2026-12-13T00:00:00.0000000+00:00.
// A Z-form ISO time (what ctx.nowIso gives) is rewritten to that form; anything else is kept as given.
function roundTripUtc(iso) {
  wkLap('error-trap: roundTripUtc');
  const m = /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,7}))?Z$/.exec(String(iso));
  if (!m) return String(iso);
  return m[1] + '.' + (m[2] || '').padEnd(7, '0') + '+00:00';
}

// record ps1 lines 17-23: fields in this order, ConvertTo-Json -Compress style (one line, no newline).
function recordLine(ctx, tool, errorText, cwd) {
  wkLap('error-trap: recordLine');
  const ts = roundTripUtc(ctx.nowIso ? String(ctx.nowIso()) : new Date().toISOString());
  return JSON.stringify({ ts: ts, hook: HOOK_NAME, tool: tool, error: errorText, cwd: cwd });
}

// record ps1 lines 16 and 24: the append target and the append call. The call goes through ctx only.
// A throw from ctx.appendLine is swallowed here, as the ps1 record swallows its own failure (line 25).
function writeRecord(ctx, tool, errorText, cwd) {
  wkLap('error-trap: writeRecord');
  const p = joinPath(ctx.home, [LOG_DIR, LOG_NAME]);
  const line = recordLine(ctx, tool, errorText, cwd);
  try {
    ctx.appendLine(p, line);
  } catch (_) {
    return null;
  }
  return { kind: 'appendRecord', path: p, line: line };
}

// postinitrollback ps1 lines 131-139: Invoke-WkPostHookSelfProtect runs once, from the trap only.
// The revert it names is not ported here; the action carries its arguments for the runner.
function selfProtectAction(commandText, cwd) {
  wkLap('error-trap: selfProtectAction');
  return { kind: 'selfProtect', path: cwd, line: JSON.stringify({ commandText: commandText, reason: SELF_PROTECT_REASON }) };
}

// Show ps1 line 17, with $newCount filled in.
function summaryText(newCount) {
  wkLap('error-trap: summaryText');
  return '[hook-errors] ' + newCount + ' unread errors -- check: cat ~/.claude/hook-errors.jsonl | tail';
}

// Get-Content | ForEach-Object count: one per line (StreamReader.ReadLine ends a line at CR, LF or CRLF),
// a trailing line end does not add a line.
function countLines(text) {
  wkLap('error-trap: countLines');
  if (!text) return 0;
  const parts = String(text).split(/\r\n|\r|\n/);
  if (parts.length > 0 && parts[parts.length - 1] === '') parts.pop();
  return parts.length;
}

// Show ps1 lines 11-14: the mark holds a count; the first integer at the start is the last reported count.
// Get-Content strips a BOM. .NET \d also matches non-ASCII digits, which the [int] cast then refuses: that throw
// (and an Int32 overflow) ends the ps1 summary in its catch, so it is rethrown here and check() stays silent.
function lastCount(raw) {
  wkLap('error-trap: lastCount');
  const m = MARK_RE.exec(String(raw || '').replace(/^\uFEFF/, ''));
  if (!m) return 0;
  if (!/^[0-9]+$/.test(m[1])) throw new Error('mark is not an Int32');
  const n = parseInt(m[1], 10);
  if (n > INT32_MAX) throw new Error('mark is not an Int32');
  return n;
}

// Show-WkPostHookErrorSummary (ps1 lines 1-21). Runs on every post that did not trap (host line 157).
function summarize(ctx) {
  wkLap('error-trap: summarize');
  const out = { stderr: [], actions: [] };
  const env = ctx.env || {};
  if (env.wkharness_SELFTEST === '1') return out;          // ps1 line 2
  const logPath = joinPath(ctx.home, [LOG_DIR, LOG_NAME]);  // ps1 line 4
  const count = countLines(ctx.readText(logPath));          // ps1 lines 5-7
  if (count <= 0) return out;                               // ps1 line 8
  const markPath = joinPath(ctx.tempDir, [MARK_NAME]);      // ps1 line 9
  const last = lastCount(ctx.readText(markPath));           // ps1 lines 10-13
  if (count > last) {                                       // ps1 line 15
    out.stderr.push(summaryText(count - last));             // ps1 lines 16-17: [Console]::Error, never context
    // ps1 line 18 overwrites the mark with the full count (Set-Content adds the line end). An overwrite is not
    // an append, so it is described here and performed by the runner, never by this module.
    out.actions.push({ kind: 'setMark', path: markPath, line: String(count) + (ctx.newline || '\n') });
  }
  return out;
}

// The trap branch (host lines 55-60): record, then self-protect, then nothing else. The summary does
// not run on this branch because the ps1 trap ends in exit 0 before line 157.
function trapBranch(out, payload, errorText, ctx) {
  wkLap('error-trap: trapBranch');
  const cwd = String((ctx.env && ctx.env.PWD) || ctx.cwd || '');
  const tool = String((payload && payload.tool_name) || '');
  const rec = writeRecord(ctx, tool, errorText, cwd);
  if (rec) out.actions.push(rec);
  out.actions.push(selfProtectAction(commandTextOf(payload), cwd));
  return out;
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 90,
  check(payload, ctx) {
    wkLap('error-trap: check');
    const out = { context: [], stderr: [], actions: [] };
    const c = ctx || {};
    try {
      const errorText = errorTextOf(payload);
      if (errorText !== '') return trapBranch(out, payload, errorText, c);
      const s = summarize(c);
      out.stderr.push.apply(out.stderr, s.stderr);
      out.actions.push.apply(out.actions, s.actions);
    } catch (_) { /* fail-open: a failed read or summary is silent, as the ps1 try/catch at summary line 20 */ }
    return out;
  },
  _internals: {
    joinPath, errorTextOf, commandTextOf, roundTripUtc, recordLine, writeRecord, selfProtectAction,
    summaryText, countLines, lastCount, summarize, trapBranch, SELF_PROTECT_REASON, MARK_NAME,
  },
};
