'use strict';
// tools/wkjs/guards/pre/skill-move-guard.js -- an owner order or a lint step never leaves a CORE skill by --move-to.
// Owner review order 2026-11-19 (spokesman seat 1119), lock-state independent (the intent-lock layer only refuses a move while the lock is
// pending; this layer holds after the lock passes). Refuses `wkappbot skill edit ID --find X --move-to DEST` when ID is a core skill (no -howto or
// -ref suffix) and the ONE step that holds X contains an owner order ("owner 20", "(owner", RULE, DECISION) or the words lint, stop-lint or
// lazy seat. A TODO-only or dated ROAD/RESULT step moves freely. Remedy: shorten the step in place with --find/--replace. Fail-open: any
// error, an unknown skill or a step that is not found allows. Selftest: skill-move-guard.selftest.js.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const csb = require('../post/core-skill-budget');

const TAG = 'skill-move-guard';
const EDIT_RX = /\bwkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+([A-Za-z0-9][A-Za-z0-9._-]*)\s*([\s\S]*)$/i;
const PROTECTED_RX = /\b[Oo]wner\s+20\d\d|\([Oo]wner\b|\bRULE\b|\bDECISION\b|\b[Ll]int\b|\b[Ll]azy\s+seat\b/;

function argOf(rest, flag) {
  wkLap('skill-move-guard: argOf');
  const m = new RegExp('--' + flag + '\\s+(?:"((?:[^"\\\\]|\\\\.)*)"|\'([^\']*)\'|(\\S+))').exec(rest);
  return m ? String(m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3])) : '';
}

// The refusal text for one command, or '' to allow. steps = the source skill's step texts.
function decide(command, steps) {
  wkLap('skill-move-guard: decide');
  const m = EDIT_RX.exec(String(command || ''));
  if (!m) return '';
  const id = m[1];
  const rest = m[2] || '';
  if (!/--move-to\b/.test(rest) || !csb.isCoreId(id)) return '';
  const frag = argOf(rest, 'find');
  if (frag.length < 4) return '';
  const hits = (steps || []).filter((s) => String(s).includes(frag));
  if (hits.length !== 1) return '';
  if (!PROTECTED_RX.test(String(hits[0]))) return '';
  return '[' + TAG + '] ' + id + ' is a CORE skill and the step you are moving holds an owner order, a DECISION/RULE or a lint rule: it never leaves a core. Shorten it in place with --find/--replace (merge, never append); only a TODO-only or dated ROAD/RESULT step moves out. -> wkappbot skill read harness-tier-score-guard-howto';
}

module.exports = {
  name: TAG,
  event: 'pre',
  tag: TAG,
  order: 33,
  check(ctx) {
    wkLap('skill-move-guard: check');
    try {
      if (!ctx || !/^(Bash|PowerShell)$/i.test(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const command = String((ctx.toolInput && ctx.toolInput.command) || ctx.command || '');
      if (!/--move-to\b/.test(command)) return { verdict: 'allow' };
      const m = EDIT_RX.exec(command);
      if (!m) return { verdict: 'allow' };
      const steps = (typeof ctx.stepsOf === 'function') ? ctx.stepsOf(m[1]) : csb.stepsOf(ctx.repoRoot || process.cwd(), m[1]);
      const text = decide(command, steps);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  decide,
};
