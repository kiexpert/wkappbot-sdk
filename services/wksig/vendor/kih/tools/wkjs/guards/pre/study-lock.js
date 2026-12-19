'use strict';
// tools/wkjs/guards/pre/study-lock.js -- JavaScript port of the PowerShell 'study-lock' module (tools/wkharness-heart-v2.ps1,
// Register-WkH2Module -Name 'study-lock' -Priority 25, checker lines 517-576). Same decision order as the ps1:
//   1. only the write-capable tools count (the ps1 Decompose set: Edit, Write, Update, NotebookEdit, ...); a shell tool
//      is NOT ported (its write-target resolution lives in wkharness-decompose.ps1 / wkharness-write-target.ps1) and
//      is deferred (allow), which PARITY.md / REPORT.md names as the coverage gap.
//   2. for the target: a source file, or a path a CLAUDE.md/REFLEX.md rule names, is a lock target.
//   3. its required skills (inline refs + rule matches) with none required -> not locked.
//   4. currency: any stale id, or fewer than 3 valid skills (score >= 60) -> block.
//   5. reads: any required skill not read this session -> block.
// Parity: ctx.parity with ctx.caseState supplies readSkills and skillScores, the same values the oracle injects into
// $script:WkH2_MockReadSkills and Get-WkSkillBaseScore. Live: reads come from the transcript (reads.js), scores are
// unknown (100), global CLAUDE.md is included. Fail direction: a missing read source allows.
const os = require('os');
const path = require('path');
const { wkLap } = require('../../contract');
const rules = require('./study-lock/rules');
const reads = require('./study-lock/reads');

// Get-WkWriteTargets / _WkDecomp_WriteToolNames: the tools the ps1 marks write-capable.
const WRITE_TOOLS = ['Edit', 'Write', 'Update', 'NotebookEdit', 'write_to_file', 'replace_file_content', 'multi_replace_file_content'];

function lowerMap(obj) {
  wkLap('study-lock: lowerMap');
  const m = new Map();
  if (obj && typeof obj === 'object') for (const k of Object.keys(obj)) m.set(String(k).toLowerCase(), Number(obj[k]));
  return m;
}

// The one place parity and live differ: where the read set and the scores come from.
function lockState(ctx) {
  wkLap('study-lock: lockState');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    const readSet = new Set((Array.isArray(cs.readSkills) ? cs.readSkills : []).map((x) => String(x).toLowerCase()));
    return { parity: true, readSet, scores: lowerMap(cs.skillScores) };
  }
  return { parity: false, readSet: null, scores: new Map() };
}

// AN ABSENT SKILL IS NOT A REQUIRED READ (ROOT F 2026-11-06): live, every id scores the unknown 100, so a fixture string
// naming a skill read of the id x inside a selftest minted a required read of a skill that does not exist,
// and no read could ever pay it (stop_intent_coverage.py was unchangeable). The ps1 scores an absent skill -1 and never
// counts it. An id is dropped only when a skill store exists and none of its stores holds the id.
function skillStores(repoRoot) {
  wkLap('study-lock: skillStores');
  const fs = require('fs');
  return require('../common/skill-roots').storeDirs({ cwdRepo: String(repoRoot || '') });
}

function skillExists(dirs, repoRoot, id) {
  wkLap('study-lock: skillExists');
  const fs = require('fs');
  if (dirs.length === 0) return true;
  if (fs.existsSync(path.join(String(repoRoot || ''), '.claude', 'skills', id, 'SKILL.md'))) return true;
  return dirs.some((d) => fs.existsSync(path.join(d, id + '.skill.json')));
}

function unreadText(leaf, unread) {
  wkLap('study-lock: unreadText');
  const cmds = unread.map((id) => `    wkappbot skill read ${id}`).join('\n');
  return `Before editing ${leaf}, read its ${unread.length} UNREAD skill(s) -- then your edit goes through:\n${cmds}`;
}

function currencyText(leaf, agg) {
  wkLap('study-lock: currencyText');
  const low = agg.lowScoreIds.length ? ` low-score (<60): ${agg.lowScoreIds.join(', ')}.` : '';
  const set = ` Lock skills: ${agg.detail.map((d) => d.id + '=' + d.score).join(', ') || 'none'}.`;
  // A rule naming fewer than three skills can never reach 'need 3': a like cannot raise a count (owner 2026-11-12, haiku sector blocked).
  if (agg.allRequired.length < 3) {
    return `Before editing ${leaf}, its study-lock names only ${agg.allRequired.length} skill(s) (${agg.validCount} valid, need 3).${set} A like cannot raise that count: add skill ids to the harness:skill rule that matches this path (REFLEX.md or CLAUDE.md of its repo), then retry.`;
  }
  const fix = agg.lowScoreIds.map((id) => ` wkappbot skill edit ${id} --like "<verbatim step fragment>" --why "<six new words>"`).join(';');
  return `Before editing ${leaf}, refresh its study-lock skills (${agg.validCount} valid, need 3).${low}${set} Refresh the low ones:${fix || ' wkappbot skill edit <id>'}, then retry.`;
}

