'use strict';
// PROTO port (port6) of the agent-skill-update-guard block in tools/wkharness-guards-agent.ps1 lines 153-157.
// Refuses an Agent dispatch while the session carries the needs-skill-update flag: an Edit/Write/wkedit happened and
// no skill was recorded since. The ps1 keeps the flag in $env:TEMP ("needs_skill_update_<sid>.flag", written by
// wkharness-agy-post.ps1:828). This port reads the same flag from the per-session ledger; the writer is NOT ported
// yet, so until it writes into the ledger this guard can only allow.

let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (e1) {
  try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'contract'))); } catch (e2) {
    try { ({ wkLap } = require(require('path').join(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); } catch (e3) {
      wkLap = function noopLap() {};
    }
  }
}

const FLAG = 'needs_skill_update.flag';
const core = require('../../core/harness-core.js');

function flagRaised(ctx) {
  wkLap('agent-skill-update-guard: flagRaised');
  // null default: an existing but empty flag file still counts as raised.
  return ctx.ledger().read(FLAG, null) !== null;
}

// The judgement is the pure core's (tools/wkjs/core/harness-core.js agentSkillUpdateVerdict); this host reads the flag from the ledger,
// and only for an Agent dispatch, as the ps1 did (line 153).
function check(ctx) {
  wkLap('agent-skill-update-guard: check');
  const flag = ctx.toolName === 'Agent' ? flagRaised(ctx) : false;
  const v = core.agentSkillUpdateVerdict({ tool: ctx.toolName, facts: { needsSkillUpdate: flag } });
  return v.verdict === 'block' ? { verdict: 'deny', text: v.text } : { verdict: 'allow' };
}

module.exports = {
  name: 'agent-skill-update-guard',
  event: 'pre',
  tag: 'agent-skill-update-guard',
  order: 5,
  check,
};
