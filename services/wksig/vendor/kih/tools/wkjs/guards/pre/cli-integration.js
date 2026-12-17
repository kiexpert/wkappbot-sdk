'use strict';
// tools/wkjs/guards/pre/cli-integration.js -- PROTO (written, not wired, not run) of the PreToolUse forced-prompt lock.
// Port of Test-WkForcedPromptBlock in tools/wkharness-guards-onload-enforce-demix.ps1 L517-610. The lock is armed by the
// marker that Invoke-WkCliIntegrationFailureDetect writes (tools/wkharness-guards-cli-integration.ps1 L22-104).
// Source of truth: handover/port-specs/port-spec-cliintegration.md. Module shape follows ./on-load.js.
//
// CONTEXT FIELDS. The spec marks the JS contract field names UNKNOWN (tools/wkjs/contract.js was not read), so the host
// injects these. Nothing here reads the environment or the disk except through ctx.fs.
//   ctx.toolName     tool name, e.g. 'Bash', 'Agent'                  (spec b: $ToolName)
//   ctx.command      shell command text, '' when absent              (spec b: $Command)
//   ctx.agentModel   Agent dispatch tool_input.model, '' when absent (spec b: $AgentModel)
//   ctx.filePath     Edit/Write target path, '' when absent          (spec b: $FilePath)
//   ctx.sessionId    session id, sanitised in markerPath              (spec b: $SessionId)
//   ctx.homeDir      marker root, the PS USERPROFILE                  (spec b: Linux/macOS path UNKNOWN)
//   ctx.fs           { exists(p), read(p), remove(p) }                (spec b: Test-Path, Get-Content, Remove-Item)
//   ctx.isSandboxed  optional function(filePath) -> bool              (spec a.6: definition location UNKNOWN;
//                    absent means the exemption is skipped, as the PS Get-Command guard does)
//
// DELIBERATE OMISSION: the spec's L549 env bypass (`$env:wkharness_SELFTEST -eq '1'` returns allow) is NOT ported.
// It is a caller-settable gate variable, which CLAUDE.md's ENV VAR REFLEX calls a BACKDOOR to delete. The selftest
// proves a set variable does not allow.
//
// Verdicts: {verdict:'allow'} or {verdict:'deny', text}. The host maps deny to the -Hard block (exit 2, spec b/c).
// Any error returns allow (spec: the enforcer catch falls through to false).
const path = require('path');
const { wkLap } = require('../../contract');

const ALLOW = Object.freeze({ verdict: 'allow' });
const AGENT = 'Agent';
const READ_TOOLS = ['Read', 'Glob', 'Grep', 'LS', 'WebSearch', 'WebFetch'];
const TASK_TOOLS = ['TaskCreate', 'TaskUpdate', 'TaskList', 'TaskGet'];
const MD_EDIT_TOOLS = ['Edit', 'Write', 'Update', 'NotebookEdit', 'MultiEdit', 'write_file', 'replace', 'replace_file_content', 'multi_replace_file_content'];
const SANDBOX_WRITE_TOOLS = ['Write', 'Edit', 'Update', 'write_file', 'replace', 'replace_file_content', 'multi_replace_file_content'];
const DEFAULT_TASK = 'Diagnose and fix the detected cross-family delegation CLI silent-failure, then PROVE the fix with a real task (rc=0 is not proof).';

