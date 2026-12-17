'use strict';
// tools/wkjs/guards/post/study-lock-notice-guard.js -- the hub-facing post guard that prints the read-time study-lock notice.
// PR 3 of 3 of the notice port (spokesman 1211 order). It joins what already exists: rules.aggregate (PR 714 added source and note
// to every row), reads.sessionReadSet (the session skill reads), skill-roots + skill-score-cache (store files and base scores) and
// the pure text module study-lock-notice.js (PR 715). It fills the three facts the ps1 Get-WkAggregatedSkillLockRules adds to each
// detail row: the skill must EXIST in a store, STALE = the read source is more than 30 days newer than the skill file, and the
// ps1 VALID count = exists AND not stale AND not low. Mode in registry.json is shadow: the hub evaluates it, the ps1 post stays live.
// Fail-open: any throw returns allow with no text.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../contract');
const rules = require('../pre/study-lock/rules');
const reads = require('../pre/study-lock/reads');
const roots = require('../common/skill-roots');
const scoreCache = require('../common/skill-score-cache');
const notice = require('./study-lock-notice');

const FRESHNESS_THRESHOLD_DAYS = 30;   // ps1 $script:FRESHNESS_THRESHOLD_DAYS (tools/wkharness-common-skilllock.ps1 line 646)

// ps1 scores an absent skill -1 and never counts it; the aggregate here knows only ids, so each id is looked up in the stores.
function storeFileOf(id, repoRoot) {
  wkLap('study-lock-notice-guard: storeFileOf');
  const hit = roots.resolveSkillFile(id, { cwdRepo: String(repoRoot || '') });
  return hit ? hit.file : null;
}

// The store roots the ps1 scorer reads (Get-WkSkillStoreRoots): the resolver order of skill-roots.js, repo skills first, then the sdk sibling and the HQ copies.
function storeRootDirs(repoRoot) {
  wkLap('study-lock-notice-guard: storeRootDirs');
  try {
    // Get-WkSkillStoreRoots lists the repo, the sdk sibling, the env roots and the binary-side HQ; it has no home-directory or /opt fallback HQ copy,
    // and a copy there can hold older siblings of a skill, so those two fallbacks stay out of the score roots.
    const fallback = new Set([path.resolve(path.join(os.homedir(), '.local', 'share', 'wkappbot', 'wkappbot.hq', 'skills')), path.resolve('/opt/wkappbot/wkappbot.hq/skills')]);
    return roots.resolverRoots({ cwdRepo: String(repoRoot || '') }).filter((r) => !(r.kind === 'hq-cache' && fallback.has(r.dir))).map((r) => r.dir);
  } catch { return []; }
}

// A scores object with the one method rules.aggregate calls (get by lowercase id): the base score, computed on demand.
function lazyScores(repoRoot) {
  wkLap('study-lock-notice-guard: lazyScores');
  return {
    get(lowerId) {
      wkLap('study-lock-notice-guard: lazyScores.get');
      try { return scoreCache.baseScore(lowerId, { roots: storeRootDirs(repoRoot), repoRoot: String(repoRoot || '') }); } catch { return undefined; }
    }
  };
}

function mtimeMs(file) {
  wkLap('study-lock-notice-guard: mtimeMs');
  try { return fs.statSync(file).mtimeMs; } catch { return null; }
}

