'use strict';
// PROTO (not wired) - JS twin of the B29 duty in tools/wkharness-claude-post.ps1 lines 997-1017 ("background task
// pending mark"). Event: post. For any call with run_in_background set (the ps1 block sits at the top level of the
// hook, after the exits at lines 60 and 998 only, so an Agent or any other tool counts, not only Bash/PowerShell),
// whose tool_response.output contains "Output is being written to: <path>.output", it appends
// {outputFile, cmd, completedAt} to the ledger claude_bg_pending.json in $env:TEMP (ps-shim tempDir; ctx.tempDir
// overrides it for tests). The pre gate bg-task (tools/wkjs/guards/pre/agent-evidence.js bgCheck) reads that ledger.
// Parity 1214 (ps-shim): run_in_background is read as Get-wkharnessInputValue reads it, with PowerShell truth; cmd is
// Get-wkharnessCommandText (ps1 line 836), so a background Agent records its prompt; Set-Content ends the file with
// [Environment]::NewLine, and the JSON line breaks follow it too (assumed: pwsh 7 ConvertTo-Json writes NewLine).
// Left as is: Windows PowerShell 5.1 (the fallback when pwsh is missing) indents ConvertTo-Json differently and wraps
// a read array once more; this twin follows pwsh 7, which wkharness-run.sh tries first.
// Fail-open: any throw returns allow with no notice.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'bg-pending-post';
// ps1 line 1002: [regex]::Match($output, 'Output is being written to:\s*(.+\.output)') -- .NET regex, case-sensitive
const OUT_RX = /Output is being written to:\s*(.+\.output)/;
const BG_FILE = 'claude_bg_pending.json'; // ps1 line 1007: "$env:TEMP\claude_bg_pending.json"
const CMD_MAX = 80; // ps1 line 1012: $cmd.Substring(0, [math]::Min(80, $cmd.Length))

// The ledger folder. ctx.tempDir is the test seam; otherwise the OS temp folder.
function ledgerDir(ctx) {
  wkLap('bg-pending-post: ledgerDir');
  return ps.tempDir(ctx);
}

// ps1 line 997-998: $isBg = $j -and (Get-wkharnessInputValue run_in_background), with PowerShell truth.
function isBackground(ctx) {
  wkLap('bg-pending-post: isBackground');
  return ps.psTruthy(ps.inputValue(ps.payloadOf(ctx), 'run_in_background'));
}

// ps1 line 1000: [string]$j.tool_response.output when tool_response and its output are truthy, else ''.
function outputOf(ctx) {
  wkLap('bg-pending-post: outputOf');
  const r = ps.payloadOf(ctx).tool_response;
  if (!ps.psTruthy(r) || typeof r !== 'object') return '';
  const k = ps.propKey(r, 'output');
  return k !== undefined && ps.psTruthy(r[k]) ? ps.psString(r[k]) : '';
}

// ps1 lines 1002-1003: the output file path from the tool output text, trimmed; null when absent.
function outputFileOf(output) {
  wkLap('bg-pending-post: outputFileOf');
  const m = OUT_RX.exec(String(output || ''));
  return m ? m[1].trim() : null;
}

// ps1 lines 1008-1009: @(Get-Content -Raw | ConvertFrom-Json) inside try {}; any failure leaves the list empty.
// A single parsed object is wrapped, as PowerShell's @() wraps it.
function readPending(file) {
  wkLap('bg-pending-post: readPending');
  try {
    if (!fs.existsSync(file)) return [];
    const parsed = JSON.parse(ps.stripBom(fs.readFileSync(file, 'utf8'))); // Get-Content -Raw drops a BOM
    if (Array.isArray(parsed)) return parsed;
    return parsed && typeof parsed === 'object' ? [parsed] : [];
  } catch (_) {
    return [];
  }
}

// ps1 lines 1010-1014: the mark {outputFile, cmd (<=80 chars), completedAt (UTC ISO)}.
function markOf(ctx, outFile) {
  wkLap('bg-pending-post: markOf');
  const cmd = ps.commandText(ps.payloadOf(ctx)); // ps1 line 836
  return {
    outputFile: outFile,
    cmd: cmd.slice(0, CMD_MAX),
    completedAt: ps.utcRoundTrip(new Date()), // [DateTimeOffset]::UtcNow.ToString('o')
  };
}

// ps1 lines 997-1017 as one function: a background shell call whose output names an output file appends one mark.
function check(ctx) {
  wkLap('bg-pending-post: check');
  try {
    if (!ctx || !isBackground(ctx)) return { verdict: 'allow' };
    const outFile = outputFileOf(outputOf(ctx));
    if (!outFile) return { verdict: 'allow' };
    const file = path.join(ledgerDir(ctx), BG_FILE);
    const pending = readPending(file);
    // ps1 line 1015: (@($pending) + $mark) | ConvertTo-Json | Set-Content -- merged list, whole file replaced.
    const merged = [...pending, markOf(ctx, outFile)];
    // PowerShell pipes the list into ConvertTo-Json, which unrolls it: one mark is written as a bare object, two or more as an array.
    const eol = ps.eolOf(ctx);
    const json = JSON.stringify(merged.length === 1 ? merged[0] : merged, null, 2).replace(/\n/g, eol);
    fs.writeFileSync(file, json + eol, 'utf8'); // Set-Content appends [Environment]::NewLine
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
  _internals: { isBackground, outputOf, outputFileOf, readPending, markOf, ledgerDir, OUT_RX, BG_FILE, CMD_MAX },
};
