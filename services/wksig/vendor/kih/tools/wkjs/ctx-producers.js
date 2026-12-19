'use strict';
// .tmp/s1201c/ctx-producers-proto.js -- PROTO, not canonical. Pure producers for the ctx fields that
// tools/wkjs/guards/pre/write-path.js reads and that buildCtx (tools/wkjs/contract.js:167-188) never sets:
// content, pace, autorouteMode and deleteStepSibling. The six session booleans come from sessionCtx in
// ./ctx-session-proto.js and are spread into the result of writePathCtx.
//
// SOURCES (read 2026-12-01):
//   content            write-path.js:131 (cp949Refusal reads ctx.content). buildCtx sets toolInput only (contract.js:182).
//                      Same expression as agent-evidence.js:407.
//   pace               tools/wkharness-guards-pace.ps1:17-29 constant stub (research-writepath.txt item 2). The stub has
//                      no exceeded or hard95 key; this producer adds both as false, as the spec requires.
//   autorouteMode      tools/wkharness-guards-write.ps1:168. write-path.js:248 needs the string 'active' to act.
//   deleteStepSibling  tools/wkharness-common-deletestepverify.ps1: receipt check :16-34 (Test-WkSkillStepIsReceipt),
//                      pattern :87, null branch :89-91, receipt exemption :98-100, ref tier :106-108, same-skill
//                      duplicate :110-129, suffix strip :133-139, candidates :147-152, ordinal match :165, not-found :176.
//
// Every function takes its inputs as arguments (no process.env reads, no cwd reads). Skill-store reads go through the
// fsLike argument, which defaults to node fs. Fail-open: a thrown error yields null (delete-step), the shadow mode
// (autoroute), the empty string (content) or the all-false pace constant.

const path = require('path');
const fs = require('fs');

let wkLap;
try {
  ({ wkLap } = require(path.join(__dirname, 'contract')));
} catch (e1) {
  wkLap = function noopLap() {};
}
if (typeof wkLap !== 'function') wkLap = function noopLap() {};

const { sessionCtx } = require('./ctx-session.js');

const PACE_NONE = Object.freeze({
  exceeded: false,
  hard95: false,
  sonnetHogging: false,
  totalExceeded: false,
  sonnetExceeded: false,
  monthlyExceeded: false,
});

