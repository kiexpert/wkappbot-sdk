'use strict';
// tools/wkjs/guards/pre/agent-brief.js -- PROTO port of the PreToolUse brief guard in tools/wkharness.ps1:506-530.
// Sources: Get-WkBriefGuardMissing (tools/wkharness-common-briefguard/Get-WkBriefGuardMissing.ps1:2-12),
// Test-WkDelegationHeredocCommand (same file :15-21), the trigger at wkharness.ps1:508-510, the reflection-id
// resolution at wkharness.ps1:511-524, the spec gate at wkharness.ps1:527-529, and the static part of
// Get-WkAfgReflectionSkillId (tools/wkharness-guards-agent-debrief.ps1:10-21 and :71-87).
//
// STATIC REFLECTION MAP ONLY: the dynamic skill-file keys (Get-WkAfgAllReflectionCandidates, debrief.ps1:31-60) are
// NOT ported. Only the nine hardcoded keys at debrief.ps1:10-21 are used, longest reverse-containment match wins.
//
// NOT PORTED (filesystem reads, or belongs to another guard, the hub or the contract):
//  - Dynamic reflection candidates: debrief.ps1:31-60 walks the skill cache bases (Get-WkAfgSkillCacheBases,
//    debrief.ps1:23-29, D:\GitHub paths) and reads every installed *reflection* skill file name.
//  - Fallback refusal S3 at wkharness.ps1:526 ("needs 3 skill refs") -- only used when the brief module is not loaded;
//    this module is always loaded, so it is unreachable here.
//  - Fallback heredoc regex at wkharness.ps1:509 -- only used when Test-WkDelegationHeredocCommand is absent.
//  - Pre-guard exits wkharness.ps1:440-461 (read floor, Invoke-WkEmergencyEditEarly) -- hub and emergency-edit guards.
//  - Block side effects wkharness.ps1:196-264 (emergency stamp, wrapper heal, forced-study ledger write under
//    <cwd>\.tmp, skill-existence checks at :230, git rev-parse at :228, stdout JSON) -- owned by the hub and contract.js.
//  - Gemini and Codex output paths wkharness.ps1:256-261.
//  - The five-label check Get-WkAgentBriefState (tools/wkharness-common-skillscore.ps1:1) and its Block calls in
//    tools/wkharness-guards-agent.ps1 -- a separate guard, not in wkharness.ps1:506-530.
//  - Subagent identity (Get-WkSubagentIdFromStdin, wkharness.ps1:616) -- not read by the brief or spec checks.
//
// CASE SENSITIVITY: PowerShell -match is case-insensitive by default, so the tool_name tests (wkharness.ps1:508, :527)
// carry the 'i' flag. [regex]::Match/Matches WITHOUT (?i) are case-sensitive, so the "command" field match
// (Get-WkBriefGuardMissing.ps1:17) carries no flag. Explicit (?i) in the ps1 becomes 'i' here.
//
// PAYLOAD: the ps1 regexes run on the raw stdin text. This port runs them on JSON.stringify(ctx.input). Same key order and
// same quoting, but escape spelling may differ from the original bytes (for example \u0041 versus A, or \/ versus /).
//
// The refusal text S1 keeps the ps1 wording, including "case-sensitive", although the regex is case-insensitive (ps1 D1).

const { wkLap } = require('../../contract');
const { isUserInstall } = require('./userinstall');

// Get-WkAfgReflectionSkillId map, debrief.ps1:10-21 (STATIC ONLY).
const REFL_MAP = {
  haiku: 'haiku-reflection',
  sonnet: 'sonnet-reflection',
  codex: 'gpt-reflection',
  gpt: 'gpt-reflection',
  'codex-mini': 'gpt-mini-reflection',
  'gpt-mini': 'gpt-mini-reflection',
  gemini: 'gemini-flash-reflection',
  flash: 'gemini-flash-reflection',
  opus: 'opus-self-reflection',
};

