'use strict';
// .tmp/s1130/spec-gate.js -- PROTO port of the Opus SPEC gate (PreToolUse).
// Sources:
//   condition + refusal  tools/wkharness.ps1:529-530 (the if-line and the Block text, copied verbatim)
//   outer trigger        tools/wkharness.ps1:510 (-match "tool_name" Agent|invoke_subagent, the 510 block)
//   heredoc launch       tools/wkharness-common-briefguard/Get-WkBriefGuardMissing.ps1:15-21 (Test-WkDelegationHeredocCommand)
//   sibling port         tools/wkjs/guards/pre/agent-brief.js (the same spec check lives there as specGateTrips;
//                        this module carries its own tag "spec-gate" so the PARITY row "spec-gate MISSING" can close)
//
// REGEX CASE: the ps1 uses -match (case-insensitive) for the tool_name test and explicit (?i) for opus and SPEC.
// The refusal text says "case-sensitive" but the SPEC regex is case-insensitive in the ps1, so the port keeps the regex:
// a lowercase "spec:" marker passes. Case 8 below pins this.
//
// NOT PORTED: the 3-skill-ref and 5-label checks (agent-brief.js owns them); the Block side effects (hub owns them).
// FAIL DIRECTION: any throw or missing input ALLOWS (fail-open), as in every wkjs guard.

const path = require('path');

let wkLap;
try { ({ wkLap } = require('../../contract')); }
catch (_a) {
  try { ({ wkLap } = require(path.resolve(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); }
  catch (_b) { wkLap = () => {}; }
}

// wkharness.ps1:508 (-match, so case-insensitive) -- outer trigger, first half.
const RE_TRIGGER = /"tool_name"\s*:\s*"(Agent|invoke_subagent)"/i;
// Get-WkBriefGuardMissing.ps1:17 -- first "command" field.
const RE_COMMAND = /"command"\s*:\s*"((?:[^"\\]|\\.)*)"/;
// Get-WkBriefGuardMissing.ps1:20 -- launcher name at the head of the command.
const RE_LAUNCHER = /^\s*(?:[\w:./\\-]*[\\/])?(?:Agent\.cmd|wkclaude|wkcodex|wkgpt|wkopus|wksonnet|wkhaiku|wkgemini|wkgroq|wkcerbras)\b/i;
// wkharness.ps1:529 condition A (-match, case-insensitive): the Agent tool itself. invoke_subagent does not match.
const RE_AGENT_TOOL = /"tool_name"\s*:\s*"Agent"/i;
// wkharness.ps1:529 condition B ((?i)): an opus model string anywhere in the payload.
const RE_OPUS = /"model"\s*:\s*"[^"]*opus[^"]*"/i;
// wkharness.ps1:529 condition C ((?i), used with -notmatch): a SPEC: marker at a line or value start.
const RE_SPEC = /(?:^|"|\\n|\r?\n)\s*SPEC:/i;

// wkharness.ps1:530, verbatim text.
const S1 = "[spec-gate] Opus call requires a literal 'SPEC:' marker line in the prompt (any line starting with 'SPEC:', case-sensitive, e.g. on its own line after the 5 labels). Add one line reading exactly: SPEC: <1-sentence summary of the decision/task>. This is IN ADDITION to the 3 skill-read refs + 5 labels (Goal/Files/Approach/Constraints/Exit) already required by harness-agent-brief-guard. -> wkappbot skill read wkharness-guards";

function rawPayload(ctx) {
  wkLap('spec-gate: rawPayload');
  if (ctx && ctx.input && typeof ctx.input === 'object') return JSON.stringify(ctx.input);
  return JSON.stringify({ tool_name: ctx && ctx.toolName, tool_input: (ctx && ctx.toolInput) || {} });
}

// Test-WkDelegationHeredocCommand: the FIRST "command" field holds "<<" and starts with a launcher name.
function isHeredocLaunch(raw) {
  wkLap('spec-gate: isHeredocLaunch');
  const m = RE_COMMAND.exec(raw);
  if (!m) return false;
  const cmd = m[1];
  return cmd.includes('<<') && RE_LAUNCHER.test(cmd);
}

// wkharness.ps1:510 -- the block the spec gate sits inside: an Agent/invoke_subagent call or a launcher heredoc.
function outerTrigger(raw) {
  wkLap('spec-gate: outerTrigger');
  return RE_TRIGGER.test(raw) || isHeredocLaunch(raw);
}

// wkharness.ps1:529 -- Agent tool AND opus model AND no SPEC: marker anywhere in the payload.
function specGateTrips(raw) {
  wkLap('spec-gate: specGateTrips');
  // The dispatched model is the FIRST "model" after the tool name (tool_input follows it): a haiku dispatch inside an opus session is no opus call. With no model there, the session model elsewhere in the payload is inherited by the subagent, so the whole-payload test stays the fallback.
  const dm = /"tool_name"\s*:\s*"Agent"[\s\S]*?"model"\s*:\s*"([^"]*)"/i.exec(raw);
  const opus = dm ? /opus/i.test(dm[1]) : RE_OPUS.test(raw);
  return RE_AGENT_TOOL.test(raw) && opus && !RE_SPEC.test(raw);
}

function check(ctx) {
  wkLap('spec-gate: check');
  try {
    const raw = rawPayload(ctx);
    if (!outerTrigger(raw)) return { verdict: 'allow' };
    if (specGateTrips(raw)) return { verdict: 'deny', text: S1 };
    return { verdict: 'allow' };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: 'spec-gate',
  event: 'pre',
  tag: 'spec-gate',
  order: 4,
  check,
  _internal: { rawPayload, isHeredocLaunch, outerTrigger, specGateTrips, S1 },
};
