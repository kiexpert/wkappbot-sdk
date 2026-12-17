'use strict';
// tools/wkjs/guards/pre/stall-guard.js -- PROTO JS port of the stall window in tools/wkharness-guards-infra.ps1 (lines 177-247).
// Ported: exempt tools, window state (idle reset 300 s), tier allowance, the three resets (user turn, queue enqueue,
// recent delegation), the two block texts. The weekly-pace penalty was DELETED (owner 2026-12-06:
// pace cannot be measured on shared VMs), so every tier keeps its base allowance.
// Ported (s1130): every exemption of tools/wkharness-guards-infra/Test-WkStallExempt.ps1, as isStallExempt(ctx).
// NOT ported (see report.txt): the agy invoke_subagent check, and the shared-temp state file (state lives in ctx.ledger).
// Fail-open: any throw returns "allow".
const fs = require('fs');
const path = require('path');

const CANONICAL_DIR = __dirname;
let wkLapFn = null;
try { wkLapFn = require('../../contract').wkLap; } catch (_) { /* no-op below */ }
if (typeof wkLapFn !== 'function') {
  try { wkLapFn = require(path.join(CANONICAL_DIR, '..', '..', 'contract')).wkLap; } catch (_) { /* no-op below */ }
}
const wkLap = typeof wkLapFn === 'function' ? wkLapFn : () => {};

const WINDOW_IDLE_SEC = 300;                 // ps1 infra:190 -- a gap over 300 s since lastToolAt starts a new window
const DELEGATION_RECENT_MS = 3 * 60 * 1000;  // ps1 infra:231 -- Get-WkLastDelegationTs within 3 minutes
const EXEMPT_TOOLS = ['Agent', 'TodoRead', 'TaskGet', 'TaskList', 'TaskOutput', 'Skill']; // ps1 infra:177 (+ Skill, TIER0)
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const EDIT_TOOLS = ['Edit', 'Write', 'Update'];
// Test-WkStallExempt.ps1 exemption patterns, verbatim (ps1 line in brackets).
const CD_RECOVERY_RX = /^\s*(?:cd|chdir|Set-Location)\b\s*(?:-|~|\.{1,2}(?:[\\/]\.{1,2})*[\\/]?)?\s*$/i;          // ps1:28
const CURATED_RX = /(?:^\s*(?:[\w./\\-]*[\\/])?(?:wkhippo|wkdoctor)\b|wkappbot(?:\.exe)?\s+suggest\b)/i;              // ps1:30
const LAUNCHER_RX = /(?:^|[\s;&|])(?:Agent\.cmd|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|wkagy|codex|wkroot)\b/i; // ps1:33
const DRAFT_RX = /[\\/]\.tmp[\\/]draft\.(?:md|txt)$/i;                                                             // ps1:38
const STOP_LINT_RX = /^\s*(?:pwsh|powershell)\s+-NoProfile\s+-File\s+\S*wk-stop-lint\.ps1(?:\s[^;&|<>]*)?$/i;      // ps1:39
const GIT_PUSH_RX = /^\s*git\s+push\b/i;
const PUSH_CHAIN_RX = /[;&|`\n\r]|\$\(/;
const GIT_ADD_RX = /^\s*git(?:\s+-C\s+\S+)?\s+add\b/i;
const WKPUSH_RX = /^\s*(?:bash\s+)?(?:\S*[\\/])?wkpush\.sh\b/i;
const GIT_COMMIT_RX = /^\s*git\s+commit\b/i;                                                                       // ps1:48
const TIER_DEFAULT_MIN = { opus: 7, sonnet: 6, gemini_pro: 7, flash: 4, gpt: 7, haiku: 3 }; // wkharness-common-classify.ps1:276-282
const TIER_ENV = {
  opus: 'wkharness_STALL_OPUS_MIN', sonnet: 'wkharness_STALL_SONNET_MIN', gemini_pro: 'wkharness_STALL_GEMINI_PRO_MIN',
  flash: 'wkharness_STALL_FLASH_MIN', gpt: 'wkharness_STALL_GPT_MIN', haiku: 'wkharness_STALL_HAIKU_MIN',
};
const CHEAP_TIERS = ['haiku', 'flash'];      // cheap sessions keep the base allowance (ps1 infra:14-47)
const TS_RX = /"timestamp"\s*:\s*"([^"]+)"/;

function allowanceSec(tier) {
  wkLap('stall-guard: allowanceSec');
  const key = Object.prototype.hasOwnProperty.call(TIER_DEFAULT_MIN, tier) ? tier : 'haiku';
  const raw = parseInt(process.env[TIER_ENV[key]] || '', 10);
  const min = Number.isFinite(raw) ? raw : TIER_DEFAULT_MIN[key];
  return 60 * min;
}

function tierOf(model) {
  wkLap('stall-guard: tierOf');
  const m = String(model || '').toLowerCase();
  if (m.includes('haiku')) return 'haiku';
  if (m.includes('sonnet')) return 'sonnet';
  if (m.includes('gemini')) return m.includes('flash') ? 'flash' : 'gemini_pro';
  if (m.includes('gpt')) return 'gpt';
  return 'opus';
}

// One plain command: after quoted strings are dropped no chain, redirect, backtick or substitution is left (same test as queued-interim-gate plainOneCommand).
function plainOneCommand(cmd) {
  wkLap("stall-guard: plainOneCommand");
  return !/[;&|`<>\n\r$]/.test(String(cmd).replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, ""));
}

