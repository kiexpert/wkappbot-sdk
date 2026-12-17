'use strict';
// noise-classifier.js -- JS proto of the [noise] redundant-cd guard (PreToolUse).
// Live source of truth: tools/wkharness-noise-classifier.ps1 lines 31-63 (Get-WkNoiseVerdict)
// and the call + block at tools/wkharness-guards.ps1 lines 145-158.
// Spec: handover/port-specs/port-spec-wktool-noise.md section 2.
// Not run. Fail-open on any error (spec C8).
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

// C1 (classifier :35). Tools that pass the classifier. PowerShell -in is case-insensitive, so compare lower-cased.
const NOISE_TOOLS = ['bash', 'powershell', 'shell_command'];

// C3 (classifier :39). ps1: '(?i)^\s*cd\s+(?<t>"[^"]+"|''[^'']+''|`[^`]*`|\$\([^)]*\)|[^\s;&|]+)'
// The ps1 doubled single quote is one literal single quote in the pattern. Must be a LEADING cd.
const LEADING_CD_RE = /^\s*cd\s+("[^"]+"|'[^']+'|`[^`]*`|\$\([^)]*\)|[^\s;&|]+)/i;

// C5 (classifier :44-49). Always-noise targets, independent of cwd. The spec states no case rule, so exact match.
const ALWAYS_NOISE_TARGETS = [
  // PROBABLE FALSE POSITIVE, kept as the live code has it (spec 2d, case 6): this target is flagged as noise
  // even when cwd is a SUBDIRECTORY, where the cd is NOT a no-op. ROOT decides the port's intended verdict.
  '$(git rev-parse --show-toplevel)',
  '$(pwd)',
  '`pwd`',
  '$PWD',
  '${PWD}',
  '%CD%',
  '.',
  './',
  '.\\',
];

// Block text (guards.ps1:155), exact.
const BLOCK_TAIL =
  " -- the Bash working directory is ALREADY the repo root, so this leading 'cd' is pure noise (it can trigger a permission prompt + clutters history). DROP the 'cd' and run the bare command; use an absolute path only for a DIFFERENT directory.";
const BLOCK_SKILL = '  -> wkappbot skill read harness-cd-noise-guard';

function toolIsNoiseCandidate(toolName) {
  wkLap('noise-classifier: toolIsNoiseCandidate');
  return NOISE_TOOLS.indexOf(String(toolName || '').toLowerCase()) !== -1;
}

// C7 (classifier :55-59), _NormWkPath as the spec states it: lower-case, slashes to /, trim trailing /,
// /x/... to x:/... The spec gives no separate rule for the target, so both sides use this same function.
function normWkPath(p) {
  wkLap('noise-classifier: normWkPath');
  let s = String(p || '').toLowerCase().replace(/\\/g, '/').replace(/\/+$/, '');
  const drive = /^\/([a-z])\/(.*)$/.exec(s);
  if (drive) s = drive[1] + ':/' + drive[2];
  return s;
}

// 2b / C6 (guards.ps1:152, classifier :53-54). Cwd fallback chain: payload cwd, then the PWD env var,
// then the process cwd. UNKNOWN in spec: whether the payload always carries cwd. The port does not read
// the environment itself; the caller injects ctx.envPwd (from $env:PWD) and ctx.processCwd (from Get-Location)
// so the selftest stays deterministic.
function cwdOf(ctx) {
  wkLap('noise-classifier: cwdOf');
  return String(ctx.cwd || ctx.envPwd || ctx.processCwd || '');
}

// C3 + C4 (classifier :39-41). Returns the trimmed cd target, or null when the command has no leading cd.
function targetOf(command) {
  wkLap('noise-classifier: targetOf');
  const m = LEADING_CD_RE.exec(String(command || ''));
  if (!m) return null;
  return m[1].trim().replace(/^["']+|["']+$/g, '');
}

// Classifier verdict (Get-WkNoiseVerdict shape: noise, reason, teach).
// UNKNOWN in spec: the value of teach (named at classifier :31-63 but its content is not stated).
// The block message at guards.ps1:155 does not use it, so the port returns null.
function classify(ctx) {
  wkLap('noise-classifier: classify');
  const c = ctx || {};
  const none = { noise: false, reason: '', teach: null };
  if (!toolIsNoiseCandidate(c.toolName)) return none; // C1
  if (!String(c.command || '').trim()) return none; // C2
  const target = targetOf(c.command); // C3, C4
  if (target === null) return none;
  if (ALWAYS_NOISE_TARGETS.indexOf(target) !== -1) {
    // C5
    return { noise: true, reason: 'cd to the current directory (' + target + ')', teach: null };
  }
  if (normWkPath(target) === normWkPath(cwdOf(c))) {
    // C6, C7
    return { noise: true, reason: 'cd to the repo root -- already the working directory', teach: null };
  }
  return none; // C8: a different path is allowed
}

// Block text: "[noise] redundant " + reason + tail + skill pointer (guards.ps1:155).
function blockText(reason) {
  wkLap('noise-classifier: blockText');
  return '[noise] redundant ' + reason + BLOCK_TAIL + BLOCK_SKILL;
}

module.exports = {
  name: 'noise-classifier',
  event: 'pre',
  tag: 'noise',
  // UNKNOWN in spec: the numeric registry order. The spec states only the relation: this guard runs after the
  // wk-tool guard (guards.ps1:130) and before the git guard (guards.ps1:167). ROOT sets the value at wiring.
  order: null,
  check(ctx) {
    wkLap('noise-classifier: check');
    try {
      const v = classify(ctx);
      if (v.noise) return { verdict: 'deny', text: blockText(v.reason) };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' }; // C8: any exception is fail-open
    }
  },
  classify,
  targetOf,
  normWkPath,
  blockText,
};
