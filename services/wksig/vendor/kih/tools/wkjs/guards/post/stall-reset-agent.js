'use strict';
// PROTO (not wired) - JS twin of the B1 duty in tools/wkharness-claude-post.ps1 lines 726-734 ("Stall-guard reset on
// completion"). Event: post. On a completed Agent call, or on a Bash/PowerShell call whose command starts with
// Agent.cmd / Agent.ps1, codex, ./wk-gg-main or wkcodex, it deletes the stall-guard ledger file claude_stall_guard.json
// in $env:TEMP (ps-shim tempDir: ctx.tempDir, else TEMP, else TMP, else os.tmpdir(); wkharness-run.sh points TEMP at
// <repo>/.tmp on posix seats). The command comes from Get-wkharnessCommandText (ps-shim commandText: the tool_input /
// input / arguments object, then the top-level payload), and the tool names compare without case, as -eq and -in do.
// The ps1 block reads NO success field (no tool_response, no is_error), so this twin reads none either: a completion
// deletes the file whatever its result. Missing file is a silent no-op, as Remove-Item -ErrorAction SilentlyContinue is.
// Fail-open: any throw returns allow with no notice.

const fs = require('fs');
const path = require('path');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'stall-reset-agent';
const SHELL_TOOLS = ['Bash', 'PowerShell'];
// ps1 line 730: (?i)^\s*(?:Agent\.(?:cmd|ps1)|codex\b|\.\/wk-gg-main\b|wkcodex\b) against the command text
const RESET_CMD_RX = /^\s*(?:Agent\.(?:cmd|ps1)|codex\b|\.\/wk-gg-main\b|wkcodex\b)/i;
const STALL_FILE = 'claude_stall_guard.json'; // ps1 line 732: "$env:TEMP\claude_stall_guard.json"

// The stall-guard ledger path. ctx.tempDir is the test seam; otherwise the OS temp folder.
function stallFileOf(ctx) {
  wkLap('stall-reset-agent: stallFileOf');
  return path.join(ps.tempDir(ctx), STALL_FILE);
}

// ps1 lines 727-731: tool_name -eq 'Agent', or a shell tool whose command matches the reset pattern.
function isCompletion(ctx) {
  wkLap('stall-reset-agent: isCompletion');
  const payload = ps.payloadOf(ctx);
  const tool = String(payload.tool_name || ctx.toolName || '');
  if (ps.toolIs(tool, ['Agent'])) return true;
  if (!ps.toolIs(tool, SHELL_TOOLS)) return false;
  return RESET_CMD_RX.test(ps.commandText(payload));
}

// ps1 lines 732-733: if the file exists, remove it (force, silent). No notice is printed by the ps1, so none here.
function check(ctx) {
  wkLap('stall-reset-agent: check');
  try {
    if (!ctx || !isCompletion(ctx)) return { verdict: 'allow' };
    const file = stallFileOf(ctx);
    if (fs.existsSync(file)) fs.rmSync(file, { force: true });
    return { verdict: 'allow' };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 61,
  check,
  _internals: { isCompletion, stallFileOf, RESET_CMD_RX, STALL_FILE },
};
