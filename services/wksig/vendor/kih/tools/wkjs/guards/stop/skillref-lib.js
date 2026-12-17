'use strict';
// skillref-lib.js -- Node port of the LIBRARY half of tools/wkharness-claude-stop/Test-WkStopGates.ps1
// (its lines 1-538), plus three modules: tools/wkharness-common-skillroots/Get-WkSiblingSkillRoots.ps1 and
// tools/wkharness-claude-stop/Get-WkSelfWrittenSkillTexts.ps1 (both dot-sourced by lines 1-538), and
// tools/Get-WkSkillStoreRoots.ps1 (NOT dot-sourced by lines 1-538; ported because the brief asked for it).
// Not ported: Test-WkStopSkillRef and everything after line 538 (another sector does that part).
// Zero npm dependencies. Pure except: transcript reads, cache files written under os.tmpdir() with the
// 'wkjs-' prefix (no other file name is ever written), and the git and PATH probes inside skillStoreRoots.
// FAIL OPEN: every export catches and returns the fallback the ps1 returns (each function notes it).
// CASE: PowerShell -match, -like, -eq and -replace are case-insensitive, so the port uses the i flag where
// the ps1 uses them (not for -cmatch or [regex]) and folds case per character in longestCommonSubstring.
// SHAPES: replyParagraphs -> [{body, keep}]; citationTokens -> {ids: [], paths: []};
//   readSet and readSetCached -> {ids: Set, paths: []} (paths lower-cased, forward slashes);
//   likedIds and likedIdsFromCache -> Set; likeSetCached -> {ids: Map(id -> ISO time)};
//   quoteUseCached -> {quotes: [{hash, text, rh}], cachePath}; getSkillFile -> [paths] or null;
//   skillStoreRoots and siblingSkillRoots -> [dirs]; selfWrittenSkillTexts -> [strings].
// configure({tmpDir, prefix, repoRoot, siblingParents}) points the state at a test folder. Defaults:
// os.tmpdir(), the repo found by walking up from this file to a folder that holds tools/, and the
// sibling parents the ps1 uses (the GitHub folder under the home folder, and the repo's parent folder).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');
const os = require('os');
const cp = require('child_process');
const crypto = require('crypto');

const SAFE_PREFIX = 'wkjs-';
const TRIM_CHARS = new Set(['(', ')', '[', ']', '{', '}', '<', '>', ',', ';', '`', '*', '"', "'", ':']);
const OFFICIAL_MD = ['claude.md', 'reflex.md', 'agents.md', 'agent.md', 'gemini.md', 'handoff.md', 'readme.md', 'spokesman.md', 'root.md'];
const STOP_WORDS = new Set(['that', 'with', 'this', 'from', 'have', 'will', 'into', 'your', 'they', 'them', 'then', 'than', 'been', 'some', 'also', 'only', 'both', 'each', 'which', 'their', 'where', 'would', 'could', 'should']);

const state = {
  tmpDir: null,
  prefix: SAFE_PREFIX,
  repoRoot: null,
  siblingParents: null,
  skillRootsCache: null,
  fileRootsCache: null,
  skillFileCache: new Map(),
  pathCache: new Map(),
  selfWrittenDirsCache: null,
  storeRootsCache: null,
};
let autoRootCache;

// ---------- small helpers ----------

function unique(arr) {
  wkLap('unique');
  return Array.from(new Set(arr));
}

function isBlank(x) {
  wkLap('isBlank');
  return x === null || x === undefined || String(x).trim() === '';
}

function isDir(p) {
  wkLap('isDir');
  try { return fs.statSync(p).isDirectory(); } catch (_) { return false; }
}

