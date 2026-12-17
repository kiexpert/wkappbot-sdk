'use strict';
// VERIFIED 2026-11-12 (kih ROOT 3): node tools/wkjs/parity.js --guard bare-like reads RESULT 22/22 on origin/main plus the ROOT 3 branch.
// PROTO port (node) of the BARE-NUMBER --like anti-knowledge block: tools/wkharness.ps1:1075-1079.
// It is reached only through the TIER0 skill fast path (ps1:800-804) and the skill-edit branch (ps1:840).
// Place at tools/wkjs/guards/pre/bare-like.js when promoted (ROOT wires the registry row, shadow mode first).
// Module shape follows tools/wkjs/guards/pre/askonly.js.
//
// INPUTS READ, every one with its ps1 file:line:
//  - wkharness.ps1:544 $toolName: tool_name, else name, else tool.name, else tool (string fields only). PORTED: toolNameOf.
//  - wkharness.ps1:548 $cmd: tool_input.command, else input.command, else command, else tool_input.CommandLine,
//    else args.command. PORTED: cmdOf (string values only; a non-string value is not cast the way [string] casts it).
//  - wkharness.ps1:557 Get-WkExecUnwrapped (defined tools/wkharness-common-utils.ps1:144-169): strips a leading
//    `wkappbot exec` wrapper, at most 5 passes. PORTED: unwrapExec, the same regex.
//  - wkharness.ps1:800 $toolName -match '^(Bash|PowerShell)$'. PORTED: check, first gate.
//  - wkharness.ps1:801-803 TIER0 head: a skill|suggest head, a file read head, or a --keep/--budget/--timeout
//    prefixed skill or file read. PORTED: tier0Head with the same three regexes.
//  - Test-WkCmdHasUnquotedChainChar (tools/wkharness/Test-WkCmdHasUnquotedChainChar.ps1:1-14), used at ps1:804.
//    PORTED: hasUnquotedChainChar.
//  - wkharness.ps1:840 skill-edit head. PORTED: RE_SKILL_EDIT.
//  - wkharness.ps1:1075 $_likeM regex: --like then "dq" or 'sq' or a bare token. PORTED: RE_LIKE, the same
//    capture-group priority as ps1:1077.
//  - wkharness.ps1:1076 exclusion list (delete-step, add-step, insert-before, insert-after, move-step, swap-steps,
//    steps-json). PORTED: RE_LIKE_EXCLUDE.
//  - wkharness.ps1:1078 $_likeVal.Trim() -match '^\d+$'. PORTED: /^\p{Nd}+$/u, because .NET \d is Unicode Nd.
//  - wkharness.ps1:1079 the Block text, verbatim. PORTED: REFUSAL.
//
// INPUTS NOT PORTED (the reason is in the ps1 file, not a guess):
//  - wkharness.ps1:733 intent-lock seam: matches skill edit only with --tags or --add-tag, never a --like command.
//  - wkharness.ps1:734 Test-WkShellReadOnly fast path (exits before ps1:800): a wkappbot head is in neither the
//    bashAllowlist nor the psAllowlist (ps1:703-718), so the function returns false (ps1:728). Precondition only.
//  - wkharness.ps1:642 read-only tool fast path: the Bash tool is not in its list (ps1:640).
//  - wkharness.ps1:795-799 native-agent-7mb: matches only the Agent/Task/spawn_agent/manage_subagents tool names.
//  - wkharness-guards-stepsfile.ps1:22-25 steps-file tier gate: returns Block=false for every command that is not
//    `skill contribute`, so it can never refuse a skill edit.
//  - wkharness.ps1:1072-1074 swap-steps phantom block: a different refusal. This check skips such commands
//    (ps1:1076 excludes --swap-steps), so the verdict is allow here.
//  - wkharness.ps1:1081-1130 LIKE-FORMAT POLICY (4-slot like check): a different refusal, reached only for a
//    non-bare --like value.
//  - wkharness.ps1:1111-1114 knowledge-op early exit: it sits after ps1:1079, so it cannot change this verdict.
//  - userinstall.js: NOT consulted. tools/wkharness.ps1 contains no .wk-user-install test, so this block applies on
//    a customer seat too. Corpus row bare-like-s12 pins deny with state.userInstall=true.
//  - wkharness.ps1:795 and 1072 and every other Block call: only the refusal text at ps1:1079 is this check's verdict.

const { wkLap } = require('../../contract');

