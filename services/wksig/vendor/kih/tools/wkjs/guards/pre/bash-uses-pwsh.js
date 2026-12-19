'use strict';
// bash-uses-pwsh.js -- port of the bash-uses-pwsh-guard emitter in tools/wkharness-guards-shell-cluster-1.ps1
// (lines 112-120). Refuses a Bash tool call that invokes pwsh / powershell (`pwsh.exe`, `powershell.exe`,
// `pwsh -`, `powershell -`) after a start of command or a chain operator (; & |). WINDOWS ONLY: the remedy is the
// PowerShell tool, which exists only on Windows, so on Linux and macOS the guard allows. The ps1 gate is
// `$IsWindows -ne $false`, so an unknown platform counts as Windows. Fail-open on any error.
const path = require('path');

let wkLap = function () {};
try {
  ({ wkLap } = require('../../contract'));
} catch (_) {
  try {
    ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
  } catch (_e) {
    wkLap = function () {};
  }
}

const REFUSAL =
  '[bash-uses-pwsh-guard] Bash calling pwsh is blocked. TRY: use the PowerShell tool directly. -> wkappbot skill read wkharness-bash-uses-pwsh-guard';

// ps1: '(?i)(^|[;&|]{1,2})\s*(powershell\.exe|pwsh\.exe|powershell\s+-|pwsh\s+-)'
const PWSH_RE = /(^|[;&|]{1,2})\s*(powershell\.exe|pwsh\.exe|powershell\s+-|pwsh\s+-)/i;

function isWindowsOf(ctx) {
  wkLap('bash-uses-pwsh: isWindowsOf');
  if (ctx && typeof ctx.isWindows === 'boolean') return ctx.isWindows;
  return process.platform === 'win32';
}

function refusalFor(ctx) {
  wkLap('bash-uses-pwsh: refusalFor');
  if (!isWindowsOf(ctx)) return '';
  if (String((ctx || {}).toolName || '') !== 'Bash') return '';
  return PWSH_RE.test(String((ctx || {}).command || '')) ? REFUSAL : '';
}

module.exports = {
  name: 'bash-uses-pwsh',
  event: 'pre',
  tag: 'bash-uses-pwsh',
  order: 28.8,
  check(ctx) {
    wkLap('bash-uses-pwsh: check');
    try {
      const text = refusalFor(ctx);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  refusalFor,
  REFUSAL,
};
