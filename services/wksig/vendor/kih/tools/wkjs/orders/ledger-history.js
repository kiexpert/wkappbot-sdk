'use strict';
// Proto v2 for the order-ledger history branch (TODO 44, I-LEDGER WIRING (c), gaps 1-3).
// appendRow writes the row to <repo>/.tmp/orders-pending.jsonl and returns at once; the publish runs in a DETACHED
// background child (this same file, run with --drain). publishClosed queues a CLOSED row the same way; it replaces the
// OPEN row with the same id on the history branch. fetchHistory is the one bounded fetch (2000 ms, fail-open), called
// once by the session-start arm. readRows never fetches. Every reader keeps the newest row per id, where a row's rank
// is the later of its date and its closedAt.
// The session-start arm starts that fetch DETACHED (fetchHistoryDetached, run with --fetch) and never waits on the network; the rows come from a delta index keyed by blob sha.
// Drain by hand: node <this file> --drain <repo>
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, spawnSync } = require('child_process');
const { wkLap } = require('../contract');
const ledger = require('./ledger');

const HISTORY_REF = 'refs/heads/history';
const TRACKING_REF = 'refs/remotes/origin/history';
const ROWS_DIR = 'orders/rows';
const PENDING_REL = path.join('.tmp', 'orders-pending.jsonl');
const FETCH_MS = 2000;
const GIT_MS = 20000;
const DAY_MS = 86400000;
const SELF = __filename;
const IDENTITY = {
  GIT_AUTHOR_NAME: 'wkappbot-ledger', GIT_AUTHOR_EMAIL: 'ledger@wkappbot.invalid',
  GIT_COMMITTER_NAME: 'wkappbot-ledger', GIT_COMMITTER_EMAIL: 'ledger@wkappbot.invalid',
};

function defaultRunner(args, o) {
  wkLap('ledger-history: defaultRunner');
  const r = spawnSync('git', args, {
    cwd: o.cwd, env: Object.assign({}, process.env, IDENTITY, o.env || {}),
    input: o.input, encoding: 'utf8', timeout: o.timeout || GIT_MS, stdio: ['pipe', 'pipe', 'pipe'],
  });
  return {
    status: r.status === null ? 1 : r.status,
    stdout: r.stdout || '',
    stderr: r.stderr || (r.error ? String(r.error.message) : ''),
  };
}

function options(opts) {
  wkLap('ledger-history: options');
  const o = opts || {};
  const repo = path.resolve(String(o.repo || process.cwd()));
  return {
    repo,
    pendingFile: path.join(repo, PENDING_REL),
    runner: typeof o.runner === 'function' ? o.runner : defaultRunner,
    sync: o.sync === true,
  };
}

function fail(reason) {
  wkLap('ledger-history: fail');
  return { ok: false, reason: String(reason).trim() };
}

function readPending(file) {
  wkLap('ledger-history: readPending');
  let text = '';
  try { text = fs.readFileSync(file, 'utf8'); } catch (e) { return []; }
  const rows = [];
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    try {
      const r = JSON.parse(line);
      if (r && typeof r.id === 'string') rows.push(r);
    } catch (e) {
      // a torn line is skipped, never fatal
    }
  }
  return rows;
}

function writePending(file, rows) {
  wkLap('ledger-history: writePending');
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, rows.map((r) => JSON.stringify(r) + '\n').join(''), 'utf8');
}

function git(o, args, extra) {
  wkLap('ledger-history: git');
  return o.runner(args, Object.assign({ cwd: o.repo }, extra || {}));
}

// The real path of p, so /var vs /private/var (macOS) and case (Windows) compare equal; fails open to path.resolve.
function realOf(p) {
  wkLap('ledger-history: realOf');
  try { return fs.realpathSync(p); } catch (e) { return path.resolve(p); }
}

