'use strict';
// skill-score.js -- node port of Get-WkSkillStructScore (tools/wkharness-common-skilllock.ps1), CORE ONLY: no cache.
// Spec: .tmp/score/spec.txt. Cache layer and public API: ./skill-score-cache.js (structScore, baseScore).
// Every probed path is recorded in ctx.deps, so the cache layer can validate its entries by size+mtime.
const fs = require('fs');
const path = require('path');

let wkLap = function () {};
try {
  const c = require('../../contract');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) {}

const NOISE_MARKERS = ['//why:', 'Stall reset', 'MISREAD', 'ARTIFACTS READY', 'awaiting its results', 'Reflex measured'];

// PowerShell [Math]::Round = MidpointRounding.ToEven.
function roundEven(x) {
  wkLap('skill-score: roundEven');
  const f = Math.floor(x);
  const d = x - f;
  if (d > 0.5) return f + 1;
  if (d < 0.5) return f;
  return f % 2 === 0 ? f : f + 1;
}
function roundEvenDigits(x, digits) {
  wkLap('skill-score: roundEvenDigits');
  const m = Math.pow(10, digits);
  return roundEven(x * m) / m;
}
function clamp0to100(x) {
  wkLap('skill-score: clamp0to100');
  return Math.max(0, Math.min(100, x));
}

// ---- tracked filesystem: every probe is recorded so a cache entry can be validated later --------------------------
function statSig(p) {
  wkLap('skill-score: statSig');
  try {
    const st = fs.statSync(p);
    return { size: st.size, mtimeMs: st.mtimeMs, dir: st.isDirectory() };
  } catch (_) {
    return null;
  }
}
function newCtx() {
  wkLap('skill-score: newCtx');
  return { deps: new Map(), listings: new Map(), json: new Map() };
}
function touch(ctx, p) {
  wkLap('skill-score: touch');
  if (ctx.deps.has(p)) return ctx.deps.get(p);
  const sig = statSig(p);
  ctx.deps.set(p, sig);
  return sig;
}
function isFileAt(ctx, p) {
  wkLap('skill-score: isFileAt');
  const sig = touch(ctx, p);
  return !!sig && !sig.dir;
}
// Directory entries in RAW readdir order (opendir, not readdir): .NET Get-ChildItem enumerates in this order too,
// and duplicate skill ids (same id in two app folders) resolve to whichever copy comes first in it.
function listDir(ctx, dir) {
  wkLap('skill-score: listDir');
  if (ctx.listings.has(dir)) return ctx.listings.get(dir);
  touch(ctx, dir);
  const out = [];
  try {
    const d = fs.opendirSync(dir);
    let e;
    while ((e = d.readSync()) !== null) {
      let isDir = e.isDirectory();
      if (!isDir && e.isSymbolicLink()) {
        const s = statSig(path.join(dir, e.name));
        isDir = !!s && s.dir;
      }
      out.push({ name: e.name, isDir });
    }
    d.closeSync();
  } catch (_) {}
  ctx.listings.set(dir, out);
  return out;
}
// Mirrors Get-ChildItem -LiteralPath <root> -Filter <name> -Recurse -Depth 2: depth-first, readdir order.
function findInRoot(ctx, root, fileName) {
  wkLap('skill-score: findInRoot');
  if (!root) return null;
  const walk = (dir, depth) => {
    for (const e of listDir(ctx, dir)) {
      const p = path.join(dir, e.name);
      if (!e.isDir) {
        if (e.name === fileName && isFileAt(ctx, p)) return p;
      } else if (depth < 2) {
        const hit = walk(p, depth + 1);
        if (hit) return hit;
      }
    }
    return null;
  };
  return walk(root, 0);
}
function findSkillFile(ctx, o, id) {
  wkLap('skill-score: findSkillFile');
  const skillRoots = require('./skill-roots');
  const cwdRepo = o.repoRoot || undefined;
  const want = id + '.skill.json';
  for (const r of skillRoots.resolverRoots({ cwdRepo: cwdRepo })) {
    touch(ctx, path.join(r.dir, want));
    for (const e of listDir(ctx, r.dir)) {
      if (e.isDir) touch(ctx, path.join(r.dir, e.name, want));
    }
  }
  const hit = skillRoots.resolveSkillFile(id, { cwdRepo: cwdRepo });
  if (hit) return hit.file;
  for (const r of o.roots) {
    const f = findInRoot(ctx, r, want);
    if (f) return f;
  }
  return null;
}
function readJson(ctx, p) {
  wkLap('skill-score: readJson');
  if (ctx.json.has(p)) return ctx.json.get(p);
  touch(ctx, p);
  let v = null;
  try {
    const raw = fs.readFileSync(p, 'utf8').replace(/^﻿/, '');
    v = JSON.parse(raw);
  } catch (e) {
    v = { __error: true };
  }
  ctx.json.set(p, v);
  return v;
}

