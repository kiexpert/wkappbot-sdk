'use strict';
// tier-gate.js -- JS port of the Agent-dispatch tier gate: Invoke-WkTierGate in tools/wkharness-guards-evidence.ps1
// (lines 238-324). A brief that names a skill with 'wkappbot skill read <id>' is refused when that skill's structural
// score is below 60 (refusal text at line 322).
//
// SCORER: the PS gate calls Get-WkSkillBaseScore (tools/wkharness-common-skilllock.ps1:336ff) with Get-WkSkillStoreRoots.
// This port reuses the JS scorer tools/wkjs/guards/common/skill-score-cache.js (baseScore), which ports
// Get-WkSkillStructScore. The two rubrics are NOT verified equal; see report.txt. ctx.scoreOf(id) overrides the scorer
// for selftests. ctx.skillRoots overrides the roots (default: the repo skills folder, see skill-score.normOpts).
//
// FAIL-OPEN: any throw, a missing skill (score -1), or no skill named in the brief returns allow.

const path = require('path');

let wkLap = function () {};
try {
  const c = require('../../contract');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) {
  try {
    const c = require(path.join(__dirname, '..', '..', 'contract'));
    if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
  } catch (_2) {}
}

let scorer = null;
function loadScorer() {
  wkLap('tier-gate: loadScorer');
  if (scorer) return scorer;
  const tries = [
    () => require('../common/skill-score-cache'),
    () => require(path.join(__dirname, '..', 'common', 'skill-score-cache')),
    () => require(path.join(__dirname, '..', '..', 'tools', 'wkjs', 'guards', 'common', 'skill-score-cache')),
  ];
  for (const t of tries) {
    try { scorer = t(); return scorer; } catch (_) {}
  }
  return null;
}

// Refusal text, wkharness-guards-evidence.ps1:322 (verbatim apart from the list join).
const HEAD = '[tier-gate] Skill score <60: split into 3-tier before dispatching agent.';
const RUN = "Run: Agent.cmd --model haiku 'wkappbot skill read harness-tier-gate; split skill'. -> wkappbot skill read harness-tier-gate";

// Skill ids the gate never judges, wkharness-guards-evidence.ps1:282-298.
const EXEMPT_IDS = ['agent-on-load', 'on-load', 'on-load-ref'];
const REFLECTION_RX = /(^|-)(self-)?reflection$/;   // line 290
const SATELLITE_RX = /-(howto|ref)(-t\d+)?$/;        // line 298

// Brief text: the fields Get-WkEvidenceModelText reads (model, command, prompt, content, text, raw), from the tool input.
function modelText(ctx) {
  wkLap('tier-gate: modelText');
  const parts = [];
  const sources = [ctx && ctx.toolInput, ctx && ctx.input && ctx.input.tool_input, ctx && ctx.input && ctx.input.input, ctx && ctx.input];
  for (const src of sources) {
    if (!src || typeof src !== 'object') continue;
    for (const k of ['model', 'command', 'prompt', 'content', 'text', 'raw']) {
      if (src[k]) parts.push(String(src[k]));
    }
  }
  return parts.join('\n');
}

// Skill ids named by 'wkappbot skill read <id>' in the brief, deduplicated case-insensitively, the trailing dot dropped
// (wkharness-guards-evidence.ps1:264-267). The 2026-11-22 rule: ONLY these ids are judged, never the transcript's last edit.
function namedIds(text) {
  wkLap('tier-gate: namedIds');
  const out = [];
  const seen = new Set();
  const rx = /wkappbot\s+skill\s+read\s+([A-Za-z0-9_.][A-Za-z0-9_.-]*)/gi;
  let m;
  while ((m = rx.exec(text)) !== null) {
    const id = m[1].replace(/\.+$/, '');
    if (!seen.has(id.toLowerCase())) { seen.add(id.toLowerCase()); out.push(id); }
  }
  return out;
}

// Structural+decay score, or null when it cannot be judged (fail-open).
function scoreOf(ctx, id) {
  wkLap('tier-gate: scoreOf');
  if (typeof ctx.scoreOf === 'function') return ctx.scoreOf(id);
  const sc = loadScorer();
  if (!sc) return null;
  return sc.baseScore(id, { roots: ctx.skillRoots, repoRoot: ctx.repoRoot });
}

function lowSkills(ctx, ids) {
  wkLap('tier-gate: lowSkills');
  const low = [];
  for (const id of ids) {
    if (EXEMPT_IDS.includes(id)) continue;
    if (REFLECTION_RX.test(id)) continue;
    if (SATELLITE_RX.test(id)) continue;
    let s = null;
    try { s = scoreOf(ctx, id); } catch (_) { s = null; }
    if (s === null || s === undefined || Number.isNaN(Number(s))) continue;
    s = Math.trunc(Number(s));
    if (s < 0) continue;            // not found: unknown is not low
    if (s < 60) low.push({ id, score: s });
  }
  return low;
}

module.exports = {
  name: 'tier-gate',
  event: 'pre',
  tag: 'harness-tier-gate',
  order: 4,
  check(ctx) {
    wkLap('tier-gate: check');
    try {
      if (!ctx || ctx.toolName !== 'Agent') return { verdict: 'allow' };
      const text = modelText(ctx);
      // Self-remedy exemption (wkharness-guards-evidence.ps1:252): a brief naming harness-tier-gate IS the remedy.
      if (/harness-tier-gate/i.test(text)) return { verdict: 'allow' };
      const ids = namedIds(text);
      if (ids.length === 0) return { verdict: 'allow' };
      const low = lowSkills(ctx, ids);
      if (low.length === 0) return { verdict: 'allow' };
      const details = low.map((x) => '  ' + x.id + ' (score=' + x.score + ')').join('\n');
      return { verdict: 'deny', text: HEAD + '\nLow-score skills:\n' + details + '\n' + RUN };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  _internal: { modelText, namedIds, lowSkills, EXEMPT_IDS },
};
