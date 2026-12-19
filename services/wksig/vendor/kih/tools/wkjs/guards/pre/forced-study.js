'use strict';
// tools/wkjs/guards/pre/forced-study.js -- JavaScript port of the FORCED-STUDY refusal of Test-WkOnLoadComplianceBlock
// (tools/wkharness-guards-onload-enforce-demix.ps1 L447-500, text from wkharness-common-forcedstudy/Get-WkForcedStudyBlockText.ps1).
// A ROOT call is refused while a mandatory reflex skill is unread (or a forced-study id is pending); the text names each
// missing skill on its own runnable line. It runs after the letter gate in on-load (order 8): a call the letter gate
// refuses is left to on-load, so this guard never speaks for it.
const { wkLap } = require('../../contract');
const { preExempt } = require('./on-load/exempt');
const H = require('./on-load/handoff');
const C = require('./on-load/compliance');
const { isUserInstall } = require('./userinstall');

// Get-WkForcedStudyBlockText: the ids are the tail after "reads:", split on commas, kept when they start alphanumeric.
function forcedText(reason) {
  wkLap('forced-study: forcedText');
  const m = /reads?:\s*(.+?)\s*$/i.exec(String(reason || ''));
  const ids = m ? m[1].trim().split(/\s*,\s*/).filter((s) => /^[A-Za-z0-9]/.test(s)) : [];
  if (!ids.length) return '[forced-study] BLOCKED -- mandatory reflex reads missing/stale: ' + reason;
  const lines = ids.map((id) => '    wkappbot skill read ' + id).join('\n');
  return '[forced-study] BLOCKED -- study the un-studied mandatory skill(s), then retry:\n' + lines +
    '\n  Run each line above in the BASH tool (the Skill tool cannot load these ids -- Unknown skill there does NOT mean the skill is missing). Read/Agent/.md/sandbox calls stay exempt meanwhile.';
}

module.exports = {
  name: 'forced-study',
  event: 'pre',
  tag: 'forced-study',
  order: 9,
  check(ctx) {
    wkLap('forced-study: check');
    if (isUserInstall(ctx)) return null;
    if (preExempt(ctx)) return { verdict: "allow" };
    if (ctx.agentId) return { verdict: "allow" };
    if (H.handoffGate(ctx).block) return { verdict: "allow" };
    const st = C.complianceState(ctx);
    if (st.compliant) return { verdict: "allow" };
    return { verdict: "deny", text: forcedText(st.reason) };
  },
};
