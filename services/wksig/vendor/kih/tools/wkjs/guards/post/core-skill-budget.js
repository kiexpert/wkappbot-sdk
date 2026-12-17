'use strict';
// tools/wkjs/guards/post/core-skill-budget.js -- refuse a content edit of a CORE-tier skill whose own text the default read cannot show.
// Owner order 2026-11-19 (spokesman seat 1119). A core skill (id without a -howto or -ref suffix) is read at the real default budget
// (WKAPPBOT_OUTPUT_BUDGET=7777, tools/wkappbot-root.sh:23; never 3000). After `wkappbot skill edit ID ...` changes its content, this guard
// reads the skill at that budget and refuses when (a) the Desc line is elided, or (b) the step the edit added or rewrote is CUT (its line ends
// in an ellipsis) or DROPPED (no numbered line at all). -howto and -ref skills are never judged. Remedy printed (owner correction 2026-11-19): shorten
// the step you just edited with --find/--replace (merge, never append) or drop its //why noise; it NEVER prescribes --move-to, and only the
// step the current edit touched is judged. The //why:... comments a --like appends are measured OUT: the step is found by its
// text before any //why. TODAY (2026-11-19): the score strips them (tools/wkharness-common-skilllength/Get-WkSkillLengthFactor.ps1:17 and :89)
// but the compiled default read prints them inside the step line, so they DO count against the 7777 budget (the reader is not in this repo).
// Fail-open: any error, a missing reader or an unknown skill allows. Selftest: core-skill-budget.selftest.js.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');
const cp = require('child_process');

const TAG = 'core-skill-budget';
const BUDGET = '7777';
const EDIT_RX = /\bwkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+([A-Za-z0-9][A-Za-z0-9._-]*)\s*([\s\S]*)$/i;
const CONTENT_FLAG_RX = /--(?:add-step|find|replace|insert-before|insert-after|content|steps-json|desc|title)\b/;

// A core skill is any id that is not a -howto or -ref tier (a -ref-t3 archive is a -ref tier too).
function isCoreId(id) {
  wkLap('core-skill-budget: isCoreId');
  return !/-(?:howto|ref)(?:-[a-z0-9]+)?$/i.test(String(id));
}

function stripWhy(text) {
  wkLap('core-skill-budget: stripWhy');
  return String(text).replace(/\s*\/\/why:[\s\S]*$/, '');
}

function argOf(rest, flag) {
  wkLap('core-skill-budget: argOf');
  const m = new RegExp('--' + flag + '\\s+(?:"((?:[^"\\\\]|\\\\.)*)"|\'([^\']*)\'|(\\S+))').exec(rest);
  return m ? String(m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3])) : '';
}

// The skill id and the edit's new text, or null when the command is not a judged content edit.
function parseEdit(command) {
  wkLap('core-skill-budget: parseEdit');
  const m = EDIT_RX.exec(String(command || ''));
  if (!m) return null;
  const rest = m[2] || '';
  if (!CONTENT_FLAG_RX.test(rest)) return null;
  const text = argOf(rest, 'add-step') || argOf(rest, 'replace') || argOf(rest, 'content');
  return { id: m[1], text: stripWhy(text).trim(), desc: /--desc\b/.test(rest) };
}