function isFile(p) {
  wkLap('isFile');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

function escapeRe(s) {
  wkLap('escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function trimSet(s, set) {
  wkLap('trimSet');
  let a = 0;
  let b = s.length;
  while (a < b && set.has(s.charAt(a))) a++;
  while (b > a && set.has(s.charAt(b - 1))) b--;
  return s.slice(a, b);
}

function entriesOf(x) {
  wkLap('entriesOf');
  if (!x) return [];
  if (x instanceof Map) return Array.from(x.entries());
  if (typeof x === 'object') return Object.entries(x);
  return [];
}

// Reads length bytes starting at start. Throws if the file is missing (callers catch).
function readRange(file, start, length) {
  wkLap('readRange');
  if (length <= 0) return Buffer.alloc(0);
  const fd = fs.openSync(file, 'r');
  try {
    const buf = Buffer.alloc(length);
    let got = 0;
    while (got < length) {
      const n = fs.readSync(fd, buf, got, length - got, start + got);
      if (n <= 0) break;
      got += n;
    }
    return buf.slice(0, got);
  } finally {
    fs.closeSync(fd);
  }
}

// Every cache or store file goes through here: the name must carry the wkjs- prefix or nothing is written.
function tmpPath(name) {
  wkLap('tmpPath');
  return path.join(state.tmpDir || os.tmpdir(), state.prefix + name);
}

// The folder the Stop hook keeps accepted quotes in: REPO/.tmp/wkharness, the folder that
// Resolve-WkStopQuoteStore.ps1 resolves (it has no environment override). Created when missing;
// os.tmpdir() only when that folder cannot be created.
function quoteStoreDir() {
  wkLap('quoteStoreDir');
  try {
    const repo = resolveRepoRoot();
    if (repo) {
      const dir = path.join(repo, '.tmp', 'wkharness');
      fs.mkdirSync(dir, { recursive: true });
      if (isDir(dir)) return dir;
    }
  } catch (_) {}
  return os.tmpdir();
}

function writeJsonFile(p, obj) {
  wkLap('writeJsonFile');
  try {
    const base = path.basename(p);
    const okName = base.startsWith(SAFE_PREFIX) || /^wkstop-keepuse-[A-Za-z0-9_-]+\.json$/.test(base);
    if (!okName) return false;
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, JSON.stringify(obj), 'utf8');
    return true;
  } catch (_) {
    return false;
  }
}

function autoRepoRoot() {
  wkLap('autoRepoRoot');
  if (autoRootCache !== undefined) return autoRootCache;
  autoRootCache = null;
  try {
    let d = __dirname;
    for (;;) {
      if (isDir(path.join(d, 'tools'))) { autoRootCache = d; break; }
      const up = path.dirname(d);
      if (up === d) break;
      d = up;
    }
  } catch (_) {}
  return autoRootCache;
}

function resolveRepoRoot() {
  wkLap('resolveRepoRoot');
  return state.repoRoot || autoRepoRoot();
}

// the working project of the session: CLAUDE_PROJECT_DIR, else the git top of the cwd.
function projectDirInUse() {
  wkLap('projectDirInUse');
  try {
    const e = String(process.env.CLAUDE_PROJECT_DIR || '').trim();
    if (e && isDir(e)) return e;
    const g = gitOut(['rev-parse', '--show-toplevel']);
    if (g && isDir(g)) return g;
  } catch (_) {}
  return null;
}

function defaultSiblingParents() {
  wkLap('defaultSiblingParents');
  const parents = [path.join(os.homedir(), 'GitHub')];
  const root = resolveRepoRoot();
  if (root) parents.push(path.dirname(root));
  // C1 (2026-11-22): an installed harness lives under ~/.wk-harness, so its own parent never holds the working repo.
  // The project the session works in (CLAUDE_PROJECT_DIR, else the git top of the cwd) and its parent count too.
  const proj = projectDirInUse();
  if (proj) parents.push(path.dirname(proj));
  return unique(parents);
}

function siblingParentsInUse() {
  wkLap('siblingParentsInUse');
  return state.siblingParents || defaultSiblingParents();
}

// Child folders of parent, sorted by name (the ps1 Sort-Object Name), directories only.
function listChildDirs(parent) {
  wkLap('listChildDirs');
  try {
    if (!isDir(parent)) return [];
    return fs.readdirSync(parent).sort().map((n) => path.join(parent, n)).filter((p) => isDir(p));
  } catch (_) {
    return [];
  }
}

// One-level symlink target (the ps1 LinkTarget), or the path itself when it is not a link.
function linkTargetOrSelf(p) {
  wkLap('linkTargetOrSelf');
  try {
    if (fs.lstatSync(p).isSymbolicLink()) {
      const t = fs.readlinkSync(p);
      return path.isAbsolute(t) ? t : path.join(path.dirname(p), t);
    }
  } catch (_) {}
  return p;
}

function findOnPath(name) {
  wkLap('findOnPath');
  const dirs = String(process.env.PATH || '').split(path.delimiter).filter(Boolean);
  for (const d of dirs) {
    const f = path.join(d, name);
    if (isFile(f)) return f;
  }
  return null;
}

// git rev-parse helper: trimmed stdout, or null on any failure. Runs from the current folder, like the ps1.
function gitOut(args) {
  wkLap('gitOut');
  try {
    const r = cp.spawnSync('git', args, { cwd: process.cwd(), encoding: 'utf8', timeout: 3000, stdio: ['ignore', 'pipe', 'ignore'] });
    if (r.status !== 0 || !r.stdout) return null;
    const s = r.stdout.trim();
    return s || null;
  } catch (_) {
    return null;
  }
}

// Depth-first search for the first file whose name matches (case-insensitively), files before subfolders.
function findFirstFile(dir, name) {
  wkLap('findFirstFile');
  const want = name.toLowerCase();
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return null; }
  entries.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
  for (const e of entries) {
    if (e.isFile() && e.name.toLowerCase() === want) return path.join(dir, e.name);
  }
  for (const e of entries) {
    if (e.isDirectory()) {
      const r = findFirstFile(path.join(dir, e.name), name);
      if (r) return r;
    }
  }
  return null;
}

// ---------- configuration ----------

// Returns the effective configuration. A prefix that does not start with 'wkjs-' is refused.
function configure(opts) {
  wkLap('configure');
  try {
    const o = opts || {};
    if (typeof o.tmpDir === 'string' && o.tmpDir) state.tmpDir = o.tmpDir;
    if (typeof o.prefix === 'string' && o.prefix.startsWith(SAFE_PREFIX)) state.prefix = o.prefix;
    if (typeof o.repoRoot === 'string' && o.repoRoot) state.repoRoot = o.repoRoot;
    state.pinnedStore = o.pinStore === true;
    if (Array.isArray(o.siblingParents)) state.siblingParents = o.siblingParents.slice();
  } catch (_) {}
  state.skillRootsCache = null;
  state.fileRootsCache = null;
  state.skillFileCache = new Map();
  state.pathCache = new Map();
  state.selfWrittenDirsCache = null;
  state.storeRootsCache = null;
  return {
    tmpDir: state.tmpDir,
    prefix: state.prefix,
    repoRoot: resolveRepoRoot(),
    siblingParents: siblingParentsInUse().slice(),
  };
}

// ---------- sibling and store roots (Get-WkSiblingSkillRoots.ps1, Get-WkSkillStoreRoots.ps1) ----------

// Every sibling checkout under the parent folders that has a skills folder, plus the folders named in
// WKAPPBOT_SKILL_REPOS (separated by ';', ',' or the path delimiter). Shape: [dir]. Fallback: [].
function siblingSkillRoots(parents) {
  wkLap('siblingSkillRoots');
  const out = [];
  try {
    const list = Array.isArray(parents) ? parents : (parents ? [parents] : []);
    for (const p of list) {
      if (!p || !isDir(p)) continue;
      for (const child of listChildDirs(p)) {
        const s = path.join(child, 'skills');
        if (isDir(s)) out.push(s);
      }
    }
    const envRepos = String(process.env.WKAPPBOT_SKILL_REPOS || '');
    if (envRepos.trim()) {
      const sep = new RegExp('[;,' + escapeRe(path.delimiter) + ']');
      for (let r of envRepos.split(sep)) {
        r = r.trim();
        if (!r) continue;
        const s = path.basename(r) === 'skills' ? r : path.join(r, 'skills');
        if (isDir(s)) out.push(s);
      }
    }
  } catch (_) {}
  return unique(out);
}

