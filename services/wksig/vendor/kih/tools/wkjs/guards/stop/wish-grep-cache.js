// wkappbot skill read harness-stop-guard  # Usage: the wish filters run at every Stop; their git grep sweeps owned ~1 s of it
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam in stop-frame.js; a missing module runs the raw git grep
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: wish-grep-cache.selftest.js proves hit, invalidation and fail-open
// wish-grep-cache -- a verdict-preserving cache for the two `git grep` sweeps of the Stop wish filters
// (stop-frame.js wishWiredFilter and trackedNamesWithCaller). A `git grep` answer is a pure function of its argv and
// the tracked files' content, so the cache key is argv + HEAD + the dirty tracked files (path, size, mtime). Any
// change to a tracked file or to HEAD changes the key, so the answer is recomputed and the verdict is unchanged.
// FAIL DIRECTION: any problem (no git, unreadable cache, write failure) runs the real git grep -- never a stale answer.
'use strict';
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawnSync } = require('child_process');

const MAX_ENTRIES = 8;
const sha = (s) => crypto.createHash('sha1').update(s).digest('hex');

function git(repo, args) {
  wkLap('wish-grep-cache: git');
  const r = spawnSync('git', ['-C', repo, ...args], { encoding: 'utf8', timeout: 4000, windowsHide: true, maxBuffer: 8 * 1024 * 1024 });
  if (r.error || r.status !== 0) return null;
  return String(r.stdout || '');
}

// the state a git grep answer depends on: HEAD plus every dirty tracked path with its size and mtime
function stateKey(repo) {
  wkLap('wish-grep-cache: stateKey');
  const head = git(repo, ['rev-parse', 'HEAD']);
  const st = git(repo, ['-c', 'core.quotepath=false', 'status', '--porcelain', '-uno']);
  if (head === null || st === null) return null;
  const parts = [head.trim()];
  for (const ln of st.split(/\r?\n/)) {
    if (!ln.trim()) continue;
    const p = ln.slice(3).replace(/^.* -> /, '').replace(/^"|"$/g, '');
    let sig = 'gone';
    try { const s = fs.statSync(path.join(repo, p)); sig = s.size + ':' + s.mtimeMs; } catch (_) {}
    parts.push(ln.slice(0, 2) + p + '|' + sig);
  }
  return sha(parts.join('\n'));
}

// run(args) is the caller's own gitRun; the cache wraps it for a `grep` argv with `-C repo` and passes anything else through
function cachedGrep(args, run, opts) {
  wkLap('wish-grep-cache: cachedGrep');
  try {
    const o = opts || {};
    const ci = args.indexOf('-C');
    if (process.env.WKJS_NO_GREP_CACHE === '1' || ci < 0 || args.indexOf('grep') < 0) return run(args);
    const repo = args[ci + 1];
    const state = stateKey(repo);
    if (state === null) return run(args);
    const dir = o.dir || os.tmpdir();
    const file = path.join(dir, 'wkjs-gitgrep-' + sha(String(repo).toLowerCase()).slice(0, 12) + '.json');
    const key = sha(JSON.stringify(args) + '\0' + state);
    let store = { entries: [] };
    try { const j = JSON.parse(fs.readFileSync(file, 'utf8')); if (j && Array.isArray(j.entries)) store = j; } catch (_) {}
    const hit = store.entries.find((e) => e && e.key === key);
    if (hit) return { status: hit.status, out: String(hit.out) };
    const r = run(args);
    if (r && (r.status === 0 || r.status === 1)) {
      store.entries = [{ key, status: r.status, out: r.out }, ...store.entries.filter((e) => e && e.key !== key)].slice(0, MAX_ENTRIES);
      try { fs.writeFileSync(file + '.' + process.pid + '.tmp', JSON.stringify(store)); fs.renameSync(file + '.' + process.pid + '.tmp', file); } catch (_) {}
    }
    return r;
  } catch (_) { return run(args); }
}

module.exports = { cachedGrep, stateKey };
