'use strict';
// .tmp/port7/spec-todo.js -- PROTO port of the SPEC-TODO gate.
// Sources:
//   emitter  tools/wkharness-guards-agent.ps1:153 (Agent-only block) and :216-224 (gate, refusal text)
//   helpers  tools/wkharness-guards-spec-todo.ps1:26 (conduct pattern), :28 (Get-WkBriefTodoSkillIds),
//            :52 (Test-WkSpecTodoSatisfied)
//   lookup   tools/wkharness-skill-policy.ps1:16 (Get-WkSkillStepsFromDisk, newest copy wins across roots)
//
// Skill store: the ps1 searches HQ roots. This port searches ctx.skillRoots (array of store dirs, each holding
// <app>/<id>.skill.json) and defaults to [<repoRoot>/skills]. A test injects ctx.skillRoots.
// Fail-open: if no store root exists, the gate cannot judge and allows (ps1 :70-74 behaviour).
//
// NOT PORTED: the HQ root widening in Get-WkSkillStepsFromDisk (ps1 :30-40); the ps1 default roots are D:\ paths.

const path = require('path');
const fs = require('fs');

let wkLap;
try { ({ wkLap } = require('../../contract')); }
catch (_a) {
  try { ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract'))); }
  catch (_b) {
    try { ({ wkLap } = require(path.resolve(__dirname, '..', '..', 'tools', 'wkjs', 'contract'))); }
    catch (_c) { wkLap = () => {}; }
  }
}

// ps1 wkharness-guards-spec-todo.ps1:26. Conduct and reflection skills never satisfy the gate.
const CONDUCT_RE = /^(agent-on-load$|.*reflection)/i;
// ps1 :28-50, with trailing sentence punctuation trimmed from each id.
const ID_RE = /wkappbot\s+skill\s+read\s+([A-Za-z0-9_.-]+)/gi;
// ps1 :70 -> (?im)^\s*TODO:
const TODO_RE = /^\s*TODO:/im;

// Refusal text, wkharness-guards-agent.ps1:222 (verbatim apart from the two lists).
function refusalText(considered, skipped) {
  wkLap('spec-todo: refusalText');
  return "[spec-todo] Record the SPEC before you dispatch. None of the task-specific skills in this brief carries a step beginning 'TODO:' (checked: " + (considered.join(', ') || '') + "; conduct skills skipped: " + (skipped.join(', ') || '') + ").\n  A brief is ephemeral -- it dies with this dispatch. A spec that lives only there cannot be read by the retry round, by the reviewer, or by any later session, and the agent will quietly re-derive it differently.\n  FIX: put the design in the skill that governs this work, then point the brief at it:\n    wkappbot skill edit <governing-skill> --add-step \"TODO: <the contract -- syntax, invariants, and what verification would actually prove it>\"\n  Then dispatch again. When the work lands, update that same step to RESULT:/DONE:/BLOCKED:/DROPPED: so it does not pile up.\n  -> wkappbot skill read harness-agent-brief-guard";
}

// Get-WkBriefTodoSkillIds, spec-todo.ps1:28-50.
function briefSkillIds(prompt) {
  wkLap('spec-todo: briefSkillIds');
  const ids = [];
  if (!prompt || !String(prompt).trim()) return ids;
  let m;
  const re = new RegExp(ID_RE.source, 'gi');
  while ((m = re.exec(String(prompt))) !== null) {
    const id = m[1].replace(/[.,;:]+$/, '');
    if (id && !ids.includes(id)) ids.push(id);
  }
  return ids;
}

// Steps of one skill, newest copy across roots, or null when no copy exists (ps1 $null path, :~94).
function stepsFor(roots, id) {
  wkLap('spec-todo: stepsFor');
  let best = null;
  for (const root of roots) {
    let apps = [];
    try { apps = fs.readdirSync(root); } catch (_) { continue; }
    for (const app of apps) {
      const f = path.join(root, app, id + '.skill.json');
      let st;
      try { st = fs.statSync(f); } catch (_) { continue; }
      if (!st.isFile()) continue;
      if (!best || st.mtimeMs > best.mtime) best = { file: f, mtime: st.mtimeMs };
    }
  }
  if (!best) return null;
  try {
    const j = JSON.parse(fs.readFileSync(best.file, 'utf8'));
    return (j.steps || []).map((s) => (typeof s === 'string' ? s : String((s && (s.text || s.step || s.content)) || '')));
  } catch (_) {
    return null;
  }
}

// Test-WkSpecTodoSatisfied, spec-todo.ps1:52-end.
function satisfied(roots, ids) {
  wkLap('spec-todo: satisfied');
  const considered = [];
  const skipped = [];
  if (!ids.length) return { satisfied: false, considered, skipped };
  for (const id of ids) {
    if (CONDUCT_RE.test(id)) { skipped.push(id); continue; }
    considered.push(id);
    const steps = stepsFor(roots, id);
    if (steps === null) continue;
    if (steps.some((s) => TODO_RE.test(s))) return { satisfied: true, considered, skipped };
  }
  return { satisfied: false, considered, skipped };
}

function storeRoots(ctx) {
  wkLap('spec-todo: storeRoots');
  const cands = Array.isArray(ctx.skillRoots) ? ctx.skillRoots : require('../common/skill-roots').resolverRoots({ cwdRepo: ctx.repoRoot || ctx.cwd || '.' }).map((r) => r.dir);
  return cands.filter((r) => { try { return fs.statSync(r).isDirectory(); } catch (_) { return false; } });
}

function check(ctx) {
  wkLap('spec-todo: check');
  try {
    if (ctx.toolName !== 'Agent' && ctx.toolName !== 'Task') return { verdict: 'allow' };
    const prompt = String((ctx.toolInput && ctx.toolInput.prompt) || '');
    if (!prompt.trim()) return { verdict: 'allow' };
    const roots = storeRoots(ctx);
    if (roots.length === 0) { const _ids = briefSkillIds(prompt); return _ids.some((id) => !CONDUCT_RE.test(id)) ? { verdict: 'allow' } : { verdict: 'deny', text: refusalText([], _ids) }; }   // no store to read: allow only when a task skill is named (unjudgeable); a brief of conduct skills or none is refusable without one
    const res = satisfied(roots, briefSkillIds(prompt));
    if (res.satisfied) return { verdict: 'allow' };
    return { verdict: 'deny', text: refusalText(res.considered, res.skipped) };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: 'spec-todo',
  event: 'pre',
  tag: 'agent-brief-spec-todo',
  order: 5,
  check,
  _internal: { briefSkillIds, satisfied, CONDUCT_RE, storeRoots },
};
