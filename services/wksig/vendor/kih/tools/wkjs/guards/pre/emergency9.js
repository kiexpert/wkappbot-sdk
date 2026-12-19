'use strict';
// tools/wkjs/guards/pre/emergency9.js -- the emergency9 guard for the JavaScript harness: a port of
// tools/wkharness-guards-emergency9.ps1 (Test-WkEmergency9). The check classes live in ./emergency9/classes.js and the
// refusal texts in ./emergency9/messages.js; this file is the registered guard. A refusal is {verdict:"deny"} with the
// same text the ps1 prints, anything else is "allow". The ps1 is FAIL-CLOSED on a throw, so a throw here denies too.
const { wkLap } = require('../../contract');
const { mapHookInput } = require('./heart-v2/dispatch');
const { judge } = require('./emergency9/classes');
const { M } = require('./emergency9/messages');
const { buildScratch } = require('./emergency9/scratch');
const { isUserInstall } = require('./userinstall');

// The filesystem context of the E3/E19 effects. A parity case acts for real inside its own scratch directory; a live
// row resolves against the payload cwd (where the ps1 hub runs) and touches the disk only when it is COUNTED -- a shadow
// row runs after the ps1 hub has already acted, so it only predicts the verdict.
function effectsFor(ctx) {
  wkLap('emergency9: effectsFor');
  if (ctx.parity) return buildScratch(ctx.repoRoot, ctx.caseId, ctx.caseState, new Date());
  return { base: ctx.cwd || process.cwd(), act: ctx.counted === true, now: new Date(), gitProcStarts: null };
}

module.exports = {
  name: 'emergency9',
  event: 'pre',
  tag: 'emergency9',
  order: 5,
  check(ctx) {
    wkLap('emergency9: check');
    if (isUserInstall(ctx)) return null;
    try {
      const input = ctx.input || {};
      const mapped = mapHookInput(input);
      const f = {
        toolName: ctx.toolName || mapped.toolName,
        cmd: ctx.command || mapped.cmd,
        raw: JSON.stringify(input),
        // Model checks read tool_input only: a top-level session model field (opus) misjudged every haiku dispatch as E10/E11 (seat 1210).
        toolRaw: JSON.stringify(input.tool_input || {}),
        // The ps1 derives $script:isSubagent from agent_id alone (Get-WkSubagentIdFromStdin).
        isSubagent: !!input.agent_id,
        fx: effectsFor(ctx),
      };
      const text = judge(f);
      if (text) return { verdict: "deny", text };
      return { verdict: "allow" };
    } catch (e) {
      return { verdict: "deny", text: M.FAILCLOSED(String((e && e.message) || e)) };
    }
  },
};
