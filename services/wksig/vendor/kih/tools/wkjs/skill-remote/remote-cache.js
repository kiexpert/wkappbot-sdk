'use strict';
// wkappbot skill read skill-store-one-home-per-skill-spec  # Usage: resolver step 3 reads WKAPPBOT_SKILL_REPOS folders; this fills one with remote-only skills
// wkappbot skill read proto-to-live-wiring  # Impl: module + registry row, selftest beside it
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: remote-cache.selftest.js, incl. the read-only refusal
// tools/wkjs/skill-remote/remote-cache.js -- remote-only skills (owner order 2026-11-13: "can a skill in a repo that is reachable but NOT cloned
// be cached and handled? no write permission -> read-only"). No full clone: list the reachable repos, take only skills/**/*.skill.json blobs,
// keep them under ~/.wkharness/skill-remote-cache/OWNER/REPO/skills/<same path>, keyed by blob sha (an unchanged sha is never fetched again),
// and record the push probe in OWNER/REPO/.meta.json. The CLI resolver already reads every folder named in WKAPPBOT_SKILL_REPOS (spec step 4),
// so `env` prints that value and search/read need no other change. Same road as bin/wkhippo-lib/wkhippo_reflex_history.py: gh api, fail open.
// Zero npm dependencies. The network is a PROVIDER ({api(path)} returning parsed JSON), so the selftest runs on fixtures.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync } = require('child_process');
const { wkLap } = require('../contract');

const ID_RE = /^[A-Za-z0-9._-]+$/;
const SKILL_PATH_RE = /^skills\/(?:[A-Za-z0-9._-]+\/)*[A-Za-z0-9._-]+\.skill\.json$/;

function cacheHome(env) {
  wkLap('remote-cache: cacheHome');
  const e = env || process.env;
  return e.WK_SKILL_REMOTE_HOME || path.join(e.HOME || e.USERPROFILE || os.homedir(), '.wkharness', 'skill-remote-cache');
}

function repoDir(home, full) {
  wkLap('remote-cache: repoDir');
  const m = /^([A-Za-z0-9._-]+)\/([A-Za-z0-9._-]+)$/.exec(String(full || ''));
  if (!m || /^\.+$/.test(m[1]) || /^\.+$/.test(m[2])) return null;
  return path.join(home, m[1], m[2]);
}

// The production provider: `gh api PATH` -> parsed JSON. Throws on any failure; callers fail open.
function ghProvider() {
  wkLap('remote-cache: ghProvider');
  return {
    api(p) {
      wkLap('remote-cache: ghProvider.api');
      const fake = process.env.WK_SKILL_REMOTE_GH_SCRIPT; const opts = { encoding: 'utf8', timeout: 15000, maxBuffer: 32 * 1024 * 1024, stdio: ['ignore', 'pipe', 'ignore'] }; const out = fake ? execFileSync(process.execPath, [fake, 'api', p], opts) : execFileSync('gh', ['api', p], opts);
      return JSON.parse(out);
    },
  };
}

// Reachable repos: the account's repos (gh api user/repos) plus the explicit WKAPPBOT_SKILL_REMOTE_REPOS list. Each row {full, push}.
function listReachable(provider, env) {
  wkLap('remote-cache: listReachable');
  const e = env || process.env;
  const rows = new Map();
  try {
    const arr = provider.api('user/repos?per_page=100&affiliation=owner,collaborator,organization_member');
    for (const r of Array.isArray(arr) ? arr : []) {
      if (r && repoDir('x', r.full_name)) rows.set(r.full_name, { full: r.full_name, push: !!(r.permissions && r.permissions.push) });
    }
  } catch (_) { /* a token scoped to chosen repos answers 403 here: the explicit list below still works */ }
  for (const f of String(e.WKAPPBOT_SKILL_REMOTE_REPOS || '').split(/[;,]/)) {
    const full = f.trim();
    if (full && repoDir('x', full) && !rows.has(full)) rows.set(full, { full, push: null });
  }
  return Array.from(rows.values());
}