// DEFAULT-DENY CATCH-ALL (owner 2026-11-13, port of tools/wkharness-write-target/Test-WkUntrackedSourceEdit.ps1): a source that
// matches NO harness:skill rule used to edit freely here. Same scope as the ps1: not under .tmp/tmp/temp, not .md,one of the ps1 source
// extensions,a repo that uses harness locks (REFLEX.md or CLAUDE.md carries a ## harness:skill line), and not tracked by
// git. Not a git repo means nothing is tracked. A read error or a missing git allows (fail open, as this module does everywhere).
const UNTRACKED_EXT_RE = /\.(?:ps1|sh|cs|py|js|ts|go|rb|java|kt|rs|cpp|c|h|jsx|tsx)$/i;
const SCRATCH_DIR_RE = /(^|[/\\])(\.tmp|tmp|temp)([/\\]|$)/i;

function unregisteredText(leaf) {
  wkLap("study-lock: unregisteredText");
  return "[unregistered-source] \x27" + leaf + "\x27 has no harness:skill lock and is not tracked by git (default-deny: no lock, no edit). Register it first in REFLEX.md at the repo root -- a \x27## harness:skill <path regex>\x27 line followed by three \x27wkappbot skill read <id>\x27 lines -- or build it under .tmp/. -> wkappbot skill read harness-source-edit-requires-skill-lock";
}

function isUnregisteredSource(target, repoRoot) {
  wkLap("study-lock: isUnregisteredSource");
  try {
    const fs = require("fs");
    const t = String(target || "");
    let root = path.resolve(String(repoRoot || process.cwd()));
    // judge the file in its OWN repo: a target outside the session repo (a sibling SDK checkout) was
    // run through ls-files of the wrong repo and called untracked
    const abs = path.resolve(root, String(target || ""));
    if (path.relative(root, abs).startsWith("..")) {
      const top = require("child_process").spawnSync("git", ["-C", path.dirname(abs), "rev-parse", "--show-toplevel"], { encoding: "utf8", timeout: 4000 });
      if (top.status === 0 && String(top.stdout || "").trim()) root = path.resolve(String(top.stdout).trim());
    }
    const relRaw = path.relative(root, path.resolve(root, t)).split(path.sep).join("/");
    // scratch is judged inside the repo: a repo itself living under a tmp or .tmp parent is still a repo
    const scratchOf = relRaw.startsWith("..") ? t : relRaw;
    if (SCRATCH_DIR_RE.test(scratchOf) || /\.md$/i.test(t) || !UNTRACKED_EXT_RE.test(t) || !rules.isSourcePath(t)) return false;
    const governed =["REFLEX.md", "CLAUDE.md"].some((f) => {
      try { return /^## harness:skill /m.test(fs.readFileSync(path.join(root, f), "utf8")); } catch { return false; }
    });
    if (!governed) return false;
    const rel = path.relative(root, path.resolve(root, t)).split(path.sep).join("/");
    const r = require("child_process").spawnSync("git", ["-C", root, "ls-files", "--", rel], { encoding: "utf8", timeout: 4000 });
    if (r.error) return false;
    return !(r.status === 0 && String(r.stdout || "").trim());
  } catch { return false; }
}

// Returns {block, text}. Mirrors the ps1 checker one decision at a time.
function decide(ctx) {
  wkLap('study-lock: decide');
  const tool = String(ctx.toolName || '');
  const target = String(ctx.filePath || '');
  if (!WRITE_TOOLS.includes(tool) || !target) return { block: false, text: '' };
  const state = lockState(ctx);
  const agg = rules.aggregate({
    target,
    repoRoot: ctx.repoRoot,
    scores: state.scores,
    includeGlobal: !state.parity,
    globalClaudeMd: path.join(os.homedir(), '.claude', 'CLAUDE.md'),
  });
  const lockTarget = rules.isSourcePath(target) || agg.hasExplicit;
  // the ps1 heart module has no such rule (Test-WkUntrackedSourceEdit is a separate write guard), so parity mode stays as it was
  if (!state.parity && !agg.hasExplicit && agg.allRequired.length === 0 && isUnregisteredSource(target, ctx.repoRoot)) return { block: true, text: unregisteredText(path.basename(target)) };
  if (!lockTarget || agg.allRequired.length === 0) return { block: false, text: '' };
  const leaf = path.basename(target);
  // A scratch copy that only QUOTES a skill read inline matches no rule: three-skill currency cannot be asked of it, so the inline
  // reads alone are judged below (owner 2026-11-12: a sector was refused '1 valid, need 3' on a .tmp copy and no like could fix it).
  const inlineOnly = !agg.hasExplicit && agg.allRequired.length < 3;
  if (!inlineOnly && (agg.staleIds.length > 0 || agg.validCount < 3)) return { block: true, text: currencyText(leaf, agg) };
  const readSet = state.parity ? state.readSet : reads.sessionReadSet(ctx);
  if (readSet === null) return { block: false, text: '' };
  let unread = agg.allRequired.filter((id) => !readSet.has(id.toLowerCase()));
  if (!state.parity && unread.length) {
    const dirs = skillStores(ctx.repoRoot);
    unread = unread.filter((id) => skillExists(dirs, ctx.repoRoot, id));
  }
  if (unread.length) return { block: true, text: unreadText(leaf, unread) };
  return { block: false, text: '' };
}

module.exports = {
  name: 'study-lock',
  event: 'pre',
  tag: 'study-lock',
  order: 25,
  runAfterGrant: true, // the study lock still fires after an emergency-edit grant (owner 2026-11-13)
  check(ctx) {
    wkLap('study-lock: check');
    const d = decide(ctx);
    if (d.block) return { verdict: "deny", text: `[study-lock] ${d.text}` };
    return { verdict: "allow" };
  },
};