// One commit holding every given row, built in a scratch index so the working tree is never touched.
// Seat 1128: publish only when repo IS a checkout root. os.tmpdir() can sit inside the real checkout
// (TMPDIR=<repo>/.tmp), and a selftest temp root nested there ran git against the ENCLOSING repo and
// pushed seven fixture rows (seat S1 / SID-LIVE) to the live history branch.
function publish(o, rows) {
  wkLap('ledger-history: publish');
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ledger-idx-'));
  try {
    const top = git(o, ['rev-parse', '--show-toplevel']);
    if (top.status !== 0) return fail('repo is not a git checkout: ' + o.repo);
    if (realOf(top.stdout.trim()) !== realOf(o.repo)) return fail('repo is nested in another checkout: ' + o.repo);
    const ls = git(o, ['ls-remote', 'origin', HISTORY_REF]);
    if (ls.status !== 0) return fail('remote unreachable: ' + ls.stderr);
    let parent = '';
    if (ls.stdout.trim()) {
      const fe = git(o, ['fetch', '-q', 'origin', '+' + HISTORY_REF + ':' + TRACKING_REF]);
      if (fe.status !== 0) return fail('fetch failed: ' + fe.stderr);
      parent = git(o, ['rev-parse', '-q', '--verify', TRACKING_REF]).stdout.trim();
    }
    const env = { GIT_INDEX_FILE: path.join(tmp, 'index') };
    if (parent) {
      const rt = git(o, ['read-tree', parent], { env });
      if (rt.status !== 0) return fail('read-tree failed: ' + rt.stderr);
    }
    for (const row of rows) {
      const blob = git(o, ['hash-object', '-w', '--stdin'], { env, input: JSON.stringify(row) + '\n' });
      if (blob.status !== 0) return fail('hash-object failed: ' + blob.stderr);
      const ui = git(o, ['update-index', '--add', '--cacheinfo',
        '100644,' + blob.stdout.trim() + ',' + ROWS_DIR + '/' + row.id + '.json'], { env });
      if (ui.status !== 0) return fail('update-index failed: ' + ui.stderr);
    }
    const wt = git(o, ['write-tree'], { env });
    if (wt.status !== 0) return fail('write-tree failed: ' + wt.stderr);
    const cargs = ['commit-tree', wt.stdout.trim(), '-m', 'orders: ' + rows.map((r) => r.id).join(' ')];
    if (parent) cargs.push('-p', parent);
    const cm = git(o, cargs);
    if (cm.status !== 0) return fail('commit-tree failed: ' + cm.stderr);
    const commit = cm.stdout.trim();
    const push = git(o, ['push', '-q', 'origin', commit + ':' + HISTORY_REF]);
    if (push.status !== 0) return fail('push failed: ' + push.stderr);
    git(o, ['update-ref', TRACKING_REF, commit]);
    return { ok: true, commit, count: rows.length };
  } catch (e) {
    return fail('publish threw: ' + e.message);
  } finally {
    try { fs.rmSync(tmp, { recursive: true, force: true }); } catch (e) { /* scratch index only */ }
  }
}

// Publishes every pending row; on success removes exactly the published ids from the pending file.
function flush(o) {
  wkLap('ledger-history: flush');
  const pending = readPending(o.pendingFile);
  if (!pending.length) return { ok: true, count: 0, commit: '' };
  const res = publish(o, pending);
  if (!res.ok) return res;
  const done = new Set(pending.map((r) => r.id));
  writePending(o.pendingFile, readPending(o.pendingFile).filter((r) => !done.has(r.id)));
  return res;
}

function queueRow(o, row) {
  wkLap('ledger-history: queueRow');
  const pending = readPending(o.pendingFile).filter((r) => r.id !== row.id);
  pending.push(row);
  writePending(o.pendingFile, pending);
}

// Starts this file as a detached child that publishes the pending rows. The parent never waits on it.
function startDrain(o) {
  wkLap('ledger-history: startDrain');
  try {
    const child = spawn(process.execPath, [SELF, '--drain', o.repo], {
      detached: true, stdio: 'ignore', windowsHide: true, cwd: o.repo,
    });
    child.on('error', () => {});
    child.unref();
    return { ok: true, queued: true, pid: child.pid };
  } catch (e) {
    return fail('spawn failed: ' + e.message);
  }
}

function enqueue(row, opts) {
  wkLap('ledger-history: enqueue');
  if (!row || typeof row.id !== 'string' || !row.id) return fail('row needs a string id');
  const o = options(opts);
  queueRow(o, row);
  return o.sync ? flush(o) : startDrain(o);
}

