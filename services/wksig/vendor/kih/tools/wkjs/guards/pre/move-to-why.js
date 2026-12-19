'use strict';
// tools/wkjs/guards/pre/move-to-why.js -- refuses `wkappbot skill edit ID ... --move-to DEST` unless the same command carries
// --why with six or more distinct words naming why the step belongs in DEST (owner 2026-11-28: a gate-driven intelligence must not
// empty a core by moving its steps out with no reason recorded). Spec: harness-tier-score-guard-howto step 37.
// FAIL-OPEN on every path: any error or any other command allows. Shape copied from guards/pre/skill-bytecap.js.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'move-to-why';
const core = require('../../core/harness-core.js');

function distinctWords(text) {
  wkLap('move-to-why: distinctWords');
  return core.distinctWords(text);
}

// The refusal text, or '' to allow. The judgement is the pure core's (tools/wkjs/core/harness-core.js moveToWhyVerdict).
function decide(command) {
  wkLap('move-to-why: decide');
  const v = core.moveToWhyVerdict({ command });
  return v.verdict === 'block' ? v.text : '';
}

module.exports = {
  name: TAG,
  event: 'pre',
  tag: TAG,
  order: 34.5,
  check(ctx) {
    wkLap('move-to-why: check');
    try {
      if (!ctx || !/^(Bash|PowerShell)$/i.test(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const command = String((ctx.toolInput && ctx.toolInput.command) || ctx.command || '');
      const text = decide(command);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  decide, distinctWords,
};
