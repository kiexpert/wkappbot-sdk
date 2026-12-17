'use strict';
// PROTO (not wired) - JS twin of the B13 duty in tools/wkharness-claude-post.ps1 lines 668-688 ("Agent completion nudge").
// Event: post. On a completed foreground Agent call (tool_name Agent, run_in_background not set) it:
//   1. reads the Haiku start ledger claude_haiku_agent_start.json in the temp folder (ps1 line 671). When its ts is more
//      than 5 minutes old it returns the haiku-agent-guard WARNING line (ps1 lines 674-677), then deletes the ledger
//      (ps1 line 679). A ledger that cannot be read is left in place and gives no warning (the ps1 try does the same).
//   2. returns the agent-done notice (ps1 line 683) and, when wkharness_SELFTEST is not '1', the jisikhwa notice
//      (ps1 line 685) and the jisikhwa additionalContext string (ps1 line 686).
// The ps1 writes its notices to stderr in this order: blank line, WARNING (if any), blank line, agent-done, jisikhwa.
// This twin joins them with newlines into `text`, and returns the additionalContext in `context`.
// Parity 1214 (ps-shim): tool_name compares without case (-eq); run_in_background is read as Get-wkharnessInputValue reads
// it (tool_input, else input, else arguments, then the top-level payload) and tested with PowerShell truth; the ledger is
// in $env:TEMP (TEMP, then TMP, then os.tmpdir()); [math]::Round(x,1) rounds a midpoint to even (ps-shim round1).
// Left as is: the ps1 reads the ts with [datetime] after ConvertFrom-Json, and pwsh 7 turns an ISO string into a DateTime
// whose Kind the subtraction ignores, so a "Z" ts can be off by the local UTC offset there; this twin uses Date.parse,
// which honours the offset. No file in the repo writes claude_haiku_agent_start.json, so the warning never fires today.
// ctx.tempDir overrides the temp folder for tests. Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'agent-done';
const START_FILE = 'claude_haiku_agent_start.json'; // ps1 line 671: "$env:TEMP\claude_haiku_agent_start.json"
const HAIKU_LIMIT_MIN = 5; // ps1 line 675: $haikuElapsed -gt 5
// ps1 line 683, byte for byte
const AGENT_DONE_TEXT = '[agent-done] Agent completed -- update a relevant skill before next delegation.';
// ps1 line 685, byte for byte
const JISIKHWA_STDERR = '[jisikhwa-reflex] delegation launched -- after it returns, knowledge-ify the PROCESS + any failures (prevents recurrence + token waste): wkappbot skill read knowledge-ification-procedure-jisikhwa';
// ps1 line 686, byte for byte (additionalContext)
const JISIKHWA_CONTEXT = `[jisikhwa-reflex] Nice -- you sent off a task. Do NOT just sit and wait for it. While it runs, do these now: 1) Write one line PREFIXED WITH PREDICT: -- what result you EXPECT, and name the single most-likely failure mode (so it can be calibrated vs the actual result). 2) Start the NEXT useful task in parallel -- prefer a cheaper helper (wkgemini, wkgpt, or wkcodex) to save Claude budget. 3) When the task returns, CHECK its work yourself (open the files, run it) -- do NOT just trust its report -- then compare to what you expected and save the lesson. Friendly but serious: sitting idle is the ONE thing you may not do. Stuck? wkappbot skill read predicted-vs-actual-commando-calibration-ledger`;

// The start-ledger path. ctx.tempDir is the test seam; otherwise the OS temp folder.
function startFileOf(ctx) {
  wkLap('agent-done: startFileOf');
  return path.join(ps.tempDir(ctx), START_FILE);
}

// ps1 line 669: tool_name -eq 'Agent' and run_in_background not set (truthiness, as the ps1 test is).
function isAgentCompletion(ctx) {
  wkLap('agent-done: isAgentCompletion');
  const payload = ps.payloadOf(ctx);
  if (!ps.toolIs(payload.tool_name || ctx.toolName, ['Agent'])) return false;
  return !ps.psTruthy(ps.inputValue(payload, 'run_in_background'));
}

// ps1 lines 673-679 as one function, with the same rounding and the same failure behaviour.
// Returns the warning lines (empty when the run took 5 minutes or less). A missing ledger returns [] silently.
// A ledger that throws while being read propagates, so the caller skips the warning and leaves the file in place.
function haikuLedgerCheck(file) {
  wkLap('agent-done: haikuLedgerCheck');
  if (!fs.existsSync(file)) return [];
  const start = JSON.parse(ps.stripBom(fs.readFileSync(file, 'utf8'))); // Get-Content -Raw drops a BOM
  const startMs = Date.parse(start.ts);
  if (Number.isNaN(startMs)) throw new Error('unparseable ts');
  const lines = [];
  const elapsedMin = (Date.now() - startMs) / 60000;
  if (elapsedMin > HAIKU_LIMIT_MIN) {
    lines.push('', '[haiku-agent-guard] WARNING: Haiku agent ran ' + roundOne(elapsedMin) + ' min (>' + HAIKU_LIMIT_MIN + ').');
  }
  try { fs.rmSync(file, { force: true }); } catch (_) { /* ps1 Remove-Item -ErrorAction SilentlyContinue */ }
  return lines;
}

// Rounds to one decimal place, as [math]::Round(x, 1) does for the warning text.
function roundOne(x) {
  wkLap('agent-done: roundOne');
  return ps.round1(x);
}

// ps1 line 684 and 709-710 test the same env var; the jisikhwa lines are skipped under the selftest.
function selftestOn(ctx) {
  wkLap('agent-done: selftestOn');
  return ps.selfTestOn(ctx);
}

// ps1 lines 668-688 as one function. text is the stderr notice block; context is the jisikhwa additionalContext.
function check(ctx) {
  wkLap('agent-done: check');
  try {
    if (!ctx || !isAgentCompletion(ctx)) return { verdict: 'allow' };
    const lines = [];
    try {
      lines.push(...haikuLedgerCheck(startFileOf(ctx)));
    } catch (_) { /* ps1 try: an unreadable ledger skips the warning and the delete */ }
    lines.push('', AGENT_DONE_TEXT);
    const out = { verdict: 'allow' };
    if (!selftestOn(ctx)) {
      lines.push(JISIKHWA_STDERR);
      out.context = JISIKHWA_CONTEXT;
    }
    out.text = lines.join('\n');
    return out;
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
  _internals: { isAgentCompletion, startFileOf, haikuLedgerCheck, roundOne, selftestOn, AGENT_DONE_TEXT, JISIKHWA_STDERR, JISIKHWA_CONTEXT, START_FILE, HAIKU_LIMIT_MIN },
};