const DELETE_STEP_RE = /wkappbot(?:-core)?\s+skill\s+edit\s+(\S+)\s+--delete-step\s+\d+\s+--quote\s+(['"])(.+?)\2/i;
const REF_TIER_RE = /-ref(-t\d+(-archive)?)?$/i;
const SUFFIXES = ['-howto', '-ref-t5-archive', '-ref-t4-archive', '-ref-t3', '-ref'];
const WALK_DEPTH = 2;

// Test-WkSkillStepIsReceipt rules, in ps1 order (common-deletestepverify.ps1:23-32). PowerShell -match is
// case-insensitive by default, so every rule carries the i flag.
const RECEIPT_RULES = [
  (t) => /stall/i.test(t) && /reset/i.test(t),
  (t) => /^(stall[_ -]?(guard )?reset|score boost|tier[- ]gate (compliance )?score boost|boost score|reflex measured|fleet (unlock|reset|unblock)|session check pass|touch stall guard|subagent verified|additional high quality score step|verified agent load)\b/i.test(t),
  (t) => /^tier[- ]gate fix:/i.test(t),
  (t) => /^\/\/why:/i.test(t),
  (t) => /^passed tier[- ]?gate\s+(by|via)/i.test(t),
  (t) => /^re[- ]open window:/i.test(t),
  (t) => /^learned:\s*(tier.gate|score|window|boost|unlock|reset)/i.test(t),
  (t) => /\bstudy recorded\.?\s*$/i.test(t),
  (t) => /^(cmd|test|done)\s*=>\s*\S+$/i.test(t),
  (t) => t.length < 90 && /\b20\d\d-\d\d-\d\d\b/.test(t) && !/\b(because|why|when|how|rule|never|always|must|insight:?|unblock|unblocking)\b/i.test(t),
];

// ---- content (write-path.js:131) ----
function contentOf(input) {
  wkLap('ctx-producers: contentOf');
  try {
    const ti = input && typeof input === 'object' && input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : null;
    return String((ti && ti.content) || '');
  } catch (e) {
    return '';
  }
}

// ---- pace (tools/wkharness-guards-pace.ps1:17-29 stub) ----
function paceConstant() {
  wkLap('ctx-producers: paceConstant');
  return { ...PACE_NONE };
}

// ---- autorouteMode (tools/wkharness-guards-write.ps1:168) ----
function autorouteMode(env) {
  wkLap('ctx-producers: autorouteMode');
  try {
    const v = env && typeof env === 'object' ? env.WKHARNESS_CLAUDEMD_OPUS_AUTOROUTE : undefined;
    return v === '1' ? 'active' : 'shadow';
  } catch (e) {
    return 'shadow';
  }
}

// ---- Test-WkSkillStepIsReceipt (common-deletestepverify.ps1:16-34) ----
function isReceiptStep(text) {
  wkLap('ctx-producers: isReceiptStep');
  try {
    if (text === null || text === undefined) return true;
    const s = String(text).trim();
    if (s === '') return true;
    const t = s.replace(/^\d+\.\s*/, '');
    return RECEIPT_RULES.some((rule) => rule(t));
  } catch (e) {
    return true;
  }
}

// ---- skill store lookup (Get-WkSkillFullText, common-deletestepverify.ps1:36-80; -Depth 2 at :62) ----
function findSkillFile(roots, id, fsLike) {
  wkLap('ctx-producers: findSkillFile');
  const fsx = fsLike || fs;
  const target = String(id) + '.skill.json';
  function walk(dir, depth) {
    wkLap('ctx-producers: walk');
    let entries;
    try {
      entries = fsx.readdirSync(dir, { withFileTypes: true });
    } catch (e) {
      return null;
    }
    for (const ent of entries) {
      if (ent.isFile() && ent.name === target) return path.join(dir, ent.name);
    }
    if (depth < WALK_DEPTH) {
      for (const ent of entries) {
        if (ent.isDirectory()) {
          const hit = walk(path.join(dir, ent.name), depth + 1);
          if (hit) return hit;
        }
      }
    }
    return null;
  }
  for (const root of roots) {
    const hit = walk(String(root), 0);
    if (hit) return hit;
  }
  return null;
}

// Returns the steps of a skill joined by newline, or null when no file, bad JSON or no steps (ps1 :69-75).
function loadSkillText(roots, id, fsLike) {
  wkLap('ctx-producers: loadSkillText');
  try {
    const file = findSkillFile(roots, id, fsLike);
    if (!file) return null;
    const json = JSON.parse((fsLike || fs).readFileSync(file, 'utf8'));
    if (!json || !Array.isArray(json.steps) || json.steps.length === 0) return null;
    return json.steps.join('\n');
  } catch (e) {
    return null;
  }
}

// ---- deleteStepSibling(cmd) (Test-WkDeleteStepHasSibling, common-deletestepverify.ps1:82-177) ----
// Returns null when cmd is not a delete-step command. Otherwise { found, candidates, sibling? }.
function deleteStepSibling(cmd, roots, fsLike) {
  wkLap('ctx-producers: deleteStepSibling');
  try {
    const rootList = Array.isArray(roots) ? roots : [];
    const m = String(cmd === null || cmd === undefined ? '' : cmd).match(DELETE_STEP_RE);
    if (!m) return null;
    const skillId = m[1];
    const fragment = m[3];

    if (isReceiptStep(fragment)) {
      return { found: true, sibling: 'receipt step (owner 2026-09-17: delete on sight, no sibling needed)', candidates: [] };
    }
    if (REF_TIER_RE.test(skillId)) {
      return { found: true, sibling: skillId + ' (ref-tier: delete-defense minimized by owner directive 2026-09-14)', candidates: [] };
    }

    const selfText = loadSkillText(rootList, skillId, fsLike);
    if (selfText !== null) {
      const first = selfText.indexOf(fragment);
      if (first >= 0 && selfText.indexOf(fragment, first + 1) >= 0) {
        return { found: true, sibling: skillId + ' (duplicate step, same skill)', candidates: [] };
      }
    }

    let base = skillId;
    for (const suffix of SUFFIXES) {
      if (base.toLowerCase().endsWith(suffix)) {
        base = base.slice(0, base.length - suffix.length);
        break;
      }
    }
    const raw = [
      base + '-howto', base + '-ref', base + '-ref-t3', base + '-ref-t4-archive', base + '-ref-t5-archive',
      skillId + '-ref', skillId + '-ref-t3', skillId + '-ref-t4-archive', skillId + '-ref-t5-archive',
    ];
    const candidates = [];
    for (const c of raw) {
      const lc = c.toLowerCase();
      if (lc === skillId.toLowerCase()) continue;
      if (candidates.some((x) => x.toLowerCase() === lc)) continue;
      candidates.push(c);
    }

    for (const candidate of candidates) {
      const text = loadSkillText(rootList, candidate, fsLike);
      if (text !== null && text.indexOf(fragment) >= 0) {
        return { found: true, sibling: candidate, candidates };
      }
    }
    return { found: false, candidates };
  } catch (e) {
    return null;
  }
}

// ---- dietScore (tools/wkharness-common-dietscore.ps1 Get-WkDietScoreForRepo; claude-md-diet-score input) ----
// Only a dispatch pays for the read: Agent tool, or a Bash command that starts with Agent.cmd. The repo is the one of the
// session cwd (walk up to .git), not the harness repo. Cached by size+mtime inside diet-score.js. Unset when not a dispatch.
const AGENT_CMD_RE = /^\s*(?:[\w.~\\/:-]*[\\/])?Agent\.cmd\b/i;
function isDispatch(input) {
  wkLap('ctx-producers: isDispatch');
  const inp = input && typeof input === 'object' ? input : {};
  if (inp.tool_name === 'Agent') return true;
  const ti = inp.tool_input && typeof inp.tool_input === 'object' ? inp.tool_input : null;
  return inp.tool_name === 'Bash' && !!ti && AGENT_CMD_RE.test(String(ti.command || ''));
}
function dietCtx(input, fsLike) {
  wkLap('ctx-producers: dietCtx');
  try {
    if (!isDispatch(input)) return {};
    const root = require('./contract').findRepoRoot((input && input.cwd) || process.cwd());
    const d = require('./diet-score').forRepo(root, fsLike);
    if (!d) return { dietScore: null };
    return { dietScore: d.score, claudeMdLines: d.lines, dietBytes: d.bytes, dietBytesPerPoint: d.bytesPerPoint };
  } catch (e) {
    return {};
  }
}

// ---- merged producer ----
// opts: { roots: [dirs] (skill store roots, default none), resolve: model resolver for sessionCtx, fs: fsLike for skill reads }
function writePathCtx(input, env, fsLike, opts) {
  wkLap('ctx-producers: writePathCtx');
  const o = opts && typeof opts === 'object' ? opts : {};
  const inp = input && typeof input === 'object' ? input : {};
  const envObj = env && typeof env === 'object' ? env : {};
  let session = {};
  try {
    session = sessionCtx(inp, envObj, fsLike, o.resolve);
  } catch (e) {
    session = {};
  }
  return {
    ...session,
    content: contentOf(inp),
    pace: paceConstant(),
    autorouteMode: autorouteMode(envObj),
    deleteStepSibling: (cmd) => deleteStepSibling(cmd, o.roots, o.fs),
  };
}

module.exports = {
  writePathCtx,
  dietCtx,
  isDispatch,
  contentOf,
  paceConstant,
  autorouteMode,
  isReceiptStep,
  findSkillFile,
  loadSkillText,
  deleteStepSibling,
};