// Skill roots this module scans for skill files: the repo's own skills folder, then the sibling roots.
function skillRoots() {
  wkLap('skillRoots');
  if (state.skillRootsCache) return state.skillRootsCache;
  const out = [];
  try {
    const root = resolveRepoRoot();
    if (root) out.push(path.join(root, 'skills'));
    for (const s of siblingSkillRoots(siblingParentsInUse())) out.push(s);
  } catch (_) {}
  state.skillRootsCache = unique(out);
  return state.skillRootsCache;
}

// Process-level cached store roots (the ps1 Fix A). Order: the repo checkout's skills folder and its HQ
// mirror, the git main checkout, the current worktree, the live HQ next to the wkappbot binary, then every
// discovered sibling's HQ mirror. Only folders that exist are kept. The ps1 hard-coded three sibling
// drive paths; this port discovers the same kind of folder under the sibling parents instead.
function skillStoreRoots() {
  wkLap('skillStoreRoots');
  if (state.storeRootsCache) return state.storeRootsCache;
  const roots = [];
  const attempted = [];
  let gr = null;
  const repo = resolveRepoRoot();
  try {
    const gcd = gitOut(['rev-parse', '--git-common-dir']);
    if (gcd) {
      const norm = gcd.replace(/\\/g, '/');
      const m = /^(.*)\/\.git$/.exec(norm);
      if (m) gr = m[1];
      else if (norm === '.git') gr = process.cwd();
    }
    if (!gr) gr = gitOut(['rev-parse', '--show-toplevel']);
    for (const cand of [gr, repo]) {
      if (cand && String(cand).trim()) {
        const c = String(cand).trim();
        const plain = path.join(c, 'skills');
        roots.push(plain);
        attempted.push(plain);
        roots.push(path.join(c, 'bin', 'wkappbot.hq', 'skills'));
      }
    }
    const wt = gitOut(['rev-parse', '--show-toplevel']);
    if (wt && wt !== gr) roots.push(path.join(wt, 'skills'));
    let liveHq = process.env.WKAPPBOT_HQ || '';
    if (!liveHq) {
      const exe = findOnPath('wkappbot');
      if (exe) liveHq = path.join(path.dirname(linkTargetOrSelf(exe)), 'wkappbot.hq');
    }
    if (liveHq) roots.push(path.join(liveHq, 'skills'));
  } catch (_) {}
  try {
    for (const parent of siblingParentsInUse()) {
      for (const s of listChildDirs(parent)) roots.push(path.join(s, 'bin', 'wkappbot.hq', 'skills'));
    }
  } catch (_) {}
  let filtered = [];
  try {
    filtered = unique(roots.concat(require('../common/skill-roots').resolverRoots({ cwdRepo: repo }).filter((x) => x.kind !== 'hq-cache').map((x) => x.dir))).filter((r) => r && fs.existsSync(r)); filtered = filtered.filter((r) => !/wkappbot\.hq/.test(r)).concat(filtered.filter((r) => /wkappbot\.hq/.test(r)));
    const hasRepoLocal = attempted.some((a) => filtered.includes(a));
    if (!hasRepoLocal && (gr || repo)) {
      process.stderr.write('[Get-WkSkillStoreRoots] WARNING: repo-local skills directory not found in filtered store roots\n');
    }
  } catch (_) {}
  state.storeRootsCache = filtered;
  return filtered;
}

// ---------- skill and path lookup (Get-WkSkillFile, Resolve-WkFilePath) ----------

// The first copy of <id>.skill.json under the skill roots (first hit wins). Shape: [path] or null.
// Fallback: null for an id that does not match the skill-id pattern (case-insensitive, as the ps1 -notmatch).
function getSkillFile(id) {
  wkLap('getSkillFile');
  try {
    if (typeof id !== 'string' || !/^[a-z0-9][a-z0-9-]*$/i.test(id)) return null;
    if (state.skillFileCache.has(id)) return state.skillFileCache.get(id);
    // One copy per root, repo first (ps1 twin Get-WkSkillFile returns EVERY copy): an installed ~/.wk-harness checkout
    // holds a stale skills/ snapshot, so a quote this seat healed into the HQ store was refused as not-in-item (seat 1202).
    let res = null;
    for (const root of skillFileRoots()) {
      if (!isDir(root)) continue;
      const f = findFirstFile(root, id + '.skill.json');
      if (f) { if (!res) res = []; if (res.indexOf(f) < 0) res.push(f); }
    }
    state.skillFileCache.set(id, res);
    return res;
  } catch (_) {
    return null;
  }
}

// The roots the repo lint reads for a skill file, in first-hit order: repo skills/, the HQ store, ~/.wk-harness/skills,
// then sibling skill folders. Addendum 2026-11-12: the installed ~/.wk-harness copy looked only in ~/.wk-harness/skills,
// so a repo- or HQ-only skill resolved to null and every paragraph citing it was refused as uncited.
// os.homedir() is read at call time; the list is cached until configure().
function skillFileRoots() {
  wkLap('skillFileRoots');
  if (state.fileRootsCache) return state.fileRootsCache;
  const out = [];
  try {
    const root = resolveRepoRoot();
    if (root) out.push(path.join(root, 'skills'));
    const home = os.homedir();
    for (const s of siblingSkillRoots(siblingParentsInUse())) out.push(s); // sdk and repo homes before the HQ cache
    if (!state.pinnedStore) {
    out.push(path.join(home, '.local', 'share', 'wkappbot', 'wkappbot.hq', 'skills'));
    out.push(path.join(home, '.wk-harness', 'skills'));
    }
  } catch (_) {}
  state.fileRootsCache = unique(out);
  return state.fileRootsCache;
}

