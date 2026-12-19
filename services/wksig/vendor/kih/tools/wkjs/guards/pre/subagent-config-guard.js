'use strict';
// subagent-config-guard.js -- JS port of tools/wkharness-guards-write.ps1 lines 142-161 (SUBAGENT-CONFIG-EDIT-GUARD).
// A subagent may not edit CLAUDE.md or HANDOFF.md. ROOT (no agent_id) is exempt. Refusal text is copied from ps1 line 158.
// Divergence from ps1: the ps1 catch block BLOCKS when it throws (fail-closed). The tools/wkjs contract is fail-open
// (a throwing guard allows), so this port allows on a throw. ROOT must decide which direction the port keeps.
const path = require('path');
let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (_) {
  ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
}

const TOOLS = ['Edit', 'Write', 'Update', 'replace_file_content', 'write_to_file', 'multi_replace_file_content', 'apply_patch'];
const CONFIG_RX = /(^|\/)(CLAUDE|HANDOFF)\.md$/i;
const REFUSAL = '[subagent-config-guard] A subagent may not edit CLAUDE.md or HANDOFF.md -- these are ROOT-authored knowledge surfaces, the harness rules and the descent letter. If a gate blocks you, work in .tmp/ (no study-lock) or report the blocker to ROOT. -> wkappbot skill read harness-source-edit-requires-skill-lock';

function isConfigFile(filePath) {
  wkLap('subagent-config-guard: isConfigFile');
  return CONFIG_RX.test(String(filePath).replace(/\\/g, '/'));
}

module.exports = {
  name: 'subagent-config-guard',
  event: 'pre',
  tag: 'subagent-config-guard',
  order: 31,
  check(ctx) {
    wkLap('subagent-config-guard: check');
    try {
      const tool = String((ctx && ctx.toolName) || '');
      const filePath = String((ctx && ctx.filePath) || '');
      if (!TOOLS.includes(tool) || !filePath) return { verdict: 'allow' };
      // ps1: ($script:isSubagent) -or ($j.agent_id). The contract sets ctx.isSubagent from input.agent_id.
      if (ctx.isSubagent && isConfigFile(filePath)) return { verdict: 'deny', text: REFUSAL };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  isConfigFile,
  REFUSAL,
  TOOLS,
};
