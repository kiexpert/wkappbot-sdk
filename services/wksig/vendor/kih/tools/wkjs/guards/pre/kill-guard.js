'use strict';
// kill-guard.js -- JS port of tools/wkharness-guards-shell-cluster-3.ps1 lines 3-16 (KILL-GUARD, PowerShell tool only).
// Source rule (ps1 line 6):  $wkPat = '(?i)(wkappbot-core|wkchat|wkappbot|wka11y)'
// Source trigger (ps1 line 7): $cmd matches (Stop-Process|Kill-Process)
// Source PID rule (ps1 lines 9-12): Stop/Kill-Process ... -Id <pids>; each pid resolved to its process name
//   (Get-Process); a protected name is refused.
// Source PID+name rule (ps1 line 13): wkPat in cmd AND (Stop|Kill)-Process ... -Id -> refused.
// Refusal texts are the ps1 texts verbatim (lines 8, 11, 13).
// The ps1 gates only the PowerShell tool; every other tool is allowed.
// Process-name lookup: the ps1 calls Get-Process; here ctx.processName(pid) supplies the name. When no resolver is
// given or it returns nothing, the PID rule allows (fail-open, the contract rule for guards).
let wkLap = function () {};
try { wkLap = require('../../contract').wkLap; } catch (_) {
  try { wkLap = require(require('path').join(__dirname, '..', '..', 'contract')).wkLap; } catch (_2) { /* keep noop */ }
}

const core = require('../../core/harness-core.js');

// The judgement is the pure core's (tools/wkjs/core/harness-core.js killGuardVerdict); this host only resolves PID names.
// The third refusal (PID-acquire+kill) could never fire: a protected name in the command already returns the first one.
function killRefusal(ctx) {
  wkLap('kill-guard: killRefusal');
  const tool = String((ctx && ctx.toolName) || '');
  const cmd = String((ctx && ctx.command) || '');
  const names = {};
  if (ctx && typeof ctx.processName === 'function') {
    for (const p of core.killPidsOf(tool, cmd)) {
      let name = null;
      try { name = ctx.processName(p); } catch (_) { name = null; }   // lookup failure = not protected
      if (name) names[String(p)] = String(name);
    }
  }
  const v = core.killGuardVerdict({ tool, command: cmd, facts: { processNames: names } });
  return v.verdict === 'block' ? v.text : '';
}

module.exports = {
  name: 'kill-guard',
  event: 'pre',
  tag: 'kill-guard',
  order: 5,
  check(ctx) {
    wkLap('kill-guard: check');
    try {
      const text = killRefusal(ctx);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  killRefusal,
};