function pathRoots() {
  wkLap('pathRoots');
  return unique(skillRoots().map((r) => path.dirname(r)));
}

// A path as given if it is a file, else the first file under a path root. Shape: string or null.
function resolveFilePath(p) {
  wkLap('resolveFilePath');
  try {
    if (typeof p !== 'string' || p.trim() === '') return null;
    if (state.pathCache.has(p)) return state.pathCache.get(p);
    let hit = null;
    if (isFile(p)) {
      hit = p;
    } else {
      for (const root of pathRoots()) {
        const c = path.join(root, p);
        if (isFile(c)) { hit = c; break; }
      }
    }
    state.pathCache.set(p, hit);
    return hit;
  } catch (_) {
    return null;
  }
}

// ---------- citations (Get-WkCitationTokens) ----------

// Ids and md paths named in a text. Fallback: {ids: [], paths: []}.
function citationTokens(text) {
  wkLap('citationTokens');
  const ids = [];
  const paths = [];
  try {
    if (text === null || text === undefined || String(text) === '') return { ids, paths };
    let t = String(text).replace(/\\"/g, '\x02').replace(/\\+/g, '/');
    t = t.replace(/[\uAC00-\uD7A3\u3131-\u318E]/g, ' ');
    const cands = [];
    const quotedRe = /\x02([^\x02\r\n]+)\x02|"([^"\x02\r\n]+)"|'([^'\x02\r\n]+)'/g;
    let m;
    while ((m = quotedRe.exec(t)) !== null) {
      const q = (m[1] || '') + (m[2] || '') + (m[3] || '');
      if (/\.[A-Za-z0-9]{1,6}$/.test(q)) cands.push(q);
    }
    t = t.replace(/\x02/g, ' ');
    for (const w0 of t.split(/\s+/)) {
      const w = trimSet(w0, TRIM_CHARS);
      if (w) cands.push(w);
    }
    for (const c of cands) {
      if (!/\.[A-Za-z0-9]{1,6}$/.test(c) && /^[a-z0-9]+(?:-[a-z0-9]+)+$/.test(c)) { ids.push(c); continue; }
      if (/^(?:[A-Za-z]:)?[A-Za-z0-9_.~-]*(?:\/[A-Za-z0-9_.~ -]+)+\.md$/i.test(c) ||
          /^(?:CLAUDE|REFLEX|AGENTS?|GEMINI|HANDOFF|README|SPOKESMAN|ROOT)\.md$/i.test(c)) {
        paths.push(c);
      }
    }
    for (const mm of t.matchAll(/(?<![A-Za-z0-9_./-])[a-z0-9]+(?:-[a-z0-9]+)+(?![A-Za-z0-9_-]|\.[A-Za-z0-9])/g)) {
      if (!ids.includes(mm[0])) ids.push(mm[0]);
    }
    for (const mm of t.matchAll(/wkappbot\s+skill\s+read\s+([a-z0-9][a-z0-9-]*)/g)) {
      if (!ids.includes(mm[1])) ids.push(mm[1]);
    }
    for (const mm of t.matchAll(/(?<![A-Za-z0-9_./-])(?:[A-Za-z]:)?[A-Za-z0-9_.~-]*(?:\/[A-Za-z0-9_.~-]+)+\.md(?![A-Za-z0-9])/g)) {
      if (!paths.includes(mm[0])) paths.push(mm[0]);
    }
  } catch (_) {}
  return { ids, paths };
}

// ---------- transcript reads (Read-WkTranscriptTail, Get-WkReadSet, Get-WkReadSetCached) ----------

// The last 2 MB of a transcript as text. Fallback: ''.
function transcriptTail(transcriptPath) {
  wkLap('transcriptTail');
  try {
    if (!transcriptPath || !fs.existsSync(transcriptPath)) return '';
    const len = fs.statSync(transcriptPath).size;
    const take = Math.min(len, 2000000);
    return readRange(transcriptPath, len - take, take).toString('utf8');
  } catch (_) {
    return '';
  }
}

// Ids and md paths read by tool-call lines in a text. Shape: {ids: Set, paths: []}. Fallback: empty.
function readSet(tail) {
  wkLap('readSet');
  const ids = new Set();
  const paths = [];
  try {
    for (const ln of String(tail || '').split('\n')) {
      if (!(ln.includes('tool_use') || ln.includes('function_call') || ln.includes('tool_calls'))) continue;
      if (!/"type":"(tool_use|function_call)"|"function_call"|"tool_calls"/i.test(ln)) continue;
      if (!/read|view|\bcat\b|Get-Content/i.test(ln)) continue;
      const tok = citationTokens(ln);
      for (const i of tok.ids) ids.add(i);
      for (const mm of ln.matchAll(/wkappbot\s+skill\s+read\s+([a-z0-9][a-z0-9-]*)/g)) ids.add(mm[1]);
      for (const p of tok.paths) paths.push(p.replace(/\\/g, '/').toLowerCase());
    }
  } catch (_) {}
  return { ids, paths };
}