// The default-read output -> { descElided, shown: {n -> line}, cut: [n], hasSteps }.
function parseRead(out) {
  wkLap('core-skill-budget: parseRead');
  const lines = String(out || '').split(/\r?\n/);
  let desc = null;
  let inSteps = false;
  const shown = {};
  const cut = [];
  for (const ln of lines) {
    if (/^\s*Desc\s*:/.test(ln)) { desc = ln; continue; }
    if (/^\s*Steps\s*:/.test(ln)) { inSteps = true; continue; }
    if (inSteps && /^\s*(?:Require|Expect|Author|\[Elided)/.test(ln)) { inSteps = false; continue; }
    if (!inSteps) continue;
    const m = /^\s*(\d+)\.\s(.*)$/.exec(ln);
    if (!m) continue;
    shown[Number(m[1])] = m[2];
    if (/…\s*$/.test(ln) || /\.\.\.\s*$/.test(ln)) cut.push(Number(m[1]));
  }
  return { descElided: desc === null || /…\s*$/.test(desc), shown, cut, hasSteps: inSteps || Object.keys(shown).length > 0 };
}

// The 1-based index of the step whose text (before any //why) starts with the edit's text, or 0.
function touchedIndex(steps, text) {
  wkLap('core-skill-budget: touchedIndex');
  const frag = String(text).slice(0, 40);
  if (frag.length < 8) return 0;
  for (let i = steps.length - 1; i >= 0; i--) {
    if (stripWhy(String(steps[i])).includes(frag)) return i + 1;
  }
  return 0;
}

// The refusal text for one judged edit, or '' to allow. steps = the skill's step texts (index 0 = step 1).
function decide(edit, readOut, steps) {
  wkLap('core-skill-budget: decide');
  if (!edit || !isCoreId(edit.id)) return '';
  const r = parseRead(readOut);
  const problems = [];
  if (edit.desc && r.descElided) problems.push('the Desc line is elided at the default read');
  const n = touchedIndex(steps || [], edit.text);
  let stepText = '';
  if (n > 0) {
    stepText = stripWhy(String(steps[n - 1]));
    if (r.hasSteps && r.shown[n] === undefined) problems.push('step ' + n + ' is DROPPED from the default read (no line at all)');
    else if (r.cut.includes(n)) problems.push('step ' + n + ' is CUT at the default read (its line ends in an ellipsis)');
  }
  if (problems.length === 0) return '';
  // Owner correction 2026-11-19: NEVER prescribe --move-to (moving a step out of a core broke a lint-enforcement step). Only the step THIS edit
  // touched is judged, so the remedy can never send a seat to move someone else's step.
  let remedy;
  if (n > 0) {
    remedy = 'shorten the step you just edited (step ' + n + ') with --find/--replace, merging into it and never appending, or drop its //why:... noise';
  } else {
    remedy = 'shorten the Desc you just edited to one sentence with --find/--replace';
  }
  return '[' + TAG + '] ' + edit.id + ' is a CORE skill and, read at the default budget (WKAPPBOT_OUTPUT_BUDGET=' + BUDGET + '), ' + problems.join(' and ') + '. Remedy: ' + remedy + '. -> wkappbot skill read harness-tier-score-guard-howto';
}

// Read a skill at the default budget with the real reader. Returns '' when the reader is missing or fails (fail-open upstream).
function readAtDefaultBudget(id) {
  wkLap('core-skill-budget: readAtDefaultBudget');
  try {
    const r = cp.spawnSync('wkappbot', ['skill', 'read', id], { env: Object.assign({}, process.env, { WKAPPBOT_OUTPUT_BUDGET: BUDGET }), timeout: 6000, encoding: 'utf8' });
    return r.status === 0 ? String(r.stdout || '') : '';
  } catch (_) {
    return '';
  }
}

// The skill's step texts from skills/*/ID.skill.json under the repo root (first match), or [].
function stepsOf(root, id) {
  wkLap('core-skill-budget: stepsOf');
  try {
    const base = path.join(root, 'skills');
    // The skill CLI resolves an id to the wkappbot-workflow copy first, so measure that copy before any stale app twin.
    const apps = fs.readdirSync(base).sort((a, b) => (b === 'wkappbot-workflow') - (a === 'wkappbot-workflow'));
    for (const app of apps) {
      const f = path.join(base, app, id + '.skill.json');
      if (fs.existsSync(f)) {
        const j = JSON.parse(fs.readFileSync(f, 'utf8'));
        return (j.steps || []).map((s) => (typeof s === 'string' ? s : String((s && (s.text || s.step || s.content)) || '')));
      }
    }
  } catch (_) { /* fail-open */ }
  return [];
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 41,
  check(ctx) {
    wkLap('core-skill-budget: check');
    try {
      if (!ctx || !/^(Bash|PowerShell)$/i.test(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const command = String((ctx.toolInput && ctx.toolInput.command) || ctx.command || '');
      const edit = parseEdit(command);
      if (!edit || !isCoreId(edit.id)) return { verdict: 'allow' };
      const out = (typeof ctx.readSkill === 'function') ? ctx.readSkill(edit.id) : readAtDefaultBudget(edit.id);
      if (!out) return { verdict: 'allow' };
      const steps = (typeof ctx.stepsOf === 'function') ? ctx.stepsOf(edit.id) : stepsOf(ctx.repoRoot || process.cwd(), edit.id);
      const text = decide(edit, out, steps);
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  isCoreId, stripWhy, parseEdit, parseRead, touchedIndex, decide, stepsOf,
};