function readMeta(dir) {
  wkLap('remote-cache: readMeta');
  try { return JSON.parse(fs.readFileSync(path.join(dir, '.meta.json'), 'utf8')); } catch (_) { return { blobs: {} }; }
}

function writeAtomic(file, text) {
  wkLap('remote-cache: writeAtomic');
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = file + '.tmp' + process.pid;
  fs.writeFileSync(tmp, text);
  fs.renameSync(tmp, file);
}

// Sync one repo: tree listing, only changed skill blobs fetched, stale cached files removed, push probe recorded.
// Returns {full, push, fetched, kept, removed, total}; throws only on the tree listing (the caller decides).
function syncRepo(provider, full, opts) {
  wkLap('remote-cache: syncRepo');
  const o = opts || {};
  const home = o.home || cacheHome();
  const dir = repoDir(home, full);
  if (!dir) throw new Error('bad repo name: ' + full);
  const old = readMeta(dir).blobs || {};
  const tree = provider.api('repos/' + full + '/git/trees/HEAD?recursive=1');
  const want = {};
  for (const n of (tree && tree.tree) || []) {
    if (n && n.type === 'blob' && SKILL_PATH_RE.test(String(n.path || '')) && !String(n.path).includes('..')) want[n.path] = n.sha;
  }
  let fetched = 0; let kept = 0; let removed = 0;
  const next = {};
  for (const p of Object.keys(want)) {
    const file = path.join(dir, p);
    if (old[p] === want[p] && fs.existsSync(file)) { next[p] = want[p]; kept++; continue; }
    try {
      const b = provider.api('repos/' + full + '/git/blobs/' + want[p]);
      const text = Buffer.from(String((b && b.content) || ''), (b && b.encoding) === 'base64' ? 'base64' : 'utf8').toString('utf8');
      JSON.parse(text); // a skill file that is not JSON is never cached
      writeAtomic(file, text);
      next[p] = want[p]; fetched++;
    } catch (_) { /* one bad blob never fails the repo */ }
  }
  for (const p of Object.keys(old)) {
    if (!next[p]) { try { fs.unlinkSync(path.join(dir, p)); removed++; } catch (_) { /* gone already */ } }
  }
  let push = o.push;
  if (push === null || push === undefined) {
    try { const r = provider.api('repos/' + full); push = !!(r && r.permissions && r.permissions.push); } catch (_) { push = false; }
  }
  writeAtomic(path.join(dir, '.meta.json'), JSON.stringify({ full, push: !!push, fetchedAt: new Date().toISOString(), blobs: next }, null, 1));
  return { full, push: !!push, fetched, kept, removed, total: Object.keys(next).length };
}

// Sync every reachable repo that is not already a local checkout (skipNames = folder names of local checkouts). Never throws.
function syncAll(provider, opts) {
  wkLap('remote-cache: syncAll');
  const o = opts || {};
  const skip = new Set((o.skipNames || []).map((s) => String(s).toLowerCase()));
  const only = o.only && o.only.length ? new Set(o.only) : null;
  const out = [];
  for (const r of listReachable(provider, o.env)) {
    if (only && !only.has(r.full)) continue;
    if (skip.has(r.full.split('/')[1].toLowerCase())) { out.push({ full: r.full, skipped: 'cloned' }); continue; }
    try { out.push(syncRepo(provider, r.full, { home: o.home, push: r.push })); } catch (e) { out.push({ full: r.full, error: String((e && e.message) || e).slice(0, 120) }); }
  }
  return out;
}

// Cached repo folders (each carries skills/), the value WKAPPBOT_SKILL_REPOS takes.
function cacheRepoDirs(home) {
  wkLap('remote-cache: cacheRepoDirs');
  const out = [];
  try {
    for (const ow of fs.readdirSync(home)) {
      for (const rp of fs.readdirSync(path.join(home, ow))) {
        const d = path.join(home, ow, rp);
        if (fs.existsSync(path.join(d, 'skills'))) out.push(d);
      }
    }
  } catch (_) { /* no cache yet */ }
  return out.sort();
}

