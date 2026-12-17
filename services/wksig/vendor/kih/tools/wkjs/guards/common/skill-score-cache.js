'use strict';
// skill-score-cache.js -- the cache layer over ./skill-score.js and the public API: structScore, baseScore.
// CACHE: the STRUCT part is stored as a JSON file under os.tmpdir() (override WK_SKILL_SCORE_CACHE). Each entry
// records every path its computation probed (stat signature: size + mtime, or null when absent) and is valid only
// while all of them still match. DECAY is never cached: baseScore reads the clock and the skill mtime on every call.
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const core = require('./skill-score');

let wkLap = function () {};
try {
  const c = require('../../contract');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) {}

const CACHE_VERSION = 2;
const CACHE_DIR = process.env.WK_SKILL_SCORE_CACHE || path.join(os.tmpdir(), 'wk-skill-score-cache');

function statSig(p) {
  wkLap('skill-score-cache: statSig');
  try {
    const st = fs.statSync(p);
    return { size: st.size, mtimeMs: st.mtimeMs, dir: st.isDirectory() };
  } catch (_) {
    return null;
  }
}
function sigEqual(a, b) {
  wkLap('skill-score-cache: sigEqual');
  if (a === null || b === null) return a === b;
  return a.size === b.size && a.mtimeMs === b.mtimeMs && a.dir === b.dir;
}
function cacheKey(id, o) {
  wkLap('skill-score-cache: cacheKey');
  return JSON.stringify({ v: CACHE_VERSION, id, roots: o.roots, repo: o.repoRoot, noise: process.env.WK_NOISE_SCORE === '1' });
}
function depsValid(deps) {
  wkLap('skill-score-cache: depsValid');
  for (const [p, sig] of deps) {
    if (!sigEqual(sig, statSig(p))) return false;
  }
  return true;
}
function readEntry(file, key) {
  wkLap('skill-score-cache: readEntry');
  try {
    const c = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (c && c.key === key && Array.isArray(c.deps) && depsValid(c.deps)) return c;
  } catch (_) {}
  return null;
}
function writeEntry(file, key, value, ctx) {
  wkLap('skill-score-cache: writeEntry');
  try {
    fs.mkdirSync(CACHE_DIR, { recursive: true });
    const body = JSON.stringify({ key, value, deps: [...ctx.deps.entries()] });
    const tmp = file + '.' + process.pid + '.tmp';
    fs.writeFileSync(tmp, body);
    fs.renameSync(tmp, file);
  } catch (_) {}
}

// Cached STRUCT score (no decay). Returns the same number as Get-WkSkillStructScore.
function structScore(id, opts) {
  wkLap('skill-score-cache: structScore');
  const o = core.normOpts(opts);
  const key = cacheKey(id, o);
  const file = path.join(CACHE_DIR, crypto.createHash('sha1').update(key).digest('hex') + '.json');
  const hit = readEntry(file, key);
  if (hit) return hit.value;
  const ctx = core.newCtx();
  const value = core.structCore(ctx, o, id, false);
  writeEntry(file, key, value, ctx);
  return value;
}

// Get-WkSkillBaseScore: struct decayed by the skill's own age. Decay is recomputed on every call.
function baseScore(id, opts) {
  wkLap('skill-score-cache: baseScore');
  const o = core.normOpts(opts);
  const struct = structScore(id, o);
  try {
    const mt = core.fileMtime(id, o);
    if (mt === null) return struct;
    const ageDays = (Date.now() - mt) / 86400000;
    if (ageDays <= 0) return struct;
    return core.roundEven(struct * Math.pow(0.99, ageDays));
  } catch (_) {
    return struct;
  }
}

module.exports = { structScore, baseScore, CACHE_DIR };