// readSet over the whole session, built incrementally from a cache file that keeps the byte offset.
// Shape: {ids: Set, paths: []}. Fallback: whatever the cache already held (empty on a first failure).
function readSetCached(transcriptPath) {
  wkLap('readSetCached');
  const ids = new Set();
  const paths = new Set();
  try {
    const cache = tmpPath('wkstop-readset-' + path.basename(String(transcriptPath)) + '.json');
    let offset = 0;
    try {
      if (fs.existsSync(cache)) {
        const c = JSON.parse(fs.readFileSync(cache, 'utf8'));
        offset = Number(c.offset) || 0;
        for (const i of (c.ids || [])) ids.add(String(i));
        for (const p of (c.paths || [])) paths.add(String(p));
      }
    } catch (_) { ids.clear(); paths.clear(); offset = 0; }
    let buf;
    try {
      const len = fs.statSync(transcriptPath).size;
      if (offset > len) { offset = 0; ids.clear(); paths.clear(); }
      buf = readRange(transcriptPath, offset, len - offset);
    } catch (_) {
      return { ids, paths: Array.from(paths) };
    }
    const last = buf.lastIndexOf(10);
    if (last >= 0) {
      const set = readSet(buf.slice(0, last + 1).toString('utf8'));
      for (const k of set.ids) ids.add(k);
      for (const p of set.paths) paths.add(p);
      offset = offset + last + 1;
      writeJsonFile(cache, { offset, ids: Array.from(ids), paths: Array.from(paths) });
    }
  } catch (_) {}
  return { ids, paths: Array.from(paths) };
}

// ---------- read-path matching (Resolve-WkReadFullPath, Test-WkPathWasRead) ----------

// The full path of a cited path that the session read, checked on disk. Fallback: null.
function resolveReadFullPath(p, rs) {
  wkLap('resolveReadFullPath');
  try {
    const norm = String(p).replace(/\\/g, '/').replace(/^\.\//, '').toLowerCase();
    for (const r of ((rs && rs.paths) || [])) {
      const isAbs = /^[a-z]:\//i.test(r);
      let hit;
      if (/^[a-z]:\//i.test(norm)) hit = (r === norm);
      else hit = (r === norm || r.endsWith('/' + norm));
      if (!hit) continue;
      if (isAbs) {
        if (isFile(r)) return r;
      } else {
        if (isFile(p)) return p;
        const g = resolveFilePath(r);
        if (g) return g;
      }
    }
    return null;
  } catch (_) {
    return null;
  }
}

// True when a cited path matches a path the session read (suffix match, or a bare leaf name). Fallback: false.
function pathWasRead(p, rs) {
  wkLap('pathWasRead');
  try {
    const norm = String(p).replace(/\\/g, '/').replace(/^\.\//, '').toLowerCase();
    const leaf = norm.slice(norm.lastIndexOf('/') + 1);
    for (const r of ((rs && rs.paths) || [])) {
      if (r === norm || r.endsWith('/' + norm) || norm.endsWith('/' + r)) return true;
      if (!norm.includes('/') && (r.endsWith('/' + leaf) || r === leaf)) return true;
    }
    return false;
  } catch (_) {
    return false;
  }
}

// True for the well-known agent md files, by leaf name, with either slash. Fallback: false.
function officialMdPath(p) {
  wkLap('officialMdPath');
  try {
    const leaf = String(p == null ? '' : p).split(/[\\/]/).pop().toLowerCase();
    return OFFICIAL_MD.includes(leaf);
  } catch (_) {
    return false;
  }
}

// True when a path sits under a folder the session writes itself (.tmp, plus the private list). Fallback: false.
function selfWrittenDirs() {
  wkLap('selfWrittenDirs');
  if (state.selfWrittenDirsCache) return state.selfWrittenDirsCache;
  const dirs = ['.tmp'];
  try {
    const root = resolveRepoRoot();
    if (root) {
      const f = path.join(root, 'tools', 'wkharness-claude-stop', 'Test-WkStopGates.private-dirs.txt');
      if (fs.existsSync(f)) {
        for (const raw of fs.readFileSync(f, 'utf8').split(/\r?\n/)) {
          const t = raw.trim();
          if (t && !t.startsWith('#')) dirs.push(t);
        }
      }
    }
  } catch (_) {}
  state.selfWrittenDirsCache = dirs;
  return dirs;
}

function selfWrittenPath(fullPath) {
  wkLap('selfWrittenPath');
  try {
    const p = String(fullPath == null ? '' : fullPath).replace(/\\/g, '/').toLowerCase();
    for (const d of selfWrittenDirs()) {
      const re = new RegExp('(^|/)' + escapeRe(String(d).toLowerCase()) + '(/|$)');
      if (re.test(p)) return true;
    }
    return false;
  } catch (_) {
    return false;
  }
}

// ---------- likes (Get-WkLikedIds, Get-WkLikeSetCached, Get-WkLikedIdsFromCache) ----------

// Skill ids with a like (an edit line carrying both --like and --why) in the text, within 60 minutes.
// Shape: Set. Fallback: empty Set.
function likedIds(tail) {
  wkLap('likedIds');
  const liked = new Set();
  try {
    const now = Date.now();
    for (const ln of String(tail || '').split('\n')) {
      if (!(ln.includes('tool_use') || ln.includes('function_call') || ln.includes('tool_calls'))) continue;
      if (!((ln.includes('--like') && ln.includes('--why')) || (ln.includes('--find') && ln.includes('--replace')) || ln.includes('--add-step'))) continue;
      const m = /skill edit\s+([A-Za-z0-9_-]+)\s+.*(?:--like.*--why|--find.*--replace|--add-step)/.exec(ln);
      if (!m) continue;
      let recent = true;
      const tm = /"timestamp":"([^"]+)"/.exec(ln);
      if (tm) {
        const t = Date.parse(tm[1]);
        if (!Number.isNaN(t)) recent = ((now - t) / 60000 <= 60);
      }
      if (recent) liked.add(m[1]);
    }
  } catch (_) {}
  return liked;
}

// Likes of the whole session, cached by byte offset. A compact_boundary line clears the set.
// Shape: {ids: Map(id -> ISO time)}. Fallback: empty Map.
function likeSetCached(transcriptPath) {
  wkLap('likeSetCached');
  try {
    const cache = tmpPath('wkstop-likeset-' + path.basename(String(transcriptPath)) + '.json');
    let likes = new Map();
    let offset = 0;
    try {
      if (fs.existsSync(cache)) {
        const c = JSON.parse(fs.readFileSync(cache, 'utf8'));
        offset = Number(c.offset) || 0;
        for (const k of Object.keys(c.likes || {})) likes.set(k, String(c.likes[k]));
      }
    } catch (_) { likes = new Map(); offset = 0; }
    let buf;
    try {
      const len = fs.statSync(transcriptPath).size;
      if (offset > len) { offset = 0; likes = new Map(); }
      buf = readRange(transcriptPath, offset, len - offset);
    } catch (_) {
      return { ids: likes };
    }
    const last = buf.lastIndexOf(10);
    if (last < 0) return { ids: likes };
    const txt = buf.slice(0, last + 1).toString('utf8');
    for (const ln of txt.split('\n')) {
      if (ln.includes('"type":"system"') && ln.includes('"subtype":"compact_boundary"')) { likes = new Map(); continue; }
      if (!(ln.includes('tool_use') || ln.includes('function_call') || ln.includes('tool_calls'))) continue;
      if (!((ln.includes('--like') && ln.includes('--why')) || (ln.includes('--find') && ln.includes('--replace')) || ln.includes('--add-step'))) continue;
      const m = /skill edit\s+([A-Za-z0-9_-]+)\s+.*(?:--like.*--why|--find.*--replace|--add-step)/.exec(ln);
      if (!m) continue;
      let ts = new Date().toISOString();
      const tm = /"timestamp":"([^"]+)"/.exec(ln);
      if (tm) {
        const t = Date.parse(tm[1]);
        if (!Number.isNaN(t)) ts = new Date(t).toISOString();
      }
      likes.set(m[1], ts);
    }
    offset = offset + last + 1;
    writeJsonFile(cache, { offset, likes: Object.fromEntries(likes) });
    return { ids: likes };
  } catch (_) {
    return { ids: new Map() };
  }
}

