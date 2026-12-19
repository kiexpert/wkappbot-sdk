'use strict';
// skill-guard.js -- JS port of tools/wkharness-guards-write.ps1 lines 53-66 (SKILL-GUARD).
// Refuses a direct edit of a .skill.json file or a .claude|.codex|.agents/skills/<id>/SKILL.md file from any seat.
// Refusal text is copied byte for byte from ps1 line 64. The ps1 rule has no subagent or user-install exemption,
// so none is added here.
const path = require('path');
let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (_) {
  ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
}

// The judgement is the pure core's (tools/wkjs/core/harness-core.js skillGuardVerdict); this host only resolves the tool name and the file path.
const core = require('../../core/harness-core.js');
const TOOLS = core.skillGuardTools;
const REFUSAL = core.skillGuardMessage;

function isSkillTarget(filePath) {
  wkLap('skill-guard: isSkillTarget');
  return core.isSkillTarget(filePath);
}

module.exports = {
  name: 'skill-guard',
  event: 'pre',
  tag: 'skill-guard',
  order: 30,
  check(ctx) {
    wkLap('skill-guard: check');
    try {
      const v = core.skillGuardVerdict({ tool: String((ctx && ctx.toolName) || ''), filePath: String((ctx && ctx.filePath) || '') });
      return v.verdict === 'block' ? { verdict: 'deny', text: v.text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  isSkillTarget,
  REFUSAL,
  TOOLS,
};
