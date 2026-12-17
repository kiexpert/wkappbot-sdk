'use strict';
// PROTO (not wired) - JS twin of the B17 duty in tools/wkharness-claude-post.ps1 lines 736-752 ("direct-exec duration").
// Event: post. For a Bash, PowerShell, Edit, Write, Update or shell_command call (ps1 line 739), when the start ledger
// claude_busyfleet_direct_start.json exists in the temp folder with a ts (ps1 lines 738-741), it:
//   1. computes the seconds elapsed since ts (ps1 line 742),
//   2. writes one record {sessionId, tool, durSec, ts} to claude_busyfleet_last_direct.json (ps1 lines 743-748),
//   3. deletes the start ledger (ps1 line 749).
// The ps1 prints no notice, so this twin returns no text. ctx.tempDir overrides the temp folder for tests.
// Parity 1214 (ps-shim): the folder is $env:TEMP; tool_name compares without case (-in) and is written as the payload
// has it; durSec rounds a midpoint to even ([math]::Round); ts is UtcNow.ToString('o') (seven fraction digits, +00:00);
// Set-Content ends the record with [Environment]::NewLine; a start ledger with a byte-order mark (Windows PowerShell 5.1
// Set-Content -Encoding UTF8, the pre hook's writer) is read, as Get-Content -Raw reads it.
// Left as is: the record is written without a byte-order mark. A ts that does not parse throws before any write, as
// [DateTimeOffset]::Parse does.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'direct-exec';
const DIRECT_TOOLS = ['Bash', 'PowerShell', 'Edit', 'Write', 'Update', 'shell_command']; // ps1 line 739
const START_FILE = 'claude_busyfleet_direct_start.json'; // ps1 line 738
const LAST_FILE = 'claude_busyfleet_last_direct.json'; // ps1 line 748

// The ledger folder. ctx.tempDir is the test seam; otherwise the OS temp folder.
function dirOf(ctx) {
  wkLap('direct-exec: dirOf');
  return ps.tempDir(ctx);
}

// ps1 line 739: $j.tool_name -in the direct list.
function isDirectTool(ctx) {
  wkLap('direct-exec: isDirectTool');
  return ps.toolIs(toolOf(ctx), DIRECT_TOOLS);
}

// [string]$j.tool_name, from the hub payload when there is one.
function toolOf(ctx) {
  wkLap('direct-exec: toolOf');
  return ps.psString(ps.payloadOf(ctx).tool_name || ctx.toolName || '');
}

// ps1 lines 741-742: seconds since the start ts. An unparseable ts throws, as [DateTimeOffset]::Parse does.
function elapsedSec(ts) {
  wkLap('direct-exec: elapsedSec');
  const startMs = Date.parse(ts);
  if (Number.isNaN(startMs)) throw new Error('unparseable start ts');
  return (Date.now() - startMs) / 1000;
}

// ps1 lines 743-748: one compressed JSON object, keys in the ps1 order. durSec is rounded to one decimal place.
function recordOf(ctx, start, secs) {
  wkLap('direct-exec: recordOf');
  return JSON.stringify({
    sessionId: start.sessionId ? String(start.sessionId) : '',
    tool: toolOf(ctx),
    durSec: ps.round1(secs),
    ts: ps.utcRoundTrip(new Date()),
  });
}

// ps1 lines 736-752 as one function. The record is written before the start ledger is deleted, as the ps1 orders them.
function check(ctx) {
  wkLap('direct-exec: check');
  try {
    if (!ctx || !isDirectTool(ctx)) return { verdict: 'allow' };
    const startFile = path.join(dirOf(ctx), START_FILE);
    if (!fs.existsSync(startFile)) return { verdict: 'allow' };
    const start = JSON.parse(ps.stripBom(fs.readFileSync(startFile, 'utf8')));
    if (!start || !start.ts) return { verdict: 'allow' };
    const secs = elapsedSec(start.ts);
    fs.writeFileSync(path.join(dirOf(ctx), LAST_FILE), recordOf(ctx, start, secs) + ps.eolOf(ctx), 'utf8');
    try { fs.rmSync(startFile, { force: true }); } catch (_) { /* ps1 Remove-Item -ErrorAction SilentlyContinue */ }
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
  _internals: { isDirectTool, elapsedSec, recordOf, DIRECT_TOOLS, START_FILE, LAST_FILE },
};