// Gap 1: writes the pending row, starts the publish detached, returns at once. Never runs git in the caller.
function appendRow(row, opts) {
  wkLap('ledger-history: appendRow');
  try {
    return enqueue(row, opts);
  } catch (e) {
    return fail('appendRow threw: ' + e.message);
  }
}

// Gap 3: a CLOSED row with the same id queues behind the OPEN one and publishes the same detached way.
function publishClosed(row, opts) {
  wkLap('ledger-history: publishClosed');
  try {
    if (!row || row.state !== 'CLOSED') return fail('publishClosed needs a CLOSED row');
    return enqueue(row, opts);
  } catch (e) {
    return fail('publishClosed threw: ' + e.message);
  }
}

function drainPending(opts) {
  wkLap('ledger-history: drainPending');
  try {
    return flush(options(opts));
  } catch (e) {
    return fail('drainPending threw: ' + e.message);
  }
}

// Gap 2: the one bounded fetch, called once by the session-start arm. Fail-open: a timeout or error is ok:false.
function fetchHistory(opts) {
  wkLap('ledger-history: fetchHistory');
  try {
    const o = options(opts);
    const r = git(o, ['fetch', '-q', '--no-tags', 'origin', '+' + HISTORY_REF + ':' + TRACKING_REF], { timeout: FETCH_MS });
    return r.status === 0 ? { ok: true } : fail('fetch failed: ' + r.stderr);
  } catch (e) {
    return fail('fetchHistory threw: ' + e.message);
  }
}

function rankOf(r) {
  wkLap('ledger-history: rankOf');
  const ts = [Date.parse(r.date), Date.parse(r.closedAt)].filter((t) => Number.isFinite(t));
  return ts.length ? Math.max(...ts) : 0;
}

// Newest rank wins per id; on a tie the row offered later wins.
function keepNewest(best, r) {
  wkLap('ledger-history: keepNewest');
  if (!r || typeof r.id !== 'string') return;
  const cur = best.get(r.id);
  if (!cur || rankOf(r) >= rankOf(cur)) best.set(r.id, r);
}

// Branch rows, then pending rows, newest per id. Reads only what is already local: it never fetches and never throws.
// Branch rows as the git history holds them, kept in a DELTA INDEX (owner order via spokesman 1207, 2026-12-06): one entry
// per row path keyed by its git blob sha, in <repo>/.tmp/ledger-rows-index.json. The tracking ref sha is read without
// spawning (loose ref file, then packed-refs, then rev-parse as the fallback). An unchanged sha is a hit with 0 spawns; a
// changed sha runs ONE git ls-tree, keeps every entry whose blob sha is unchanged and reads only the new blobs through ONE
// git cat-file --batch, so a miss costs at most 2 spawns whatever the row count. Any fault takes the live per-row read.
const INDEX_REL = path.join('.tmp', 'ledger-rows-index.json');
const INDEX_VERSION = 2;
const FETCH_STAMP_REL = path.join('.tmp', 'ledger-fetch-stamp.json');
const FETCH_STAMP_MS = 60000;
const SHA_RX = /^[0-9a-f]{40}$/;

function branchRowsLive(o) {
  wkLap('ledger-history: branchRowsLive');
  const rows = [];
  const ls = git(o, ['ls-tree', '-r', '--name-only', TRACKING_REF, '--', ROWS_DIR]);
  if (ls.status === 0) {
    for (const p of ls.stdout.split('\n').filter(Boolean)) {
      const show = git(o, ['show', TRACKING_REF + ':' + p]);
      if (show.status !== 0) continue;
      try {
        rows.push(JSON.parse(show.stdout));
      } catch (e) {
        // a bad row file is skipped, never fatal
      }
    }
  }
  return rows;
}

// The common git dir of a checkout or linked worktree, found by reading files only. '' when it cannot be told.
function commonGitDir(repo) {
  wkLap('ledger-history: commonGitDir');
  const dot = path.join(repo, '.git');
  let st;
  try { st = fs.statSync(dot); } catch (e) { return ''; }
  if (st.isDirectory()) return dot;
  const m = /^gitdir:\s*(.+?)\s*$/m.exec(fs.readFileSync(dot, 'utf8'));
  if (!m) return '';
  const gd = path.resolve(repo, m[1]);
  let rel = '';
  try { rel = fs.readFileSync(path.join(gd, 'commondir'), 'utf8').trim(); } catch (e) { return gd; }
  return rel ? path.resolve(gd, rel) : gd;
}

