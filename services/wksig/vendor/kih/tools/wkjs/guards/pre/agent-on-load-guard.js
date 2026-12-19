'use strict';
// PROTO port (port6) of the agent-on-load reflex nudge in tools/wkharness-guards-agent.ps1 lines 199-204.
// For an Agent dispatch whose prompt never names `skill read agent-on-load`, the ps1 writes a warning to stderr and
// does NOT block. This port returns verdict "context" (the warning reaches the model as additionalContext), which is
// the closest non-blocking verdict in tools/wkjs/contract.js. A behaviour difference to decide on: stderr vs context.
// Exempt when WKHARNESS_SELFTEST is exactly "1" (ps1 line 202).
// NOT PORTED here: the [spec-todo] Block at ps1 lines 212-225 (a real deny, served by wkharness-guards-spec-todo.ps1).

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); } catch (e3) {
      wkLap = function noopLap() {};
    }
  }
}

const RE_ON_LOAD = /skill\s+read\s+agent-on-load/i;       // ps1 line 202: -notmatch '(?i)skill\s+read\s+agent-on-load'
const WARN_TEXT = '[agent-on-load] Subagent has no house rules; add agent-on-load to brief. Add: wkappbot skill read agent-on-load. -> wkappbot skill read agent-on-load'; // ps1 line 203

function promptOf(ctx) {
  wkLap('agent-on-load: promptOf');
  const p = ctx.toolInput && ctx.toolInput.prompt;
  return p ? String(p) : '';
}

function briefLacksOnLoad(prompt) {
  wkLap('agent-on-load: briefLacksOnLoad');
  return prompt !== '' && !RE_ON_LOAD.test(prompt);
}

function selfTestExempt() {
  wkLap('agent-on-load: selfTestExempt');
  return process.env.WKHARNESS_SELFTEST === '1';         // ps1 line 202: -ne '1'
}

function check(ctx) {
  wkLap('agent-on-load: check');
  if (ctx.toolName !== 'Agent') return { verdict: 'allow' };   // ps1 line 153 block
  if (selfTestExempt()) return { verdict: 'allow' };
  if (briefLacksOnLoad(promptOf(ctx))) return { verdict: 'context', text: WARN_TEXT };
  return { verdict: 'allow' };
}

module.exports = {
  name: 'agent-on-load',
  event: 'pre',
  tag: 'agent-on-load',
  order: 6,
  check,
};