function envValue(home, existing) {
  wkLap('remote-cache: envValue');
  const parts = String(existing || '').split(/[;,]/).map((s) => s.trim()).filter(Boolean);
  for (const d of cacheRepoDirs(home)) if (!parts.includes(d)) parts.push(d);
  return parts.join(path.delimiter);
}

function findSkillFile(skillsDir, id) {
  wkLap('remote-cache: findSkillFile');
  try {
    for (const ent of fs.readdirSync(skillsDir, { withFileTypes: true })) {
      const p = path.join(skillsDir, ent.name);
      if (ent.isDirectory()) { const f = findSkillFile(p, id); if (f) return f; } else if (ent.name === id + '.skill.json') return p;
    }
  } catch (_) { /* unreadable folder */ }
  return null;
}

// Verdict for `skill edit ID`: null = the edit may go on (a local home has the id, or no cache holds it); else the refusal text.
// localSkillDirs = the skills/ folders the resolver reads before the cache (cwd repo, sibling checkouts). A local home always wins.
function editVerdict(id, opts) {
  wkLap('remote-cache: editVerdict');
  const o = opts || {};
  if (!ID_RE.test(String(id || ''))) return null;
  for (const d of o.localSkillDirs || []) if (findSkillFile(d, id)) return null;
  const home = o.home || cacheHome();
  for (const d of cacheRepoDirs(home)) {
    if (!findSkillFile(path.join(d, 'skills'), id)) continue;
    const meta = readMeta(d);
    const full = meta.full || path.basename(path.dirname(d)) + '/' + path.basename(d);
    if (!meta.push) return 'read-only: no push permission on ' + full;
    return 'remote-only: ' + id + ' is cached from ' + full + ' (a read cache, never a write target); clone ' + full + ' to edit it';
  }
  return null;
}

const USAGE = 'usage: node remote-cache.js sync [--repo OWNER/REPO]... | sync --list (or --dry-run, read-only) | list | env | --help\n  sync     fetch skills/**/*.skill.json of every reachable repo into ~/.wkharness/skill-remote-cache/OWNER/REPO (a read cache, never a write target)\n  sync --list   print each reachable repo, its push permission and whether it is cached; writes nothing\n  list     print the reachable repos\n  env      print the WKAPPBOT_SKILL_REPOS value that includes the cache folders';
module.exports = { cacheHome, repoDir, ghProvider, listReachable, syncRepo, syncAll, cacheRepoDirs, envValue, findSkillFile, editVerdict };

if (require.main === module) {
  const args = process.argv.slice(2);
  const cmd = args[0] || 'help';
  const home = cacheHome();
  const only = []; for (let i = 1; i < args.length; i++) if (args[i] === '--repo' && args[i + 1]) only.push(args[++i]);
  const help = args.includes('--help') || args.includes('-h') || cmd === 'help';
  if (help) { console.log(USAGE); } else if (cmd === 'sync' && (args.includes('--list') || args.includes('--dry-run'))) {
    for (const r of listReachable(ghProvider())) { const d = repoDir(home, r.full); console.log('[skill-remote] ' + r.full + ' push=' + r.push + ' cached=' + !!(d && fs.existsSync(d)) + ' (read-only, nothing written)'); }
  } else if (cmd === 'sync') {
    const res = syncAll(ghProvider(), { home, only, skipNames: String(process.env.WK_SKILL_REMOTE_SKIP || '').split(',').filter(Boolean) });
    for (const r of res) console.log(r.error ? '[skill-remote] ' + r.full + ' ERROR ' + r.error : r.skipped ? '[skill-remote] ' + r.full + ' skipped (' + r.skipped + ')' : '[skill-remote] ' + r.full + ' push=' + r.push + ' fetched=' + r.fetched + ' kept=' + r.kept + ' removed=' + r.removed + ' total=' + r.total);
  } else if (cmd === 'list') {
    for (const r of listReachable(ghProvider())) console.log(r.full + ' push=' + r.push);
  } else if (cmd === 'env') {
    console.log(envValue(home, process.env.WKAPPBOT_SKILL_REPOS));
  } else {
    console.log(USAGE);
  }
}