// Ids in a like set whose stored time parses (no time limit: the set is cut at the last compaction).
// Shape: Set. Fallback: empty Set.
function likedIdsFromCache(likeSet) {
  wkLap('likedIdsFromCache');
  const liked = new Set();
  try {
    for (const [k, v] of entriesOf(likeSet && likeSet.ids)) {
      if (!Number.isNaN(Date.parse(v))) liked.add(k);
    }
  } catch (_) {}
  return liked;
}

// ---------- reply paragraphs and content words ----------

// Paragraphs of a reply: blank-line blocks, fenced code removed, --keep lines split off as keep text.
// Shape: [{body, keep}]. Fallback: [].
function replyParagraphs(text) {
  wkLap('replyParagraphs');
  const paras = [];
  try {
    const t = String(text == null ? '' : text).replace(/```[\s\S]*?```/g, '');
    const keepRe = /^\s*(?:--keep\b|wkappbot\s+(?:file|skill)\s+read\b.*--keep\b)/i;
    for (const b of t.split(/(?:\r?\n){2,}/)) {
      if (b.trim() === '') continue;
      const lines = b.split(/\r?\n/).filter((l) => l.trim() !== '');
      const body = [];
      let keep = '';
      for (const l of lines) {
        if (keepRe.test(l)) keep += l + '\n';
        else body.push(l);
      }
      if (body.length === 0) {
        if (paras.length > 0) paras[paras.length - 1].keep += keep;
        continue;
      }
      paras.push({ body: body.join('\n').trim(), keep });
    }
    // One-line lead grace: a short first line with no evidence is dropped when 2+ later paragraphs carry evidence.
    if (paras.length >= 3) {
      const p0 = paras[0];
      const citedLater = paras.slice(1).filter((p) => p.keep).length;
      if (!p0.keep && p0.body.indexOf('\n') < 0 && p0.body.length < 160 && citedLater >= 2) paras.shift();
    }
  } catch (_) {}
  return paras;
}

// Content words of a text: ASCII runs of 4+ characters and Hangul runs of 2+ syllables, stop words removed,
// first-occurrence order, unique. Fallback: [].
function contentWords(text) {
  wkLap('contentWords');
  try {
    const lower = String(text == null ? '' : text).toLowerCase();
    const words = [];
    for (const m of lower.matchAll(/[a-z0-9_]{4,}/g)) {
      if (!STOP_WORDS.has(m[0])) words.push(m[0]);
    }
    for (const m of lower.matchAll(/[\uAC00-\uD7A3\u3131-\u318E]{2,}/g)) {
      if (!STOP_WORDS.has(m[0])) words.push(m[0]);
    }
    return unique(words);
  } catch (_) {
    return [];
  }
}

// Light English stem: waiting -> wait, waited -> wait, blocks -> block, boxes -> box. Returns lower-case. Fallback: the lower-cased word.
function wordStem(w) {
  wkLap('wordStem');
  const x = String(w == null ? '' : w).toLowerCase();
  if (!/^[a-z]/i.test(x) || x.length < 5) return x;
  if (x.endsWith('ing') && x.length >= 7) return x.slice(0, -3);
  if (x.endsWith('ed') && x.length >= 6) return x.slice(0, -2);
  if (/(s|x|z|ch|sh)es$/i.test(x)) return x.slice(0, -2);
  if (x.endsWith('s') && !x.endsWith('ss')) return x.slice(0, -1);
  return x;
}

// True when a quote shares at least 2 stemmed content words with the paragraph. Fallback: true (as the ps1 catch).
function keepRelatesToParagraph(paragraph, quote) {
  wkLap('keepRelatesToParagraph');
  try {
    const paraStems = unique(contentWords(paragraph).map(wordStem));
    const quoteStems = unique(contentWords(quote).map(wordStem));
    const common = paraStems.filter((s) => quoteStems.includes(s));
    return common.length >= 2;
  } catch (_) {
    return true;
  }
}

