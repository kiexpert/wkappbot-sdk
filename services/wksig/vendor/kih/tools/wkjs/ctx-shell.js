'use strict';
// ctx-shell-proto -- PROTO under .tmp/s1201c, NOT canonical. ROOT wires the seam.
// Pure producer for the three ctx fields that tools/wkjs/guards/pre/shell-cluster-a.js reads and that
// buildCtx (tools/wkjs/contract.js) never sets: skillLockPresent, opusParallelBg, opusApply.
// SOURCES (research-shellcluster.txt, read 2026-12-01; ps1 line numbers are the live sites):
//   skillLockPresent  tools/wkharness-guards.ps1:505-512 ($_skillLock), tested at cluster-2:68
//   opusParallelBg    tools/wkharness-guards-shell-cluster-1.ps1:15 = isBg AND opus AND delegation target
//                     tools/wkharness-common-classify.ps1:213-218 (model), :221-244 (delegation target)
//   opusApply         tools/wkharness-guards-shell-cluster-1.ps1:34, :59-60 (wkopus, active autoroute only): GAP, see opusApply
// Every input is an argument. No process.env, no cwd reads. Disk is touched only through the fsLike argument.
// Fail-open: an error yields the value that lets shell-cluster-a.js allow (see each function).

const path = require('path');
const fs = require('fs');

let wkLap;
try {
  ({ wkLap } = require(path.join(__dirname, 'contract')));
} catch (e1) {
  wkLap = function noopLap() {};
}
if (typeof wkLap !== 'function') wkLap = function noopLap() {};

let ctxSession = null;
try {
  ctxSession = require(path.join(__dirname, 'ctx-session'));
} catch (e2) {
  ctxSession = null;
}

const SKILL_LOCK_REL = ['.wkappbot', 'harness', 'code_changed_skill_not_updated_next_agent_starts_blind.lock']; // guards.ps1:510
const BASH_LIKE = ['Bash', 'PowerShell', 'shell_command'];  // classify.ps1:228
const OPUS_RE = /opus/i;                       // classify.ps1:218 (?i)opus
const SINGLE_QUOTED_RE = /'[^']*'/g;           // classify.ps1:241
const DOUBLE_QUOTED_RE = /"[^"]*"/g;           // classify.ps1:241
// classify.ps1:243. PowerShell (?i) becomes the i flag. \A becomes ^ and \z becomes $ (no m flag, whole string).
const DELEGATION_LAUNCHER_RE = /(?:^|[\r\n]|(?:&&|\|\||;|\|&|\||&)\s+)(?:[\w./\\]*[\\/])?(?:Agent\.(?:cmd|ps1)|codex\b|wk(?:codex|gemini|gpt|opus|sonnet|haiku|groq|cerbras|claude|ask)\b|wkroot(?:\.cmd)?(?=\s|$)(?!\s+(?:roots|list|status|help)\b|\s+-))/i;

// ---- opusParallelBg helpers ----
function toolInputOf(input) {
  wkLap('ctx-shell: toolInputOf');
  return input && typeof input === 'object' && input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : {};
}

function cleanDelegationCommand(command) {
  wkLap('ctx-shell: cleanDelegationCommand');
  // classify.ps1:241: quoted spans are stripped first, so a launcher name mentioned in a quoted arg does not count.
  return String(command || '').replace(SINGLE_QUOTED_RE, '').replace(DOUBLE_QUOTED_RE, '');
}

// Port of Test-OpusParallelDelegationTarget (classify.ps1:221-244). Case-insensitive tool match, as PowerShell -in.
function isDelegationTarget(toolName, command) {
  wkLap('ctx-shell: isDelegationTarget');
  const tool = String(toolName || '').toLowerCase();
  let inList = false;
  for (const t of BASH_LIKE) {
    if (t.toLowerCase() === tool) inList = true;
  }
  if (!inList) return false;
  if (!command) return false;
  return DELEGATION_LAUNCHER_RE.test(cleanDelegationCommand(command));
}

// ---- opusParallelBg (cluster-1:15) ----
// Returns false on error. For wkclaude-direct (cluster-1 port) false means the guard refuses, so this field is
// fail-closed on a thrown error. Judgement call, flagged in the report.
function opusParallelBg(input, resolve) {
  wkLap('ctx-shell: opusParallelBg');
  if (!ctxSession) return true;
  const inp = input && typeof input === 'object' ? input : {};
  try {
    if (ctxSession.isBg(inp) !== true) return false;
    if (!OPUS_RE.test(ctxSession.modelOf(inp, resolve))) return false;
    return isDelegationTarget(inp.tool_name, toolInputOf(inp).command);
  } catch (e) {
    return true;
  }
}

// ---- skillLockPresent (guards.ps1:505-512) ----
// Nearest ancestor of cwd holding a .git entry (file or dir). The ps1 asks git instead (see report).
function gitTopFor(cwd, fsLike) {
  wkLap('ctx-shell: gitTopFor');
  let dir = String(cwd || '');
  if (!dir) return '';
  for (let depth = 0; depth < 64; depth++) {
    if (fsLike.existsSync(path.join(dir, '.git')) === true) return dir;
    const parent = path.dirname(dir);
    if (parent === dir) return '';
    dir = parent;
  }
  return '';
}

// Read-only. GAP: the writer (sed-guard, cluster-2:22-31) and the clear (guards.ps1:515-518) are not ported,
// so this field can go stale relative to the ps1 lock state.
function skillLockPresent(input, env, fsLike) {
  wkLap('ctx-shell: skillLockPresent');
  const fsx = fsLike || fs;
  const inp = input && typeof input === 'object' ? input : {};
  const e = env && typeof env === 'object' ? env : {};
  try {
    const top = gitTopFor(inp.cwd, fsx);
    const lock = top ? path.join(top, ...SKILL_LOCK_REL) : String(e.WK_SKILL_LOCK || '');
    if (!lock) return false;
    return fsx.existsSync(lock) === true;
  } catch (err) {
    return false;
  }
}

// ---- opusApply (cluster-1:34, 59-60) ----
// GAP: the ps1 runs `wkopus <prompt>` only in active autoroute mode and reads {exitCode, logPath}. No wkopus file
// exists in this repo and `command -v wkopus` finds nothing on this box, so this proto cannot spawn it.
// Returns null, which shell-cluster-a.js:164-168 treats as ALLOW (fail-open, the same as the absent-function branch at :161).
function opusApply(prompt) {
  wkLap('ctx-shell: opusApply');
  void prompt;
  return null;
}

// ---- merged producer ----
// opts: { resolve: model resolver for sessionCtx and opusParallelBg, nowMs: clock for the codex cache TTL }
function shellCtx(input, env, fsLike, opts) {
  wkLap('ctx-shell: shellCtx');
  const o = opts && typeof opts === 'object' ? opts : {};
  const inp = input && typeof input === 'object' ? input : {};
  const envObj = env && typeof env === 'object' ? env : {};
  let session = {};
  try {
    session = ctxSession ? ctxSession.sessionCtx(inp, envObj, fsLike, o.resolve) : {};
  } catch (e) {
    session = {};
  }
  return {
    ...session,
    skillLockPresent: skillLockPresent(inp, envObj, fsLike),
    opusParallelBg: opusParallelBg(inp, o.resolve),
    opusApply: opusApply,
  };
}

module.exports = {
  shellCtx,
  skillLockPresent,
  opusParallelBg,
  opusApply,
  isDelegationTarget,
  cleanDelegationCommand,
  gitTopFor,
};