// ---- helpers mirroring PowerShell semantics ----------------------------------------------------------------------
function stepsOf(skill) {
  wkLap('skill-score: stepsOf');
  if (!skill || skill.steps === undefined || skill.steps === null) return [];
  return Array.isArray(skill.steps) ? skill.steps : [skill.steps];
}
function distinctStepCount(steps) {
  wkLap('skill-score: distinctStepCount');
  const seen = new Set();
  for (const s of steps) {
    if (s === null || s === undefined) continue;
    seen.add(String(s).trim().replace(/\s+/g, ' ').toLowerCase());
  }
  return seen.size;
}
function noisePenalty(id, steps) {
  wkLap('skill-score: noisePenalty');
  if (process.env.WK_NOISE_SCORE !== '1') return 0;
  if (/-ref(?:-t\d+)?$/i.test(id)) return 0;
  const all = steps.filter((s) => s !== null && s !== undefined);
  if (all.length === 0) return 0;
  let noisy = 0;
  for (const s of all) {
    const t = String(s);
    if (NOISE_MARKERS.some((m) => t.indexOf(m) >= 0)) noisy++;
  }
  const ratio = roundEvenDigits(noisy / all.length, 3);
  return Math.min(40, roundEven(ratio * 80));
}
function sizeHealth(stepCount) {
  wkLap('skill-score: sizeHealth');
  if (stepCount <= 20) return 100;
  return roundEven((100.0 * 20.0) / stepCount);
}

// Trailing-newline-aware version of PowerShell's "\s*//why:.*$" (.NET $ also matches before a final newline).
const WHY_TAIL = /\s*\/\/why:.*(?=\n?$)/i;