// The ps1 Get-WkAggregatedSkillLockRules contract for one read file: detail rows that exist, with Stale and Low, plus the counts.
function enrichedAggregate(filePath, repoRoot) {
  wkLap('study-lock-notice-guard: enrichedAggregate');
  const raw = rules.aggregate({
    target: filePath,
    repoRoot,
    scores: lazyScores(repoRoot),
    includeGlobal: true,
    globalClaudeMd: path.join(os.homedir(), '.claude', 'CLAUDE.md'),
  });
  const srcMs = mtimeMs(filePath);
  const detail = [];
  for (const d of raw.detail) {
    const file = storeFileOf(d.id, repoRoot);
    if (!file) continue;
    const skillMs = mtimeMs(file);
    const stale = srcMs !== null && skillMs !== null && ((srcMs - skillMs) / 86400000) > FRESHNESS_THRESHOLD_DAYS;
    detail.push(Object.assign({}, d, { stale, skillMtimeMs: skillMs }));
  }
  return {
    detail,
    allRequired: detail.map((d) => d.id),
    validCount: detail.filter((d) => !d.stale && !d.low).length,
    staleIds: detail.filter((d) => d.stale).map((d) => d.id),
    lowScoreIds: detail.filter((d) => d.low).map((d) => d.id),
    notes: Array.isArray(raw.notes) ? raw.notes : [],
  };
}

function todayLocal() {
  wkLap('study-lock-notice-guard: todayLocal');
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
}

function fileInfoOf(filePath) {
  wkLap('study-lock-notice-guard: fileInfoOf');
  try {
    const st = fs.statSync(filePath);
    if (!st.isFile()) return { exists: false, lineCount: 0, mtimeMs: null };
    return { exists: true, lineCount: notice.countLines(fs.readFileSync(filePath, 'utf8')), mtimeMs: st.mtimeMs };
  } catch { return { exists: false, lineCount: 0, mtimeMs: null }; }
}

// The repo whose skills the scorer reads. The ps1 (Get-WkSkillStoreRoots) takes it from git in the hook's own cwd, so walk up from the payload cwd
// to the first .git; fall back to the hub's repo root when the payload has no cwd.
function hookRepoOf(ctx) {
  wkLap('study-lock-notice-guard: hookRepoOf');
  try {
    let d = path.resolve(String((ctx && ctx.input && ctx.input.cwd) || (ctx && ctx.cwd) || ''));
    for (let i = 0; i < 64 && d; i++) {
      if (fs.existsSync(path.join(d, '.git'))) return d;
      const p = path.dirname(d);
      if (p === d) break;
      d = p;
    }
  } catch { /* fall through to the hub repo root */ }
  return String((ctx && ctx.repoRoot) || process.cwd());
}

// The notice for one hook payload, as an array of lines. Exposed so the parity run can call it without the hub.
function noticeLines(ctx) {
  wkLap('study-lock-notice-guard: noticeLines');
  let cache = null;
  const aggOf = (filePath) => {
    if (!cache || cache.file !== filePath) cache = { file: filePath, agg: enrichedAggregate(filePath, hookRepoOf(ctx)) };
    return cache.agg;
  };
  return notice.buildNotice(ctx.toolName, ctx.toolInput, ctx.command, {
    aggregate: aggOf,
    readIds: () => { const s = reads.sessionReadSet(ctx); return s === null ? [] : Array.from(s); },
    isUnguarded: (filePath) => rules.isSourcePath(filePath) && aggOf(filePath).allRequired.length === 0,
    repoRoot: (filePath) => fileRepoOf(filePath, ctx),
    fileInfo: fileInfoOf,
    today: todayLocal,
    selftestEnv: process.env.wkharness_SELFTEST === '1',
  });
}

// The repo the read file lives in (ps1 Get-WkFileRepoRoot); '' when the file is in no repo.
function fileRepoOf(filePath, ctx) {
  wkLap('study-lock-notice-guard: fileRepoOf');
  const r = rules.fileRepoRoot(path.resolve(String((ctx && ctx.repoRoot) || process.cwd()), String(filePath)));
  return r || '';
}

module.exports = {
  storeRootDirs,
  name: 'study-lock-notice',
  event: 'post',
  tag: 'study-lock-notice',
  order: 45,
  noticeLines,
  enrichedAggregate,
  check(ctx) {
    wkLap('study-lock-notice-guard: check');
    try {
      const lines = noticeLines(ctx);
      if (lines.length === 0) return { verdict: 'allow' };
      return { verdict: 'context', text: lines.join('\n') };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
};
