'use strict';
// tools/wkjs/guards/pre/on-load.js -- JavaScript port of the on-load half of Test-WkOnLoadComplianceBlock
// (tools/wkharness-guards-onload-enforce-demix.ps1). A ROOT call is refused while a predecessor HANDOFF.md exists and no
// read of it appears in the session (the HANDOFF-letter gate); a subagent call is refused only when its own JSONL is
// readable and never reads agent-on-load. Exemptions and helpers live in ./on-load/. Order 8 runs before forced-study (9).
// Hippocampus study gate: a ROOT call is also refused while no qualifying `wkhippo reflex` study (3d or more) is in the
// transcript. Exempt: any bare `wkhippo` command (the remedy). Fail open on an unreadable transcript.
const { wkLap } = require('../../contract');
const { preExempt } = require('./on-load/exempt');
const H = require('./on-load/handoff');
const T = require('./on-load/transcript');
const HS = require('./on-load/hippo-study');
const OA = require('./on-load/orders-arm');
const OO = require('./on-load/orders-once');
const { isUserInstall } = require('./userinstall');

// A bare wkhippo command (no chain, no substitution, no redirect) is the remedy, so it is always allowed here.
function isBareHippo(cmd) {
  wkLap('on-load: isBareHippo');
  const s = String(cmd || '').trim();
  return /^wkhippo\s+\S+/.test(s) && !/[;&|`$<>\n\r]/.test(s);
}

module.exports = {
  name: 'on-load',
  event: 'pre',
  tag: 'on-load',
  order: 8,
  check(ctx) {
    wkLap('on-load: check');
    if (isUserInstall(ctx)) return null;
    if (preExempt(ctx)) return { verdict: "allow" };
    if (ctx.agentId) {
      const s = H.subagentVerdict(ctx);
      if (s.block) return { verdict: "deny", text: s.text };
      return { verdict: "allow" };
    }
    const h = H.handoffGate(ctx);
    if (h.block) return { verdict: "deny", text: H.handoffText(h) };
    if (h.file && !isBareHippo(ctx.command)) {
      const raw = T.transcriptText(ctx);
      if (raw.trim() && !HS.studied(raw, ctx)) return { verdict: "deny", text: HS.text() };
    }
    const arm = OA.armLines(ctx.repoRoot, Date.now());
    const once = arm ? OO.onceText(ctx.repoRoot, ctx.input && ctx.input.session_id, ctx.input && ctx.input.transcript_path, arm) : '';
    return once ? { verdict: "context", text: once } : { verdict: "allow" };
  },
};