// The tracking ref sha without spawning: the loose ref file, then packed-refs; rev-parse only when both are silent.
function refSha(o) {
  wkLap('ledger-history: refSha');
  try {
    const dir = commonGitDir(o.repo);
    if (dir) {
      try {
        const s = fs.readFileSync(path.join(dir, TRACKING_REF), 'utf8').trim();
        if (SHA_RX.test(s)) return s;
      } catch (e) {
        // no loose ref: packed-refs next
      }
      try {
        for (const line of fs.readFileSync(path.join(dir, 'packed-refs'), 'utf8').split('\n')) {
          if (line.endsWith(' ' + TRACKING_REF) && SHA_RX.test(line.slice(0, 40))) return line.slice(0, 40);
        }
      } catch (e) {
        // no packed-refs file: rev-parse below
      }
    }
  } catch (e) {
    // an unreadable git dir falls through to rev-parse
  }
  const head = git(o, ['rev-parse', '-q', '--verify', TRACKING_REF]);
  return head.status === 0 ? head.stdout.trim() : '';
}

function readIndex(file) {
  wkLap('ledger-history: readIndex');
  try {
    const c = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (c && c.version === INDEX_VERSION && SHA_RX.test(String(c.sha)) && c.files && typeof c.files === 'object') return c;
  } catch (e) {
    // no index yet, or a corrupt one: rebuilt below
  }
  return null;
}

function writeIndex(file, idx) {
  wkLap('ledger-history: writeIndex');
  try {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    const tmp = file + '.' + process.pid + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(idx));
    fs.renameSync(tmp, file);
  } catch (e) {
    // an unwritable index never changes the rows
  }
}

// ls-tree -r output lines "<mode> blob <sha>\t<path>" as {blob, path}.
function parseTree(text) {
  wkLap('ledger-history: parseTree');
  const out = [];
  for (const line of String(text).split('\n')) {
    const m = /^\d+ blob ([0-9a-f]{40})\t(.+)$/.exec(line);
    if (m) out.push({ blob: m[1], path: m[2] });
  }
  return out;
}

// git cat-file --batch output for the wanted blobs in order: "<sha> blob <size>\n<bytes>\n" each; a missing blob has one line.
// Sizes count bytes, so the text is walked as a UTF-8 buffer (a valid UTF-8 round trip is exact).
function parseBatch(text, need) {
  wkLap('ledger-history: parseBatch');
  const buf = Buffer.from(String(text), 'utf8');
  const got = new Map();
  let pos = 0;
  for (const e of need) {
    const nl = buf.indexOf(10, pos);
    if (nl < 0) break;
    const head = buf.toString('utf8', pos, nl).split(' ');
    pos = nl + 1;
    if (head[1] !== 'blob') continue;
    const size = Number(head[2]);
    if (!Number.isFinite(size) || pos + size > buf.length) break;
    got.set(e.blob, buf.toString('utf8', pos, pos + size));
    pos += size + 1;
  }
  return got;
}

// The delta read: one ls-tree, then one cat-file --batch for the blobs the cached index does not hold.
function indexDelta(o, sha, prev) {
  wkLap('ledger-history: indexDelta');
  const ls = git(o, ['ls-tree', '-r', sha, '--', ROWS_DIR]);
  if (ls.status !== 0) return null;
  const files = {};
  const need = [];
  for (const e of parseTree(ls.stdout)) {
    const was = prev && prev.files[e.path];
    if (was && was.b === e.blob) files[e.path] = was;
    else need.push(e);
  }
  if (need.length) {
    const cb = git(o, ['cat-file', '--batch'], { input: need.map((e) => e.blob).join('\n') + '\n' });
    if (cb.status !== 0) return null;
    const got = parseBatch(cb.stdout, need);
    for (const e of need) {
      if (!got.has(e.blob)) continue;
      let row = null;
      try { row = JSON.parse(got.get(e.blob)); } catch (x) { row = null; }
      files[e.path] = { b: e.blob, r: row };
    }
  }
  return { version: INDEX_VERSION, sha, files };
}

