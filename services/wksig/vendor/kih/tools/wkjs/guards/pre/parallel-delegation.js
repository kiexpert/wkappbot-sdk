'use strict';
// parallel-delegation.js -- JS proto of the [Opus|Sonnet:parallel-delegation] PreToolUse guard.
// Source of truth: handover/port-specs/port-spec-paralleldeleg.md, which cites
// tools/wkharness-guards-agent.ps1:357-371 (trigger and Block text) and
// tools/wkharness-common-classify.ps1:213-244 (model and launcher helpers).
// Refuses a FOREGROUND shell command that delegates to a launcher (Agent.cmd, codex, wk<model>, wkroot)
// while the running model is Opus or Sonnet, so the parent process stays IDLE while agents work.
// Spec silent, left for ROOT (no value invented here):
//   - registry order: null below, ROOT sets it when wiring the registry row.
//   - exit code of the Block call at this site: UNKNOWN (spec section c).
//   - exception handling: the ps1 shows none, so check() adds none; a throw propagates.
// Injected ctx fields (UNKNOWN source in the spec, supplied by the caller):
//   ctx.lastModel: the ps1 $lastModel. Set at wkharness-claude-main-earlybudget.ps1:779 from
//     Get-WkCommitterModel (tools/wkharness-agent-name.ps1:439, body UNKNOWN) and reset at :1107 from
//     $_realModel (source UNKNOWN). This proto cannot derive it; the caller passes it.
// Caller contract (spec section b, L832/L834): ctx.toolName = tool_name || name;
//   ctx.command = tool_input.command || input.command || command.
const path = require('path');

let wkLap = function () {};
try {
  ({ wkLap } = require('../../contract'));
} catch (_) {
  try {
    ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
  } catch (_e) {
    wkLap = function () {};
  }
}

// ps1 classify.ps1:228. PowerShell -notin is case-insensitive, so the compare is too.
const SHELL_TOOLS = ['bash', 'powershell', 'shell_command'];

// ps1 classify.ps1:243, verbatim except: \A becomes ^ (no m flag), \z becomes $ (no m flag).
// Case-insensitive, as the (?i) of the ps1 pattern.
const DELEGATION_RE = /(?:^|[\r\n]|(?:&&|\|\||;|\|&|\||&)\s+)(?:[\w.\/\\]*[\\\/])?(?:Agent\.(?:cmd|ps1)|codex\b|wk(?:codex|gemini|gpt|opus|sonnet|haiku|groq|cerbras|claude|ask)\b|wkroot(?:\.cmd)?(?=\s|$)(?!\s+(?:roots|list|status|help)\b|\s+-))/i;

// ps1 classify.ps1:213-219. Substring, case-insensitive. Null or empty is false.
function isOpus(model) {
  wkLap('parallel-delegation: isOpus');
  if (!model) return false;
  return /opus/i.test(String(model));
}

// ps1 L365-366. Effective model: env WKHARNESS_TEST_CLAUDE_MODEL, else env CLAUDE_MODEL, else lastModel.
// HOT when lastModel is Opus or the effective model contains sonnet (PowerShell -like is case-insensitive).
function isHot(lastModel, env) {
  wkLap('parallel-delegation: isHot');
  const e = env || {};
  const eff = e.WKHARNESS_TEST_CLAUDE_MODEL || e.CLAUDE_MODEL || lastModel || '';
  return isOpus(lastModel) || /sonnet/i.test(String(eff));
}

// ps1 L367. [bool] of the raw value, so the JSON type is kept: a non-empty string "false" is still true.
function isBackground(toolInput) {
  wkLap('parallel-delegation: isBackground');
  return !!(toolInput && toolInput.run_in_background);
}

// ps1 classify.ps1:221-244. Quoted text is stripped before the match, so a launcher inside quotes never fires.
function isDelegationTarget(toolName, command) {
  wkLap('parallel-delegation: isDelegationTarget');
  if (!SHELL_TOOLS.includes(String(toolName || '').toLowerCase())) return false;
  if (!command) return false;
  const clean = String(command).replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
  return DELEGATION_RE.test(clean);
}

// ps1 L369. Tier is Opus only when lastModel is Opus, otherwise Sonnet (env override does not change it).
function tierOf(lastModel) {
  wkLap('parallel-delegation: tierOf');
  return isOpus(lastModel) ? 'Opus' : 'Sonnet';
}

// ps1 L370, with ${_pdTier} substituted. Exact text, no other words added.
function messageFor(tier) {
  wkLap('parallel-delegation: messageFor');
  return '[' + tier + ':parallel-delegation] Foreground shell delegation blocks the user prompt -- launch it with run_in_background=true (the ' + tier + ' process should be IDLE while agents work). -> wkappbot skill read wkharness-guards';
}

module.exports = {
  name: 'parallel-delegation',
  event: 'pre',
  tag: 'parallel-delegation',
  order: null, // UNKNOWN: spec gives no registry order; ROOT sets it when wiring.
  check(ctx) {
    wkLap('parallel-delegation: check');
    const c = ctx || {};
    const lastModel = c.lastModel; // injected, see header
    const env = c.env || process.env; // ps1 reads $env:, the selftest injects {} to stay deterministic
    if (!isHot(lastModel, env)) return { verdict: 'allow' };
    if (isBackground(c.tool_input)) return { verdict: 'allow' };
    if (!isDelegationTarget(c.toolName, c.command)) return { verdict: 'allow' };
    return { verdict: 'deny', text: messageFor(tierOf(lastModel)) };
  },
  isOpus,
  isHot,
  isBackground,
  isDelegationTarget,
  tierOf,
  messageFor,
  DELEGATION_RE,
};