// ps1:801 (skill|suggest head), ps1:802 (file read head), ps1:803 (option-prefixed read). PowerShell (?i) gives the i flag.
const RE_TIER0_SKILL = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?\s+(?:skill|suggest)\b/i;
const RE_TIER0_FILE_READ = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?\s+file\s+read\b/i;
const RE_TIER0_OPTS_READ = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?(?:\s+--(?:keep|budget|timeout)\s+(?:'[^']*'|"[^"]*"|[^\s'"]+))+\s+(?:file\s+read|skill\s+(?:read|search|list))\b/i;
// ps1:840.
const RE_SKILL_EDIT = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?\s+skill\s+edit\b/i;
// ps1:1075, groups: 1 = double-quoted, 2 = single-quoted, 3 = bare token.
const RE_LIKE = /--like[=\s]+(?:"([^"]*)"|'([^']*)'|(\S+))/i;
// ps1:1076.
const RE_LIKE_EXCLUDE = /--(?:delete-step|add-step|insert-before|insert-after|move-step|swap-steps|steps-json)\b/i;
// ps1:1078 (.NET \d is the Unicode decimal-digit class Nd).
const RE_BARE_NUMBER = /^\p{Nd}+$/u;
// wkharness-common-utils.ps1:164.
const RE_EXEC_WRAP = /^\s*(?:&\s+)?(?:[\w:.\\/-]*[\\/])?wkappbot(?:-core)?(?:\.exe)?\s+exec\s+/i;

// ps1:1079, verbatim.
const REFUSAL = "[anti-knowledge] --like paid with a BARE NUMBER instead of a genuine text fragment is a reflex-pulse-gate gaming pattern -- quote a real fragment copied verbatim from the target skill's own step content. -> wkappbot skill read delegation-completion-reflex-like-spec";

// wkharness.ps1:544 derivation of $toolName (string fields only).
function toolNameOf(input) {
  wkLap('bare-like: toolNameOf');
  if (typeof input.tool_name === 'string' && input.tool_name) return input.tool_name;
  if (typeof input.name === 'string' && input.name) return input.name;
  if (input.tool && typeof input.tool === 'object' && typeof input.tool.name === 'string' && input.tool.name) return input.tool.name;
  if (typeof input.tool === 'string' && input.tool) return input.tool;
  return '';
}

// wkharness.ps1:548 derivation of $cmd, same field order as the ps1 if-chain.
function cmdOf(input) {
  wkLap('bare-like: cmdOf');
  const ti = input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : null;
  const inn = input.input && typeof input.input === 'object' ? input.input : null;
  const args = input.args && typeof input.args === 'object' ? input.args : null;
  const picks = [ti && ti.command, inn && inn.command, input.command, ti && ti.CommandLine, args && args.command];
  for (const v of picks) {
    if (typeof v === 'string' && v) return v;
  }
  return '';
}

// wkharness-common-utils.ps1:163-167 Get-WkExecUnwrapped: at most 5 passes, stop when nothing changes.
function unwrapExec(cmd) {
  wkLap('bare-like: unwrapExec');
  let out = cmd;
  for (let i = 0; i < 5; i++) {
    const next = out.replace(RE_EXEC_WRAP, '');
    if (next === out) break;
    out = next;
  }
  return out;
}

// ps1:801-803 TIER0 head.
function tier0Head(cmd) {
  wkLap('bare-like: tier0Head');
  return RE_TIER0_SKILL.test(cmd) || RE_TIER0_FILE_READ.test(cmd) || RE_TIER0_OPTS_READ.test(cmd);
}

// tools/wkharness/Test-WkCmdHasUnquotedChainChar.ps1:1-14, verbatim logic.
function hasUnquotedChainChar(text) {
  wkLap('bare-like: hasUnquotedChainChar');
  if (!text) return false;
  let inS = false;
  let inD = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === "'" && !inD) { inS = !inS; continue; }
    if (ch === '"' && !inS) { inD = !inD; continue; }
    if (inS || inD) continue;
    if (ch === ';' || ch === '&' || ch === '|' || ch === '`' || ch === '\n' || ch === '\r') return true;
    if (ch === '$' && i + 1 < text.length && text[i + 1] === '(') return true;
  }
  return false;
}

// ps1:1075-1079. Returns the refusal text, or '' when the check does not fire.
function bareLikeRefusal(cmd) {
  wkLap('bare-like: bareLikeRefusal');
  const m = RE_LIKE.exec(cmd);
  if (!m) return '';
  if (RE_LIKE_EXCLUDE.test(cmd)) return '';
  const raw = m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3]);
  return RE_BARE_NUMBER.test(raw.trim()) ? REFUSAL : '';
}

module.exports = {
  name: 'bare-like',
  event: 'pre',
  tag: 'anti-knowledge',
  order: 7,
  check(ctx) {
    wkLap('bare-like: check');
    try {
      const input = (ctx && ctx.input) || {};
      const toolName = toolNameOf(input);
      // ps1:800: the TIER0 block runs only for Bash or PowerShell.
      if (!/^(?:Bash|PowerShell)$/i.test(toolName)) return { verdict: 'allow' };
      const cmd = unwrapExec(cmdOf(input));
      if (!tier0Head(cmd)) return { verdict: 'allow' };
      if (hasUnquotedChainChar(cmd)) return { verdict: 'allow' };
      if (!RE_SKILL_EDIT.test(cmd)) return { verdict: 'allow' };
      const text = bareLikeRefusal(cmd);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
};