// Spec a.7 / L583, copied verbatim. The ps1 (?i) becomes the JS i flag.
const DISPATCH_RX = /(?:^|[\s;&|(])(?:Agent\.(?:cmd|ps1)|wk(?:codex|claude|gemini|gpt|opus|sonnet|haiku|groq|cerbras|agy)|codex)\b/i;
// Spec b, knowledge-op chain, L50 / L54 / L59 copied verbatim (PS [regex] is case-sensitive by default; kept so).
const SKILL_RX = /^wkappbot(?:-core(?:\.exe)?)?\s+skill\s+(?:(?:read|search|contribute|edit|add)\s+\S+|list(?:\s+\S+)?)(?:\s+\S+)*\s*$/;
const HIPPO_RX = /^wkhippo\s+(?:recall|foresee|export|status|recent|studied)(?:\s+\S+)*\s*$/;
const NAV_RX = /^(?:cd|chdir|pushd|popd|Set-Location|sl)(?:\s+\/d)?(?:\s+(?:"[^"$;&|<>]*"|'[^'$;&|<>]*'|[^\s"'$;&|<>]+))?\s*$/;
const MD_RX = /\.md$/i;

// Spec b: marker path (L554-556). The PS literal joins with a backslash under USERPROFILE; path.join uses the host
// separator. UNKNOWN: the detector's path on Linux/macOS. ROOT confirms it matches the detector byte-for-byte (cli-integration L86).
function markerPath(ctx) {
  wkLap('cli-integration: markerPath');
  if (!ctx.homeDir) return null; // spec L558 "-not $_fpPath": no path, so no block
  const sid = String(ctx.sessionId || '').replace(/[^A-Za-z0-9_-]/g, '_'); // spec L555
  const name = sid ? 'wk_forced_prompt_' + sid + '.json' : 'wk_forced_prompt.json';
  return path.join(ctx.homeDir, '.claude', 'wkharness', name);
}

// Spec b: Split-WkCommandSegments (demix L5-38) is named in the spec but its body is not quoted. Spec-stated behaviour:
// returns null on $( , backtick, <( , unbalanced quotes, or a trailing & | ;, and splits on ;. The other operators
// (&&, ||, |, &, newline) are ASSUMED here. Without them, 'wkappbot skill read x && rm -rf y' would match SKILL_RX as one
// segment. ROOT verifies this split against demix L5-38 before promotion.
function splitSegments(cmd) {
  wkLap('cli-integration: splitSegments');
  const s = String(cmd);
  if (/\$\(|`|<\(/.test(s)) return null;
  const out = [];
  let cur = '';
  let quote = null;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (quote) {
      cur += c;
      if (c === quote) quote = null;
      continue;
    }
    if (c === '"' || c === "'") { quote = c; cur += c; continue; }
    if (c === '&' || c === '|') {
      if (s[i + 1] === c) i++; // && and || are one operator
      out.push(cur); cur = ''; continue;
    }
    if (c === ';' || c === '\n' || c === '\r') { out.push(cur); cur = ''; continue; }
    cur += c;
  }
  if (quote) return null; // unbalanced quotes
  out.push(cur);
  if (out.length > 1 && out[out.length - 1].trim() === '') return null; // trailing operator
  return out;
}

// Spec b / d.4 (L575). Every segment must match one knowledge-op regex, and an empty segment is not exempt.
function isPureKnowledgeOpChain(cmd) {
  wkLap('cli-integration: isPureKnowledgeOpChain');
  if (!cmd || !String(cmd).trim()) return false; // spec b L43
  const segs = splitSegments(cmd);
  if (!segs) return false; // spec b L44-45: null is NOT exempt
  return segs.every((seg) => {
    const t = seg.trim();
    if (!t) return false;
    return SKILL_RX.test(t) || HIPPO_RX.test(t) || NAV_RX.test(t);
  });
}

// Spec a.1 L563-565: permissive default. An Agent call with neither model nor command counts as Opus.
function isOpusDispatch(ctx) {
  wkLap('cli-integration: isOpusDispatch');
  let isOpus = true;
  if (ctx.agentModel) isOpus = /opus/i.test(ctx.agentModel);
  else if (ctx.command) isOpus = /opus/i.test(ctx.command);
  return isOpus;
}

// Spec a.6 / L579-581. Get-Command guard: an absent ctx.isSandboxed skips the exemption.
function isSandboxedWrite(ctx, tool, file) {
  wkLap('cli-integration: isSandboxedWrite');
  if (!SANDBOX_WRITE_TOOLS.includes(tool) || !file || typeof ctx.isSandboxed !== 'function') return false;
  try { return !!ctx.isSandboxed(file); } catch (_) { return false; }
}

// Spec a.1 L566: Remove-Item with SilentlyContinue, so a failed delete is swallowed.
function removeQuietly(ctx, p) {
  wkLap('cli-integration: removeQuietly');
  try { ctx.fs.remove(p); } catch (_) { /* SilentlyContinue */ }
}

// Spec b L587-596: a corrupt marker takes the defaults. The spec states that default only for a corrupt file; the
// same defaults for a missing field are ASSUMED. ROOT verifies against demix L586-596.
function readMarker(ctx, p) {
  wkLap('cli-integration: readMarker');
  let o = {};
  try { o = JSON.parse(ctx.fs.read(p)) || {}; } catch (_) { o = {}; }
  if (typeof o !== 'object') o = {};
  return {
    model: o.model || 'opus',
    task: o.taskSummary || DEFAULT_TASK,
    cli: o.cli == null ? '' : String(o.cli),
    elapsedSec: o.elapsedSec == null ? '' : String(o.elapsedSec),
  };
}

// Spec c, the block message text, line for line. Newlines are joined explicitly.
function blockText(m) {
  wkLap('cli-integration: blockText');
  return [
    '[cli-integration-failure] FORCED-PROMPT LOCK -- a cross-family delegation CLI (' + m.cli + ') silently fast-exited (' + m.elapsedSec + 's < 60s). Every tool is BLOCKED except knowledge-ops and the REQUIRED remediation dispatch below.',
    '  REQUIRED: dispatch a subagent with model = "' + m.model + '" and EXACTLY this prompt (do NOT change the model, do NOT rephrase):',
    '  ----8<---- REQUIRED PROMPT ----8<----',
    '  ' + m.task,
    '  ----8<---- END PROMPT ----8<----',
    '  Exempt so you can comply: wkappbot skill read / wkhippo (knowledge-ops), Read/Glob/Grep, and .md edits.',
    '  Why forced (deterministic, not improvised): wkappbot skill read cli-integration-failure-forced-prompt-lock',
  ].join('\n');
}

// Spec a + d, in the spec's order. The marker check comes first (L558), so every exemption below only matters while armed.
function decide(ctx) {
  wkLap('cli-integration: decide');
  const p = markerPath(ctx);
  if (!p || !ctx.fs.exists(p)) return ALLOW; // spec L558: no marker, no block (hot path)
  const tool = ctx.toolName || '';
  const cmd = String(ctx.command || '');
  const file = ctx.filePath || '';
  if (tool === AGENT) {                       // exemption 1 (L562-568)
    if (isOpusDispatch(ctx)) removeQuietly(ctx, p);
    return ALLOW;
  }
  if (READ_TOOLS.includes(tool)) return ALLOW; // exemption 2 (L570)
  if (TASK_TOOLS.includes(tool)) return ALLOW; // exemption 3 (L571-573)
  if (isPureKnowledgeOpChain(cmd)) return ALLOW; // exemption 4 (L575)
  if (MD_EDIT_TOOLS.includes(tool) && file && MD_RX.test(file)) return ALLOW; // exemption 5 (L577)
  if (isSandboxedWrite(ctx, tool, file)) return ALLOW; // exemption 6 (L579-581)
  if (DISPATCH_RX.test(cmd)) return ALLOW;     // exemption 7 (L583)
  return { verdict: 'deny', text: blockText(readMarker(ctx, p)) }; // spec b/c: the -Hard path
}

// Spec b / section (b): marker path, and the single entry point the host calls.
module.exports = {
  name: 'cli-integration',
  event: 'pre',
  tag: 'cli-integration',
  order: 7, // ROOT chooses (spec: UNKNOWN). It must run before on-load (order 8), because the PS call site runs first.
  markerPath,
  check(ctx) {
    wkLap('cli-integration: check');
    try { return decide(ctx); } catch (_) { return ALLOW; } // fail open, spec L607-608
  },
};