function lengthFactor(ctx, o, id, steps) {
  wkLap('skill-score: lengthFactor');
  if (!id || !String(id).trim()) return { Factor: 1.0, Bonus: 0, FakePenalty: 0 };
  if (/-ref(?:-t\d+)?$/i.test(id)) return { Factor: 1.0, Bonus: 0, FakePenalty: 0 };

  const texts = steps.map((s) => String(s).replace(WHY_TAIL, ''));

  // 1. base length factor
  let lenFactor = 1.0;
  if (/-howto$/i.test(id)) {
    const long = texts.filter((t) => t.length > 1500).length;
    lenFactor = Math.max(0.9, 1.0 - 0.02 * long);
  } else {
    const longCore = texts.filter((t) => t.length > 27000).length;
    let total = 0;
    for (const t of texts) total += t.length;
    const over = Math.max(0.0, (total - 8000) / 8000.0);
    lenFactor = Math.max(0.75, 1.0 - 0.05 * longCore - 0.15 * over);
  }

  // 2. tier-purpose penalty
  let purpose = 0.0;
  let hasHowtoSibling = false;
  if (!/-howto$/i.test(id) && !/-ref/i.test(id)) {
    const sibRoots = [];
    if (o.repoRoot) sibRoots.push(path.join(o.repoRoot, 'skills'));
    for (const r of o.roots) sibRoots.push(r);
    for (const sr of sibRoots) {
      if (isFileAt(ctx, path.join(sr, id + '-howto.skill.json'))) { hasHowtoSibling = true; break; }
    }
  }
  for (const txt of texts) {
    const t = txt.trim();
    if (/-howto$/i.test(id)) {
      if (/^(?:INCIDENT|RESULT)\b/i.test(t)) purpose += 0.03;
    } else {
      if (/^(?:INCIDENT|MEASURED|RESULT|\d{4}-\d{2}-\d{2})\b/i.test(t)) purpose += 0.03;
      if (hasHowtoSibling && /^\s*TODO:/i.test(t)) purpose += 0.03;
    }
  }
  const combined = Math.max(0.75, lenFactor - purpose);

  // 3. bonus and fake-link penalty
  let bonus = 0;
  let fake = 0;
  const targetIndex = new Map();
  for (const raw of steps) {
    const stepStr = String(raw);
    if (/\/\/why:/i.test(stepStr)) bonus += 1;
    const t = stepStr.replace(WHY_TAIL, '').trim();
    if (!/-howto$/i.test(id) && t.length < 600) {
      if (/wkappbot\s+skill\s+read\s+[A-Za-z0-9_.-]+-howto\s+--keep\b/i.test(t)) bonus += 1;
    }
    const linkRe = /wkappbot\s+skill\s+read\s+([A-Za-z0-9_.-]+)\s+--keep\s+(?:'([^']+)'|"([^"]+)"|(\S+))/gi;
    let lm;
    while ((lm = linkRe.exec(t)) !== null) {
      const targetId = lm[1];
      const phrase = lm[2] !== undefined ? lm[2] : (lm[3] !== undefined ? lm[3] : lm[4]);
      if (!targetIndex.has(targetId)) {
        let tSteps = null;
        const linkRoots = [];
        if (o.repoRoot) linkRoots.push(path.join(o.repoRoot, 'skills'));
        for (const r of o.roots) linkRoots.push(r);
        for (const r of linkRoots) {
          const cp = path.join(r, targetId + '.skill.json');
          if (isFileAt(ctx, cp)) {
            const j = readJson(ctx, cp);
            if (j && !j.__error && j.steps && (!Array.isArray(j.steps) || j.steps.length > 0)) {
              tSteps = stepsOf(j);
              break;
            }
          }
        }
        targetIndex.set(targetId, tSteps);
      }
      const tSteps = targetIndex.get(targetId);
      if (tSteps !== null && phrase) {
        const found = tSteps.some((ts) => String(ts).includes(phrase));
        if (found) bonus += 1; else fake += 3;
      } else {
        fake += 3;
      }
    }
  }
  return { Factor: combined, Bonus: Math.min(10, bonus), FakePenalty: fake };
}