// ---- regexes, each copied from its ps1 source ----
const RE_TRIGGER = /"tool_name"\s*:\s*"(Agent|invoke_subagent)"/i;                       // wkharness.ps1:508 (-match)
const RE_COMMAND = /"command"\s*:\s*"((?:[^"\\]|\\.)*)"/;                                   // Get-WkBriefGuardMissing.ps1:17
const RE_LAUNCHER = /^\s*(?:[\w:./\\-]*[\\/])?(?:Agent\.cmd|wkclaude|wkcodex|wkgpt|wkopus|wksonnet|wkhaiku|wkgemini|wkgroq|wkcerbras)\b/i; // Get-WkBriefGuardMissing.ps1:20 (-match, (?i))
const RE_DISPATCH_MODEL = /"tool_name"\s*:\s*"Agent"[\s\S]*?"model"\s*:\s*"([^"]*)"/i;     // wkharness.ps1:513 ((?i))
const RE_REFS = /wkappbot\s+skill\s+read\s+[A-Za-z0-9_.]/gi;  // seat 1204a: a flag after read is not a skill read;                                              // Get-WkBriefGuardMissing.ps1:5 ((?i), Matches)
const RE_AGENT_ON_LOAD = /wkappbot\s+skill\s+read\s+agent-on-load\b/i;                    // Get-WkBriefGuardMissing.ps1:7 ((?i))
const RE_PROTO_BRIEF = /proto(?!col)|seam|promot(?:e|ion)|wiring proto/i;                 // Get-WkBriefGuardMissing.ps1 proto clause (same words); seat 1208: protocol is not a proto
const RE_WIRING_CORE = /wkappbot\s+skill\s+read\s+proto-to-live-wiring(?!-)/i;             // wiring core by name, -howto and -ref do not count
const RE_BRIEF_STD = /wkappbot\s+skill\s+read\s+agent-brief-standard-template\b/i;        // standard-brief core by name
const RE_BRIEF_TEXT = /"(?:prompt|command)"\s*:\s*"((?:[^"\\]|\\.)*)"/;                    // the brief text only, so a cwd or session id containing "proto" cannot trip it
const RE_AGENT_TOOL = /"tool_name"\s*:\s*"Agent"/i;                                       // wkharness.ps1:527 condition A (-match)
const RE_OPUS = /"model"\s*:\s*"[^"]*opus[^"]*"/i;                                        // wkharness.ps1:527 condition B ((?i))
const RE_SPEC = /(?:^|"|\\n|\r?\n)\s*SPEC:/i;                                             // wkharness.ps1:527 condition C ((?i), -notmatch)

// Refusal S1, wkharness.ps1:528 (verbatim).
const S1 = "[spec-gate] Opus call requires a literal 'SPEC:' marker line in the prompt (any line starting with 'SPEC:', case-sensitive, e.g. on its own line after the 5 labels). Add one line reading exactly: SPEC: <1-sentence summary of the decision/task>. This is IN ADDITION to the 3 skill-read refs + 5 labels (Goal/Files/Approach/Constraints/Exit) already required by harness-agent-brief-guard. -> wkappbot skill read wkharness-guards";

function escapeRe(s) {
  wkLap('agent-brief: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function refCount(raw) {
  wkLap('agent-brief: refCount');
  return (raw.match(RE_REFS) || []).length;
}

// Get-WkAfgReflectionSkillId, static map: lowercase the model, every key that is a substring wins, the LONGEST key wins.
// Ties between equal-length keys go to the first key in REFL_MAP order; the ps1 hashtable order is not defined, so
// a tie is not a parity point.
function reflIdFor(model) {
  wkLap('agent-brief: reflIdFor');
  if (!model || !String(model).trim()) return null;
  const lower = String(model).toLowerCase();
  let bestLen = -1;
  let bestId = null;
  for (const key of Object.keys(REFL_MAP)) {
    if (lower.includes(key) && key.length > bestLen) { bestLen = key.length; bestId = REFL_MAP[key]; }
  }
  return bestId;
}

// Test-WkDelegationHeredocCommand: the FIRST "command" field must contain "<<" and start with a launcher name.
function isHeredocLaunch(raw) {
  wkLap('agent-brief: isHeredocLaunch');
  const m = RE_COMMAND.exec(raw);
  if (!m) return false;
  const cmd = m[1];
  return cmd.includes('<<') && RE_LAUNCHER.test(cmd);
}

// Get-WkBriefGuardMissing: lists EVERY missing item, then the composed S2 text (Get-WkBriefGuardMissing.ps1:6-11).
function briefMissing(raw, reflId) {
  wkLap('agent-brief: briefMissing');
  const missing = [];
  const refs = refCount(raw);
  if (refs < 3) missing.push(`3 skill-read refs (found ${refs})`);
  if (!RE_AGENT_ON_LOAD.test(raw)) missing.push('agent-on-load by name');
  const brief = (RE_BRIEF_TEXT.exec(raw) || [null, raw])[1];
  if (RE_PROTO_BRIEF.test(brief)) {
    if (!RE_WIRING_CORE.test(brief)) missing.push('proto-to-live-wiring by name (a proto brief must read the wiring core)');
    if (!RE_BRIEF_STD.test(brief)) missing.push('agent-brief-standard-template by name (a proto brief must read the standard-brief core)');
  }
  if (reflId && !new RegExp('wkappbot\\s+skill\\s+read\\s+' + escapeRe(reflId) + '\\b', 'i').test(raw)) {
    missing.push(`${reflId} by name (the dispatched model's own reflection)`);
  }
  if (missing.length === 0) return null;
  const refl = reflId || 'haiku-reflection';
  return '[wkharness-agent-brief-guard] Brief is missing: ' + missing.join('; ') + '. Put this first line in the brief and dispatch again: First calls: wkappbot skill read agent-on-load, wkappbot skill read ' + refl + ', wkappbot skill read <the skill that governs this task>. -> wkappbot skill read harness-agent-brief-guard';
}

// Spec gate, wkharness.ps1:527: Agent tool AND an opus model string AND no SPEC: marker anywhere in the payload.
function specGateTrips(raw) {
  wkLap('agent-brief: specGateTrips');
  // The dispatched model is the FIRST "model" after the tool name (tool_input follows it): a haiku dispatch inside an opus session is no opus call. With no model there, the session model elsewhere in the payload is inherited by the subagent, so the whole-payload test stays the fallback.
  const dm = /"tool_name"\s*:\s*"Agent"[\s\S]*?"model"\s*:\s*"([^"]*)"/i.exec(raw);
  const opus = dm ? /opus/i.test(dm[1]) : RE_OPUS.test(raw);
  return RE_AGENT_TOOL.test(raw) && opus && !RE_SPEC.test(raw);
}

module.exports = {
  name: 'agent-brief',
  event: 'pre',
  tag: 'wkharness-agent-brief-guard',
  order: 3,
  check(ctx) {
    wkLap('agent-brief: check');
    if (isUserInstall(ctx)) return null;
    const raw = JSON.stringify((ctx && ctx.input) || {});
    if (!(RE_TRIGGER.test(raw) || isHeredocLaunch(raw))) return { verdict: "allow" };
    // wkharness.ps1:513-522: the reflection id comes only from an "Agent" tool_name payload; invoke_subagent skips it (ps1 D3).
    const dm = RE_DISPATCH_MODEL.exec(raw);
    const reflId = dm ? reflIdFor(dm[1]) : null;
    const missing = briefMissing(raw, reflId);
    if (missing) return { verdict: "deny", text: missing };
    if (specGateTrips(raw)) return { verdict: "deny", text: S1 };
    return { verdict: "allow" };
  },
};
