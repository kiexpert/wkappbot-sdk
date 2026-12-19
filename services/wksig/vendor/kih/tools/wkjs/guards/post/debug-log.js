'use strict';
// PROTO (not wired) - JS twin of the B4 duty in tools/wkharness-claude-post.ps1 line 76 (the post debug log line).
// Event: post. Appends ONE line to <temp>/wkharness_post_debug.log in the form the ps1 writes:
//   HH:mm:ss tool=<tool_name> file=<tool_input.file_path>
// ps1 line 76: Add-Content -Path (Join-Path $env:TEMP 'wkharness_post_debug.log') -Value "..." -EA SilentlyContinue, in a try.
// The ps1 has no gate, so the line is written on every call and the twin is not idempotent by design: each call adds a line.
// A missing temp folder is skipped, as the ps1 skips it: Add-Content does not create the folder, and its error is silent.
// ctx.tempDir is the test seam (ps1: $env:TEMP). ctx.toolName stands for $j.tool_name, ctx.filePath for $j.tool_input.file_path.
// ctx.now is an optional Date (default: the clock). The ps1 prints local time, and so does this twin.
// Parity 1214: the folder is $env:TEMP (ps-shim tempDir: TEMP, then TMP, then os.tmpdir()), the line ends in
// [Environment]::NewLine (CRLF on Windows), and with the hub payload at hand the fields are $j.tool_name and
// $j.tool_input.file_path exactly (no notebook_path or path alias, which ctx.filePath would add).
// A missing field prints as empty text, as PowerShell's $null does.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'debug-log';
const LOG_FILE = 'wkharness_post_debug.log'; // ps1 line 76

// ps1 line 76 time field: Get-Date -Format 'HH:mm:ss' (local time, two digits each).
function hhmmss(d) {
  wkLap('debug-log: hhmmss');
  const p = (n) => String(n).padStart(2, '0');
  return p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
}

// ps1 line 76 as one line: "HH:mm:ss tool=<tool_name> file=<file_path>" plus a newline.
function lineOf(ctx, now) {
  wkLap('debug-log: lineOf');
  const j = ctx.input && typeof ctx.input === 'object' ? ctx.input : null;
  const toolV = j ? j.tool_name : ctx.toolName;
  const fileV = j ? (j.tool_input && typeof j.tool_input === 'object' ? j.tool_input.file_path : undefined) : ctx.filePath;
  return hhmmss(now) + ' tool=' + ps.psString(toolV) + ' file=' + ps.psString(fileV) + ps.eolOf(ctx);
}

// ps1 line 76 as one function. Returns allow, with written true when the line was appended.
function check(ctx) {
  wkLap('debug-log: check');
  try {
    if (!ctx) return { verdict: 'allow', written: false };
    const dir = ps.tempDir(ctx);
    if (!fs.existsSync(dir)) return { verdict: 'allow', written: false }; // ps1: a missing folder is skipped, not created
    const now = ctx.now instanceof Date ? ctx.now : new Date();
    fs.appendFileSync(path.join(dir, LOG_FILE), lineOf(ctx, now), 'utf8');
    return { verdict: 'allow', written: true };
  } catch (_) {
    return { verdict: 'allow', written: false };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { hhmmss, lineOf, LOG_FILE },
};
