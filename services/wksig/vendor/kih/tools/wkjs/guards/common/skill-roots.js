'use strict';
// tools/wkjs/guards/common/skill-roots.js -- the ONE resolver order every harness skill reader follows (owner order 2026-12-03,
// spec: wkappbot skill read skill-store-one-home-per-skill-spec step 3 RESOLVER ORDER). The core CLI resolves a skill id by
//   (1) the cwd repo skills/, (2) wkappbot-sdk skills/ (env WKAPPBOT_SDK_ROOT, else the sibling checkout beside the cwd repo),
//   (3) other sibling checkouts listed in WKAPPBOT_SKILL_REPOS;  FIRST HIT WINS.
// HQ (wkappbot.hq/skills) is a read-only CACHE: it is consulted only AFTER every home, never first, and never when a home holds the id.
// Before this module the readers disagreed (16 divergences: study-lock.js and forced-like.js read repo then HQ and never the SDK;
// reflex-pulse.js read one hard-coded Windows HQ only).
// FAIL OPEN: any throw yields an empty result, never a refusal.
const fs = require('fs');
const os = require('os');
const path = require('path');
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

// binaryHqSkills(env) -> the skills folder of the wkappbot.hq that sits beside the wkappbot binary on PATH (what Get-WkSkillStoreRoots.ps1 adds, WkHq.GetHqDir order), or ''.
// PATH scan only, no spawn; fail open to ''.
function binaryHqSkills(env) {
  wkLap('skill-roots: binaryHqSkills');
  try {
    const dirs = String(env.PATH || env.Path || '').split(process.platform === 'win32' ? ';' : ':').filter(Boolean);
    for (const d of dirs) {
      for (const n of ['wkappbot.exe', 'wkappbot.cmd', 'wkappbot']) {
        const f = path.join(d, n);
        if (!fs.existsSync(f)) continue;
        return path.join(path.dirname(fs.realpathSync(f)), 'wkappbot.hq', 'skills');
      }
    }
  } catch (_) { /* fail open */ }
  return '';
}

// resolverRoots({cwdRepo, env, home, exists}) -> [{dir, kind}] in resolver order; kind is cwd-repo | sdk | skill-repos | hq-cache.
function resolverRoots(o) {
  wkLap('skill-roots: resolverRoots');
  try {
    const opt = o || {};
    const env = opt.env || process.env;
    const home = opt.home || os.homedir();
    const exists = opt.exists || ((d) => { try { return fs.statSync(d).isDirectory(); } catch (_) { return false; } });
    const out = [];
    const seen = new Set();
    const add = (dir, kind) => {
      if (!dir) return;
      const k = path.resolve(String(dir));
      if (seen.has(k) || !exists(k)) return;
      seen.add(k);
      out.push({ dir: k, kind: kind });
    };
    const repo = opt.cwdRepo ? String(opt.cwdRepo) : '';
    if (repo) add(path.join(repo, 'skills'), 'cwd-repo');
    if (env.WKAPPBOT_SDK_ROOT) add(path.join(String(env.WKAPPBOT_SDK_ROOT), 'skills'), 'sdk');
    if (repo) add(path.join(path.dirname(repo), 'wkappbot-sdk', 'skills'), 'sdk');
    for (const e of String(env.WKAPPBOT_SKILL_REPOS || '').split(/;|:(?![\\/])/).map((s) => s.trim()).filter(Boolean)) add(path.join(e, 'skills'), 'skill-repos');
    if (env.WKAPPBOT_HQ) add(path.join(String(env.WKAPPBOT_HQ), 'skills'), 'hq-cache');
    add(binaryHqSkills(env), 'hq-cache');
    add(path.join(home, '.local', 'share', 'wkappbot', 'wkappbot.hq', 'skills'), 'hq-cache');
    add('/opt/wkappbot/wkappbot.hq/skills', 'hq-cache');
    return out;
  } catch (_) {
    return [];
  }
}

// resolveSkillFile(id, opts) -> {file, dir, kind} of the FIRST root holding <root>/<app>/<id>.skill.json (or <root>/<id>.skill.json), or null.
function resolveSkillFile(id, o) {
  wkLap('skill-roots: resolveSkillFile');
  try {
    if (!id) return null;
    const want = String(id) + '.skill.json';
    for (const r of resolverRoots(o)) {
      const flat = path.join(r.dir, want);
      if (fs.existsSync(flat)) return { file: flat, dir: r.dir, kind: r.kind };
      let ents = [];
      try { ents = fs.readdirSync(r.dir, { withFileTypes: true }); } catch (_) { ents = []; }
      for (const d of ents) {
        if (!d.isDirectory()) continue;
        const f = path.join(r.dir, d.name, want);
        if (fs.existsSync(f)) return { file: f, dir: r.dir, kind: r.kind };
      }
    }
    return null;
  } catch (_) {
    return null;
  }
}

// storeDirs(opts) -> every app folder under every resolver root, in resolver order (what a reader scans for an id).
function storeDirs(o) {
  wkLap('skill-roots: storeDirs');
  try {
    const dirs = [];
    for (const r of resolverRoots(o)) {
      try { for (const d of fs.readdirSync(r.dir, { withFileTypes: true })) if (d.isDirectory()) dirs.push(path.join(r.dir, d.name)); } catch (_) { /* absent store */ }
    }
    return dirs;
  } catch (_) {
    return [];
  }
}

module.exports = { resolverRoots, resolveSkillFile, storeDirs };