// Longest run of consecutive shared stemmed words (3+ letters). A shorter quote fully contained counts as 4.
// Shape: number. Fallback: 0.
function commonWordRun(a, b) {
  wkLap('commonWordRun');
  try {
    const tok = (t) => (String(t == null ? '' : t).toLowerCase().match(/[a-z0-9_-]+|[\p{L}\p{N}_-]+/gu) || []).filter(w => w.length >= 3).map(wordStem);
    const wa = tok(a);
    const wb = tok(b);
    if (wa.length === 0 || wb.length === 0) return 0;
    let best = 0;
    for (let i = 0; i < wa.length; i++) {
      for (let j = 0; j < wb.length; j++) {
        let k = 0;
        while (i + k < wa.length && j + k < wb.length && wa[i + k] === wb[j + k]) k++;
        if (k > best) best = k;
      }
    }
    if (best >= Math.min(wa.length, wb.length)) return Math.max(best, 4);
    return best;
  } catch (_) {
    return 0;
  }
}

// Each UTF-16 code unit as a case-folded one-character string (PowerShell char -eq ignores case).
function foldedUnits(s) {
  wkLap('foldedUnits');
  const out = new Array(s.length);
  for (let i = 0; i < s.length; i++) {
    const ch = s.charAt(i);
    const low = ch.toLowerCase();
    out[i] = low.length === 1 ? low : ch;
  }
  return out;
}

// Length of the longest common substring, case-insensitive per character. Shape: number. Fallback: 0.
function longestCommonSubstring(a, b) {
  wkLap('longestCommonSubstring');
  try {
    const sa = a === null || a === undefined ? '' : String(a);
    const sb = b === null || b === undefined ? '' : String(b);
    if (sa === '' || sb === '') return 0;
    const A = foldedUnits(sa);
    const B = foldedUnits(sb);
    const la = A.length;
    const lb = B.length;
    let max = 0;
    for (let i = 0; i < la; i++) {
      for (let j = 0; j < lb; j++) {
        let len = 0;
        while (i + len < la && j + len < lb && A[i + len] === B[j + len]) len++;
        if (len > max) max = len;
      }
    }
    return max;
  } catch (_) {
    return 0;
  }
}

// Similar when the Jaccard word ratio is at least 0.5, or when a run of 4 shared stemmed words exists.
// Fallback: false (as the ps1 catch).
function quoteSimilarity(q1, q2) {
  wkLap('quoteSimilarity');
  try {
    const w1 = contentWords(q1);
    const w2 = contentWords(q2);
    const minWords = Math.min(w1.length, w2.length);
    if (minWords === 0) return false;
    const common = w1.filter((w) => w2.includes(w));
    const wordSim = common.length / Math.max(1, w1.length + w2.length - common.length);
    if (wordSim >= 0.5) return true;
    return commonWordRun(q1, q2) >= 4;
  } catch (_) {
    return false;
  }
}

// ---------- accepted quotes (Get-WkQuoteUseCached, Get-WkSimilarEarlierQuote, Test-WkQuoteNotTooSimilar, Add-WkAcceptedStopQuotes) ----------

// The accepted quotes of a session. The session id is reduced to [A-Za-z0-9_-] before it names a file.
// Shape: {quotes: [{hash, text, rh}], cachePath}.
function quoteUseCached(sessionId) {
  wkLap('quoteUseCached');
  let quotes = [];
  const safe = String(sessionId == null ? '' : sessionId).replace(/[^A-Za-z0-9_-]/g, '_');
  const cachePath = path.join(quoteStoreDir(), 'wkstop-keepuse-' + safe + '.json');
  try {
    if (fs.existsSync(cachePath)) {
      const c = JSON.parse(fs.readFileSync(cachePath, 'utf8'));
      if (c && c.quotes) quotes = Array.isArray(c.quotes) ? c.quotes : [c.quotes];
    }
  } catch (_) {}
  return { quotes, cachePath };
}

// Text of the first quote that is similar: from selfTexts first, then from earlier turns (same reply hash skipped).
// Shape: string ('' when none). Fallback: ''.
function similarEarlierQuote(quote, sessionId, replyHash, selfTexts) {
  wkLap('similarEarlierQuote');
  try {
    const rh = replyHash || '';
    const self = Array.isArray(selfTexts) ? selfTexts : [];
    if (isBlank(quote) || isBlank(sessionId)) return '';
    for (const st of self) {
      if (st && quoteSimilarity(quote, st)) return '(written by this session) ' + st;
    }
    for (const prev of quoteUseCached(sessionId).quotes) {
      if (rh && prev && prev.rh && prev.rh === rh) continue;
      const prevText = prev && prev.text ? String(prev.text) : '';
      if (prevText && quoteSimilarity(quote, prevText)) return prevText;
    }
    return '';
  } catch (_) {
    return '';
  }
}

// READ-ONLY check against accepted quotes of other reply hashes. Fallback: true (as the ps1 catch).
function quoteNotTooSimilar(quote, sessionId, replyHash) {
  wkLap('quoteNotTooSimilar');
  try {
    const rh = replyHash || '';
    for (const prev of quoteUseCached(sessionId).quotes) {
      if (rh && prev && prev.rh && prev.rh === rh) continue;
      const prevText = prev && prev.text ? String(prev.text) : '';
      if (prevText && quoteSimilarity(quote, prevText)) return false;
    }
    return true;
  } catch (_) {
    return true;
  }
}

