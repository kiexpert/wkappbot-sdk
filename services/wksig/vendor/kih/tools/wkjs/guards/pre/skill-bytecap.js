'use strict';
// tools/wkjs/guards/pre/skill-bytecap.js -- JS twin of tools/wkharness-guards-skilledit-bytecap.ps1 (Test-WkSkillCoreByteCapBlock).
// Refuses a GROWING `wkappbot skill edit ID --add-step TEXT` or `--find X --replace Y` on a CORE skill (no -howto/-ref suffix) whose total
// step bytes would exceed the output budget (env WKAPPBOT_OUTPUT_BUDGET when a positive integer, else 7777). The refusal names the
// `--find FRAGMENT --move-to ID-howto` remedy. Shrinking edits, --like, --move-to, --delete-step and -howto/-ref sources always pass.
// Bytes are counted WITHOUT the //why: trailers (csb.stripWhy), the same measure the default read shows.
// FAIL-OPEN on every path: any error, a missing skill, unreadable steps or any other verb allows.
// Reuses the shared core tier test, step reader and //why stripper from post/core-skill-budget (no copy). Selftest: skill-bytecap.selftest.js.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const csb = require('../post/core-skill-budget');
const core = require('../../core/harness-core.js');

const TAG = 'skilledit-bytecap-guard'; // same refusal tag the ps1 hub prints, so shadow parity compares like with like
const DEFAULT_BUDGET = 7777;
const EDIT_RX = /\bwkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+([A-Za-z0-9][A-Za-z0-9._-]*)\s*([\s\S]*)$/i;

function argOf(rest, flag) {
  wkLap('skill-bytecap: argOf');
  const m = new RegExp('--' + flag + '\\s+(?:"((?:[^"\\\\]|\\\\.)*)"|\'([^\']*)\'|(\\S+))').exec(rest);
  return m ? String(m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3])) : '';
}

function bytes(text) {
  wkLap('skill-bytecap: bytes');
  return Buffer.byteLength(csb.stripWhy(text), 'utf8');
}

// The output budget: env WKAPPBOT_OUTPUT_BUDGET when a positive integer, else 7777. Read at call time.
function budget() {
  wkLap('skill-bytecap: budget');
  const n = parseInt(String(process.env.WKAPPBOT_OUTPUT_BUDGET || '').trim(), 10);
  return Number.isInteger(n) && n > 0 ? n : DEFAULT_BUDGET;
}

// { id, growth, verb } for a judged growing edit, or null for every other command.
function parseGrowth(command) {
  wkLap('skill-bytecap: parseGrowth');
  const m = EDIT_RX.exec(String(command || ''));
  if (!m) return null;
  const id = m[1];
  const rest = m[2] || '';
  if (/--add-step\b/.test(rest)) {
    return { id, verb: 'add-step', growth: bytes(argOf(rest, 'add-step')) };
  }
  if (/--find\b/.test(rest) && /--replace\b/.test(rest)) {
    return { id, verb: 'find-replace', growth: bytes(argOf(rest, 'replace')) - bytes(argOf(rest, 'find')) };
  }
  return null;
}

// The refusal text, or '' to allow. steps = the skill's step texts on disk.
function decide(edit, steps, cap) {
  wkLap('skill-bytecap: decide');
  if (!edit) return '';
  // The judgement is the pure core's (tools/wkjs/core/harness-core.js skillByteCapVerdict); this host only measures the step bytes.
  const list = steps || [];
  const before = list.reduce((sum, s) => sum + bytes(s), 0);
  const v = core.skillByteCapVerdict({ id: edit.id, verb: edit.verb, growth: edit.growth, before, stepCount: list.length, cap, defaultBudget: DEFAULT_BUDGET });
  return v.verdict === 'block' ? v.text : '';
}

module.exports = {
  name: TAG,
  event: 'pre',
  tag: TAG,
  order: 34,
  check(ctx) {
    wkLap('skill-bytecap: check');
    try {
      if (!ctx || !/^(Bash|PowerShell)$/i.test(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const command = String((ctx.toolInput && ctx.toolInput.command) || ctx.command || '');
      const edit = parseGrowth(command);
      if (!edit || edit.growth <= 0 || !csb.isCoreId(edit.id)) return { verdict: 'allow' };
      const steps = (typeof ctx.stepsOf === 'function') ? ctx.stepsOf(edit.id) : csb.stepsOf(ctx.repoRoot || process.cwd(), edit.id);
      const text = decide(edit, steps, budget());
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  parseGrowth, decide, budget,
};
