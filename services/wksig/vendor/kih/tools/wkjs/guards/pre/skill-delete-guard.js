'use strict';
// skill-delete-guard.js -- JS port of the two ps1 skill-delete guards, both enforced here:
//   (1) tools/wkharness-claude-main-earlybudget.ps1 lines 1145-1158 (the live emitter, PARITY row skill-delete-guard):
//       tool gate Bash|PowerShell|run_shell_command, then two command-position regexes (lines 1154 and 1155).
//   (2) tools/wkharness-guards-shell-cluster-2.ps1 lines 8-12 (the older double-separator form, no tool gate).
// A command is refused when EITHER matches; (1) prints its own refusal text, (2) keeps the original short text.
// Harsh-test finding 2026-11-30 (kih seat 1130b): the first port carried only (2), so a single-separator delete, a bare
// skill delete, a path-prefixed binary and every rm of a .skill.json were allowed on a seat with no pwsh hub.
// Fail-open: any exception allows, per the guard contract.
let wkLap = function () {};
try { wkLap = require('../../contract').wkLap; } catch (_) {
  try { wkLap = require(require('path').join(__dirname, '..', '..', 'contract')).wkLap; } catch (_2) { /* keep noop */ }
}

// The judgement is the pure core's (tools/wkjs/core/harness-core.js skillDeleteVerdict): the tool gate, the command-position regexes and the
// refusal texts live there; this host resolves the tool name and keeps the cluster-2 stderr text.
const core = require('../../core/harness-core.js');
const MSG_EARLY = core.skillDeleteMessages.early;
const MSG_STDERR =
  '[skill-delete-guard] Skill delete is forbidden; use archive instead. -> wkappbot skill read harness-skill-delete-guard'; // cluster-2 ps1 line 10
const MSG_BLOCK = core.skillDeleteMessages.old;

function toolOf(ctx) {
  wkLap('skill-delete-guard: toolOf');
  return String((ctx && (ctx.toolName || (ctx.input && ctx.input.tool_name))) || '');
}

function skillDeleteRefusal(ctx) {
  wkLap('skill-delete-guard: skillDeleteRefusal');
  const v = core.skillDeleteVerdict({ tool: toolOf(ctx), command: String((ctx && ctx.command) || '') });
  return v.verdict === 'block' ? v.text : '';
}

module.exports = {
  name: 'skill-delete-guard',
  event: 'pre',
  tag: 'skill-delete-guard',
  order: 6,
  check(ctx) {
    wkLap('skill-delete-guard: check');
    try {
      const text = skillDeleteRefusal(ctx);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  skillDeleteRefusal,
  MSG_STDERR,
  MSG_BLOCK,
  MSG_EARLY,
};