function indexRows(idx) {
  wkLap('ledger-history: indexRows');
  return Object.values(idx.files).map((f) => f.r).filter((r) => r && typeof r === 'object');
}

function branchRowsCached(o) {
  wkLap('ledger-history: branchRowsCached');
  try {
    const sha = refSha(o);
    if (!sha) return branchRowsLive(o);
    const file = path.join(o.repo, INDEX_REL);
    const prev = readIndex(file);
    if (prev && prev.sha === sha) return indexRows(prev);
    const next = indexDelta(o, sha, prev);
    if (!next) return branchRowsLive(o);
    writeIndex(file, next);
    return indexRows(next);
  } catch (e) {
    return branchRowsLive(o);
  }
}

// The hook never waits on the network: the bounded fetch runs as a detached child (this same file, --fetch), and the next
// call finds the moved ref and does the delta read. A short stamp is only a spawn rate limit.
function fetchHistoryDetached(opts) {
  wkLap('ledger-history: fetchHistoryDetached');
  try {
    const o = options(opts);
    const x = opts || {};
    const now = typeof x.nowMs === 'number' ? x.nowMs : Date.now();
    const stamp = path.join(o.repo, FETCH_STAMP_REL);
    try {
      const st = JSON.parse(fs.readFileSync(stamp, 'utf8'));
      if (st && now - Number(st.at) < FETCH_STAMP_MS) return { ok: true, skipped: true };
    } catch (e) {
      // no stamp yet
    }
    try {
      fs.mkdirSync(path.dirname(stamp), { recursive: true });
      fs.writeFileSync(stamp, JSON.stringify({ at: now }));
    } catch (e) {
      // an unwritable stamp only loses the rate limit
    }
    const spawner = typeof x.spawner === 'function' ? x.spawner : spawn;
    const child = spawner(process.execPath, [SELF, '--fetch', o.repo], {
      detached: true, stdio: 'ignore', windowsHide: true, cwd: o.repo,
    });
    if (child && typeof child.on === 'function') child.on('error', () => {});
    if (child && typeof child.unref === 'function') child.unref();
    return { ok: true, started: true };
  } catch (e) {
    return fail('fetchHistoryDetached threw: ' + e.message);
  }
}

function readRows(opts) {
  wkLap('ledger-history: readRows');
  const best = new Map();
  try {
    const o = options(opts);
    for (const r of branchRowsCached(o)) keepNewest(best, r);
    for (const r of readPending(o.pendingFile)) keepNewest(best, r);
  } catch (e) {
    // fail open: return whatever was read
  }
  return [...best.values()];
}

// The rows the arm lists: the local ledger's OPEN rows and the history rows, newest per id, kept when OPEN and inside the window.
function openMerged(localFile, opts, days, now) {
  wkLap('ledger-history: openMerged');
  const t = typeof now === 'number' ? now : Date.now();
  const span = Number(days) * DAY_MS;
  const best = new Map();
  for (const r of ledger.openRows(localFile, days, t)) keepNewest(best, r);
  for (const r of readRows(opts)) keepNewest(best, r);
  return [...best.values()].filter((r) => {
    if (r.state !== 'OPEN') return false;
    const at = Date.parse(r.date);
    return Number.isFinite(at) && t - at <= span;
  });
}

if (require.main === module) {
  const i = process.argv.indexOf('--drain');
  if (i >= 0 && process.argv[i + 1]) process.exitCode = drainPending({ repo: process.argv[i + 1] }).ok ? 0 : 1;
  const f = process.argv.indexOf('--fetch');
  if (f >= 0 && process.argv[f + 1]) process.exitCode = fetchHistory({ repo: process.argv[f + 1] }).ok ? 0 : 1;
}

module.exports = {
  appendRow, publishClosed, drainPending, fetchHistory, fetchHistoryDetached, readRows, openMerged,
  HISTORY_REF, TRACKING_REF, ROWS_DIR, FETCH_MS, FETCH_STAMP_MS,
  _internal: { options, refSha, branchRowsLive, branchRowsCached },
};