function isExemptShell(toolName, command) {
  wkLap('stall-guard: isExemptShell');
  if (!SHELL_TOOLS.includes(toolName)) return false;
  const c = String(command || '');
  // ps1 Test-WkStallExempt line 16: a wkappbot skill command anywhere in the command. git is NOT exempt here (owner 2026-09-08;
  // only git commit, GIT_COMMIT_RX below), and the code has no wk-prefix rule (the infra:156 comment is stale).
  return /wkappbot(?:\.exe)?\s+skill\b/i.test(c);
}

// The file a tool call writes: tool_input.file_path (Claude Code shape) or a flat file_path / ctx.filePath.
function filePathOf(ctx) {
  wkLap('stall-guard: filePathOf');
  const input = ctx.input || {};
  const ti = input.tool_input || input.toolInput || {};
  return String(input.file_path || input.filePath || ti.file_path || ti.filePath || ctx.filePath || '');
}

// Every exemption of tools/wkharness-guards-infra/Test-WkStallExempt.ps1, in ps1 order. True = exempt (check returns allow).
function isStallExempt(ctx) {
  wkLap('stall-guard: isStallExempt');
  const toolName = String(ctx.toolName || '');
  const cmd = String(ctx.command || '');
  const input = ctx.input || {};
  const shell = SHELL_TOOLS.includes(toolName);
  const edit = EDIT_TOOLS.includes(toolName);
  const filePath = filePathOf(ctx);
  if (EXEMPT_TOOLS.includes(toolName)) return true;                       // ps1:15 Skill (+ infra:177 tools)
  if (isExemptShell(toolName, cmd)) return true;                          // ps1:16 wkappbot skill; earlier git / wk- port
  if (shell && CD_RECOVERY_RX.test(cmd)) return true;                     // ps1:28 bare cd / cd - / cd ~ / dot-only cd
  if (shell && CURATED_RX.test(cmd)) return true;                         // ps1:30 wkhippo / wkdoctor / wkappbot suggest
  if (shell && LAUNCHER_RX.test(cmd)) return true;                        // ps1:33 delegation launchers
  if (edit && tierOf(input.model || ctx.model) === 'haiku') return true;  // ps1:34 haiku session writes
  if (edit && /\.md$/i.test(filePath)) return true;                       // ps1:35 any .md write
  if (edit && DRAFT_RX.test(filePath)) return true;                       // ps1:38 .tmp/draft.md or .tmp/draft.txt
  if (shell && STOP_LINT_RX.test(cmd)) return true;                       // ps1:39 bare wk-stop-lint.ps1 run
  if (shell && GIT_COMMIT_RX.test(cmd)) return true;                      // ps1:48 landing git commit
  if (shell && GIT_PUSH_RX.test(cmd) && !PUSH_CHAIN_RX.test(cmd.replace(/"[^"]*"|'[^']*'/g, String()))) return true; // single unchained landing git push
  if (shell && (GIT_ADD_RX.test(cmd) || WKPUSH_RX.test(cmd)) && plainOneCommand(cmd)) return true; // landing: one plain git add or wkpush.sh
  if (require('./busy-fleet-comms').isCommsCall(toolName, cmd)) return true; // owner order 2026-12-12: talking to another intelligence or to GitHub is never a stall
  if (ctx.isSubagent === true) return true;                               // ps1:56 subagent executor
  return false;
}

function readTailLines(file, maxBytes = 4 * 1024 * 1024) {
  wkLap('stall-guard: readTailLines');
  try {
    if (!file || !fs.existsSync(file)) return [];
    const size = fs.statSync(file).size;
    const start = Math.max(0, size - maxBytes);
    const buf = Buffer.alloc(size - start);
    const fd = fs.openSync(file, 'r');
    try { fs.readSync(fd, buf, 0, buf.length, start); } finally { fs.closeSync(fd); }
    const lines = buf.toString('utf8').split('\n');
    if (start > 0) lines.shift(); // first line may be cut mid-record
    return lines;
  } catch (_) {
    return [];
  }
}

function lineMs(line) {
  wkLap('stall-guard: lineMs');
  const m = TS_RX.exec(line);
  return m ? Date.parse(m[1]) : NaN;
}

// SIGNAL: a genuine user-role line (tool_result envelopes excluded), the ps1 userturn.ps1:57 rule.
function userTurnAfter(lines, sinceMs) {
  wkLap('stall-guard: userTurnAfter');
  for (const ln of lines) {
    if (!/"type"\s*:\s*"user"/.test(ln) || /tool_result/.test(ln)) continue;
    if (lineMs(ln) > sinceMs) return true;
  }
  return false;
}

// SIGNAL: a queue-operation enqueue line (useractivity.ps1 SIGNAL 2).
function queueActivityAfter(lines, sinceMs) {
  wkLap('stall-guard: queueActivityAfter');
  for (const ln of lines) {
    if (!/"type"\s*:\s*"queue-operation"/.test(ln) || !/"operation"\s*:\s*"enqueue"/.test(ln)) continue;
    if (lineMs(ln) > sinceMs) return true;
  }
  return false;
}

// SIGNAL: a delegation dispatch (Agent tool_use) or completion (task-notification) inside the last 3 minutes.
// Simplified: the ps1 Get-WkLastDelegationTs also correlates blocked attempts; that is not ported.
function delegationWithin(lines, nowMs) {
  wkLap('stall-guard: delegationWithin');
  for (const ln of lines) {
    if (!(/"name"\s*:\s*"Agent"/.test(ln) || /<task-notification/.test(ln))) continue;
    const t = lineMs(ln);
    if (Number.isFinite(t) && nowMs - t < DELEGATION_RECENT_MS) return true;
  }
  return false;
}

function waitLine() {
  wkLap('stall-guard: waitLine');
  if (process.env.WKROOT_SESSION_ID || process.env.WKROOT_RESUME_ID) {
    return '  2. You are a HEADLESS wkroot root: there is no user to wait for. Never end your turn over this refusal and never write DESCENT BLOCKED for it -- dispatch one real sector now and continue your order.';
  }
  return '  2. Wait for user reply (resets window).'; // Get-WkStallWaitLine.ps1:7
}

function denyText(tier) {
  wkLap('stall-guard: denyText');
  const head = tier === 'haiku'
    ? '[stall-guard] Solo stall limit hit. Delegate one real task.'
    : '[stall-guard] Solo loop stall limit hit -- delegate one real task.';
  const delegate = "  1. DELEGATE: Agent.cmd --model haiku '...' (resets window).";
  const rule = "  A skill edit does NOT reset this window (owner 2026-09-08). Never write a 'Stall reset ...' or 'Score boost ...' step: a step must record a rule you learned.";
  return `${head}\n${delegate}\n${waitLine()}\n${rule}\n  -> wkappbot skill read harness-stall-guard`;
}

// Window state: sessionId, firstToolAt, lastToolAt. Reset when another session wrote it, it is missing,
// or lastToolAt is more than 300 s old (ps1 infra:190-192).
function loadWindow(ledger, sid, nowMs) {
  wkLap('stall-guard: loadWindow');
  let s = null;
  try { s = ledger.readJson('stall.json', null); } catch (_) { s = null; }
  const nowIso = new Date(nowMs).toISOString();
  const lastMs = s && s.lastToolAt ? Date.parse(s.lastToolAt) : NaN;
  const reset = !s || s.sessionId !== sid || !s.firstToolAt || !Number.isFinite(lastMs)
    || (nowMs - lastMs) / 1000 > WINDOW_IDLE_SEC;
  if (reset) return { sessionId: sid, firstToolAt: nowIso, lastToolAt: nowIso };
  return { sessionId: sid, firstToolAt: s.firstToolAt, lastToolAt: nowIso };
}

// PARITY ONLY (s1201): the corpus row's window fixture reaches the guard through ctx.caseState.fixture (parity.js portableCase
// keeps state deep). Build the same stall.json, transcript and pace the selftest builds, then run the UNCHANGED live check()
// on a parity copy of ctx. The copy has parity:false, so the recursion stops at the live path.
function checkParity(ctx) {
  wkLap('stall-guard: checkParity');
  const fx = ctx.caseState.fixture;
  const input = ctx.input || {};
  const lastModel = String(ctx.caseState.lastModel || '');
  const sid = String(ctx.sid || input.session_id || '');
  const nowMs = Date.now();
  const ago = (secAgo) => new Date(nowMs - Number(secAgo) * 1000).toISOString();
  const mem = {};
  if (fx.windowAgo !== undefined && fx.windowAgo !== null) {
    mem['stall.json'] = { sessionId: sid, firstToolAt: ago(fx.windowAgo), lastToolAt: ago(fx.lastAgo || 0) };
  }
  const LINE = {
    user: (s) => JSON.stringify({ type: 'user', message: { role: 'user', content: 'hi' }, timestamp: ago(s) }),
    assistant: (s) => JSON.stringify({ type: 'assistant', message: { role: 'assistant', content: [{ type: 'text', text: 'working' }] }, timestamp: ago(s) }),
    agent: (s) => JSON.stringify({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Agent', input: {} }] }, timestamp: ago(s) }),
    queue: (s) => JSON.stringify({ type: 'queue-operation', operation: 'enqueue', timestamp: ago(s) }),
  };
  const body = (fx.lines || []).map((ln) => (LINE[ln.kind] ? LINE[ln.kind](ln.ago) : null)).filter(Boolean).join('\n') + '\n';
  const dir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'stall-guard-parity-'));
  const tp = path.join(dir, 'transcript.jsonl');
  const pctx = {
    ...ctx,
    parity: false,
    toolName: ctx.toolName || String(input.tool_name || ''),
    command: ctx.command || String((input.tool_input || {}).command || ''),
    model: lastModel,
    isSubagent: ctx.isSubagent === true || input.subagent === true,
    ledger: () => ({
      readJson(name, dflt = null) { return Object.prototype.hasOwnProperty.call(mem, name) ? mem[name] : dflt; },
      write(name, data) { mem[name] = data; return true; },
    }),
    input: { ...input, model: lastModel, transcript_path: tp },
  };
  try {
    fs.writeFileSync(tp, body);
    return check(pctx);
  } finally {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (_) { /* fail-open: temp cleanup only */ }
  }
}

// s1201 PORT of tools/wkharness-guards-infra/Step-WkStallExemptClock.ps1 (spokesman 1114 clock rule).
// Mirrors: Get-WkStallClockStep (ps1 lines 8-24) and the file wrapper Step-WkStallExemptClock (ps1 lines 26-36).
// Gate: only exempt calls and Agent reach the clock (seam ps1:174). Fail-open: any throw writes nothing.
function stepExemptClock(ledger, ctx, exempt) {
  wkLap('stall-guard: stepExemptClock');
  try {
    const toolName = String(ctx.toolName || '');
    const isDelegation = toolName === 'Agent';                                   // ps1:32 IsDelegation = ($Tool -eq 'Agent')
    if (!exempt && !isDelegation) return;                                        // ps1:174 seam gate: ($_ewStallExempt -or $toolName -eq 'Agent')
    const sid = String(ctx.sid || (ctx.input || {}).session_id || '');
    const nowMs = Date.now();                                                    // ps1:32 [DateTimeOffset]::UtcNow
    const state = ledger.readJson('stall.json', null);                           // ps1:31 Get-Content; a missing file reads as $null
    if (isDelegation) { ledger.write('stall.json', {}); return; }                // ps1:10 return $null + ps1:33 Remove-Item; {} reads as no window (loadWindow resets it)
    const matching = !!(state && state.sessionId === sid && state.lastToolAt);   // ps1:12 the match that gates the stale test
    const lastMs = matching ? Date.parse(state.lastToolAt) : NaN;                // ps1:13 [DateTimeOffset]::Parse($State.lastToolAt)
    if (!matching || (nowMs - lastMs) / 1000 > WINDOW_IDLE_SEC) {                // ps1:11-17 stale: a fresh window at now (300 s = WINDOW_IDLE_SEC, ps1:13)
      const nowIso = new Date(nowMs).toISOString();
      ledger.write('stall.json', { sessionId: sid, firstToolAt: nowIso, lastToolAt: nowIso }); // ps1:16
      return;
    }
    if (!Number.isFinite(lastMs)) throw new Error('unparseable lastToolAt');    // ps1:13 Parse throws; the wrapper swallows it (ps1:35)
    let firstMs = Date.parse(state.firstToolAt);                                 // ps1:18 $first = Parse($State.firstToolAt)
    if (exempt) firstMs += nowMs - lastMs;                                       // ps1:19-22 the exempt gap is excluded: firstToolAt moves forward by it
    const firstIso = new Date(firstMs).toISOString();                            // throws on NaN (missing firstToolAt), as ps1:18 Parse does
    ledger.write('stall.json', { sessionId: sid, firstToolAt: firstIso, lastToolAt: new Date(nowMs).toISOString() }); // ps1:23
  } catch (_) {
    /* fail-open: no write; check() still returns the old exemption verdict */
  }
}

function check(ctx) {
  wkLap('stall-guard: check');
  if (ctx.parity && ctx.caseState && ctx.caseState.fixture) return checkParity(ctx);
  try {
    const exempt = isStallExempt(ctx);
    // s1201 port of ps1 infra:172-174: the one clock call, before the exemption return. Gate and fail-open live in stepExemptClock.
    stepExemptClock(ctx.ledger(String(ctx.sid || (ctx.input || {}).session_id || '')), ctx, exempt);
    if (exempt) return { verdict: 'allow' };

    const input = ctx.input || {};
    const sid = String(ctx.sid || input.session_id || '');
    const nowMs = Date.now();
    const ledger = ctx.ledger(sid);
    const state = loadWindow(ledger, sid, nowMs);
    ledger.write('stall.json', state);

    const sinceMs = Date.parse(state.firstToolAt);
    const elapsedSec = (nowMs - sinceMs) / 1000;
    const tier = tierOf(input.model || ctx.model);
    const allowSec = allowanceSec(tier);
    if (!(elapsedSec > allowSec)) return { verdict: 'allow' };

    // Final decision: lazy resets, then the block (ps1 infra:220-243).
    const lines = readTailLines(input.transcript_path || input.transcriptPath);
    if (userTurnAfter(lines, sinceMs) || queueActivityAfter(lines, sinceMs)) {
      ledger.write('stall.json', {});
      return { verdict: 'allow' };
    }
    if (delegationWithin(lines, nowMs)) {
      ledger.write('stall.json', {});
      return { verdict: 'allow' };
    }
    return { verdict: 'deny', text: denyText(tier) };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: 'stall-guard', event: 'pre', tag: 'stall-guard', order: 50,
  check,
  _internals: { allowanceSec, tierOf, readTailLines, userTurnAfter, queueActivityAfter, delegationWithin, denyText, loadWindow, isExemptShell, isStallExempt },
};