function structCore(ctx, o, id, ownSize) {
  wkLap('skill-score: structCore');
  if (!id || !String(id).trim()) return 44.44;
  const isSatellite = /-(?:howto|ref)(?:-t\d+)?$/i.test(id);
  if (!o.roots || o.roots.length === 0) return 44.44;
  try {
    const skillFile = findSkillFile(ctx, o, id);
    if (!skillFile) return -1;
    const skill = readJson(ctx, skillFile);
    if (skill && skill.__error) return 100;
    const steps = stepsOf(skill);
    const stepCount = steps.length > 0 ? distinctStepCount(steps) : 0;
    const noise = noisePenalty(id, steps);
    const lf = lengthFactor(ctx, o, id, steps);
    const lenF = lf.Factor;
    const bonus = lf.Bonus;
    const fake = lf.FakePenalty;

    if (noise > 0 && stepCount <= 10) return clamp0to100(roundEven((100 - noise) * lenF) + bonus - fake);
    if (stepCount <= 10) return clamp0to100(roundEven(100 * lenF) + bonus - fake);

    if (isSatellite) {
      const sat = ownSize ? sizeHealth(stepCount) : coreBasis(ctx, o, id, stepCount);
      return clamp0to100(roundEven(sat * lenF) + bonus - fake);
    }

    let score = 0;
    const howtoName = id + '-howto';
    const refName = id + '-ref';
    for (const r of o.roots) {
      if (score >= 80) break;
      if (((score & 40) === 0) && findInRoot(ctx, r, howtoName + '.skill.json')) {
        score += siblingBonus(ctx, o, howtoName);
      }
      if (!(((score & 40) !== 0) && score >= 80) && findInRoot(ctx, r, refName + '.skill.json')) {
        score += siblingBonus(ctx, o, refName);
      }
    }
    const lower = (x) => String(x).toLowerCase();
    const hasNav = steps.some((s) => lower(s).includes(lower(howtoName)) || lower(s).includes(lower(refName)));
    if (hasNav) score += 20;
    score = Math.min(score, 100);
    score = roundEven((score * 20.0) / Math.max(20, stepCount));

    const reflex = reflexBonusFor(ctx, skillFile, id);
    return clamp0to100(roundEven((clamp0to100(score + reflex) - noise) * lenF) + bonus - fake);
  } catch (_) {
    return 100;
  }
}
function coreBasis(ctx, o, id, stepCount) {
  wkLap('skill-score: coreBasis');
  const core = id.replace(/-(howto|ref)(?:-t\d+)?$/i, '');
  const cs = structCore(ctx, o, core, false);
  if (cs >= 0) return cs;
  return sizeHealth(stepCount);
}
function siblingBonus(ctx, o, sibId) {
  wkLap('skill-score: siblingBonus');
  const h = structCore(ctx, o, sibId, true);
  return roundEven((40 * h) / 100.0);
}
function reflexBonusFor(ctx, skillFile, id) {
  wkLap('skill-score: reflexBonusFor');
  try {
    let skillsBase = path.dirname(skillFile);
    if (path.basename(skillsBase).toLowerCase() !== 'skills') skillsBase = path.dirname(skillsBase);
    const reflexPath = path.join(path.dirname(skillsBase), '.wkharness', 'reflex-grades.json');
    if (!isFileAt(ctx, reflexPath)) return 0;
    const grades = readJson(ctx, reflexPath);
    if (!grades || grades.__error || !grades[id]) return 0;
    const g = roundEven(Number(grades[id].grade) || 0);
    return roundEven((g / 100) * 5);
  } catch (_) {
    return 0;
  }
}

function normOpts(opts) {
  wkLap('skill-score: normOpts');
  const o = opts || {};
  const repoRoot = o.repoRoot !== undefined ? o.repoRoot : findRepoRoot(process.cwd());
  let roots = o.roots;
  if (!roots) {
    roots = [];
    if (repoRoot && fs.existsSync(path.join(repoRoot, 'skills'))) roots.push(path.join(repoRoot, 'skills'));
  }
  return { roots: roots.filter((r) => r), repoRoot: repoRoot || null };
}
function findRepoRoot(start) {
  wkLap('skill-score: findRepoRoot');
  let d = path.resolve(start);
  for (let i = 0; i < 64; i++) {
    if (fs.existsSync(path.join(d, '.git'))) return d;
    const p = path.dirname(d);
    if (p === d) break;
    d = p;
  }
  return null;
}

// FIRST hit in root order, as the ps1 Get-WkSkillFileMtime since 2026-12-03 (skill-store-one-home-per-skill-spec step 3): per root the skill json
// (depth 2), else <root>/<id>/SKILL.md; the newest-copy rule is retired. Not cached (decay needs it fresh).
function fileMtime(id, o) {
  wkLap('skill-score: fileMtime');
  const ctx = newCtx();
  for (const r of o.roots) {
    const f = findInRoot(ctx, r, id + '.skill.json');
    const md = path.join(r, id, 'SKILL.md');
    const hit = f || (statSig(md) ? md : null);
    if (hit) return fs.statSync(hit).mtimeMs;
  }
  return null;
}

module.exports = {
  roundEven,
  normOpts,
  newCtx,
  structCore,
  fileMtime,
  _internal: { roundEven, lengthFactor, noisePenalty, distinctStepCount },
};