// Records accepted quotes (sha256 de-duplicated) for a session. Quotes is an array or a single string. No return value.
// Turn key (owner RULE ONE 2026-10-23: retries inside one user turn may reuse their own quotes): 'turn:' + the timestamp of the last REAL
// user line in the tail. A harness row is no new turn. kih ROOT 3 2026-11-12 (order 3, D): a cross-session message, a SYSTEM NOTIFICATION,
// a hook nudge or a relayed agent message landing between two attempts moved the key, so the quotes of a reply that passed the citation
// gate and was then refused by a LATER gate looked accepted earlier and the identical resend was refused as spent. Same rows the intent
// lock skips as non-owner rows (gather.js RELAY_RX). The ps1 twins (Test-WkStopGates.ps1, Invoke-WkStopLint.ps1) carry the same pattern.
const TURNKEY_SKIP_RX = /tool_use_id|Stop hook feedback|task-notification|cross-session-message|SYSTEM NOTIFICATION|Another Claude session sent a message|Subagent hand-back|agent-message from=|Your previous response had no visible output|MESSAGE FROM NON-USER SOURCE|Request interrupted by user|"isMeta"\s*:\s*true/i;
// kih ROOT 1201a 2026-11-30: a user-role row whose content is ONLY <system-reminder> blocks (task-tool reminder, file-changed note, hook output)
// is harness text, never a new turn; it moved the key between two attempts and the identical resend was refused as spent.
function isHarnessOnlyRow(line) {
  wkLap('isHarnessOnlyRow');
  try {
    const row = JSON.parse(line);
    const c = row && row.message ? row.message.content : null;
    const blocks = Array.isArray(c) ? c : (c == null ? [] : [c]);
    if (!blocks.length) return false;
    return blocks.every((b) => {
      const t = typeof b === 'string' ? b : (b && b.type === 'text' ? String(b.text || '') : null);
      return t !== null && /^\s*(?:<system-reminder>(?:(?!<\/system-reminder>)[\s\S])*<\/system-reminder>\s*)+$/.test(t);
    });
  } catch (_) { return false; }
}
function turnKeyOf(tail) {
  wkLap('turnKeyOf');
  try {
    const uls = String(tail || '').split('\n').filter((l) => /"type"\s*:\s*"user"/i.test(l) && !TURNKEY_SKIP_RX.test(l) && !isHarnessOnlyRow(l));
    if (uls.length > 0) {
      const m = /"timestamp"\s*:\s*"([^"]+)"/.exec(uls[uls.length - 1]);
      if (m) return 'turn:' + m[1];
    }
  } catch (_) { /* no key */ }
  return '';
}

function addAcceptedStopQuotes(sessionId, quotes, replyHash) {
  wkLap('addAcceptedStopQuotes');
  try {
    const list = Array.isArray(quotes) ? quotes : (quotes == null ? [] : [quotes]);
    if (isBlank(sessionId) || list.length === 0) return;
    const cache = quoteUseCached(sessionId);
    const all = cache.quotes.slice();
    for (const q of list) {
      if (isBlank(q)) continue;
      const h = crypto.createHash('sha256').update(String(q), 'utf8').digest('hex');
      if (!all.some((x) => x && x.hash === h)) all.push({ hash: h, text: String(q), rh: replyHash || '' });
    }
    writeJsonFile(cache.cachePath, { quotes: all });
  } catch (_) {}
}

// ---------- skill text this session wrote (Get-WkSelfWrittenSkillTexts.ps1) ----------

// Text this session wrote into skills: --add-step, --text, --why, and the part of --replace that is not its --find.
// Fallback: []. Only strings of 12+ characters are kept.
function selfWrittenSkillTexts(transcriptPath) {
  wkLap('selfWrittenSkillTexts');
  const out = [];
  try {
    if (!transcriptPath || !fs.existsSync(transcriptPath)) return [];
    for (const ln of fs.readFileSync(transcriptPath, 'utf8').split(/\r?\n/)) {
      if (!ln.includes('"tool_use"')) continue;
      if (!(ln.includes('skill edit') || ln.includes('skill contribute'))) continue;
      let row;
      try { row = JSON.parse(ln); } catch (_) { continue; }
      const content = row && row.message ? row.message.content : null;
      const list = Array.isArray(content) ? content : (content == null ? [] : [content]);
      for (const c of list) {
        if (!c || c.type !== 'tool_use') continue;
        const cmd = String((c.input && c.input.command) || '');
        if (!/wkappbot(?:-core)?(?:\.exe)?\s+skill\s+(?:edit|contribute)\b/i.test(cmd)) continue;
        const vals = new Map();
        for (const mm of cmd.matchAll(/--(add-step|text|why|replace|find)\s+(?:"((?:[^"\\]|\\.)*)"|'([^']*)')/g)) {
          const v = mm[2] !== undefined ? mm[2] : (mm[3] !== undefined ? mm[3] : '');
          if (!vals.has(mm[1])) vals.set(mm[1], []);
          vals.get(mm[1]).push(v);
        }
        const isLike = /--like\b/.test(cmd);  // seat 1202 (G18): the why of a like is a takeaway line, never a written skill step
        for (const k of ['add-step', 'text', 'why']) {
          if (k === 'why' && isLike) continue;
          if (vals.has(k)) for (const v of vals.get(k)) out.push(v);
        }
        if (vals.has('replace')) {
          const finds = vals.has('find') ? vals.get('find') : [];
          for (const r of vals.get('replace')) {
            let novel = r;
            for (const f of finds) {
              if (f && novel.includes(f)) novel = novel.split(f).join(' ');
            }
            out.push(novel);
          }
        }
      }
    }
  } catch (_) {
    return [];
  }
  return out.filter((v) => v && v.trim().length >= 12);
}

module.exports = {
  writeJsonFile,
  getSkillFile,
  resolveFilePath,
  citationTokens,
  transcriptTail,
  readSet,
  readSetCached,
  resolveReadFullPath,
  pathWasRead,
  officialMdPath,
  selfWrittenPath,
  likedIds,
  likeSetCached,
  likedIdsFromCache,
  replyParagraphs,
  contentWords,
  wordStem,
  keepRelatesToParagraph,
  commonWordRun,
  longestCommonSubstring,
  quoteSimilarity,
  quoteUseCached,
  similarEarlierQuote,
  quoteNotTooSimilar,
  addAcceptedStopQuotes,
  turnKeyOf,
  skillStoreRoots,
  siblingSkillRoots,
  selfWrittenSkillTexts,
  configure,
};
