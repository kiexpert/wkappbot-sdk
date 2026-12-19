'use strict';
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus one registry row; the seam is the registry row, ROOT wires canonical
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: .tmp/s5/selftest-s5.js runs the removal and keep cases through the real module
// tools/wkjs/guards/pre/stale-lock-sweep.js -- removes a STALE .git/index.lock on the Linux hook path.
// Before this, the stale-lock cleanup lived only on the Windows path (Invoke-WkStaleGitLockGuard.ps1, bin/wkgit-unlock.ps1) and in
// emergency9/effects.js staleLock(), which fires only when a command DELETES index.lock. A Linux seat with a dead git's lock
// was blocked on every commit. This sweep runs on every git-touching Bash PreToolUse call (registry row, mode js) and removes the
// lock only when it is at least minAgeSec old AND no git process is alive. Fail-open on every error: a throw keeps the lock.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const GIT_RE = /(?:^|[\s;&|(])git(?:\s|$)/;

// The index lock of a repo root: <root>/.git/index.lock, or for a worktree (.git is a FILE "gitdir: <path>") the lock in that gitdir.
function resolveLockPath(repoRoot) {
  wkLap('stale-lock-sweep: resolveLockPath');
  const dotGit = path.join(repoRoot, '.git');
  let st;
  try { st = fs.statSync(dotGit); } catch { return null; }
  if (st.isDirectory()) return path.join(dotGit, 'index.lock');
  if (!st.isFile()) return null;
  const m = /^gitdir:\s*(.+?)\s*$/m.exec(fs.readFileSync(dotGit, 'utf8'));
  if (!m) return null;
  return path.join(path.resolve(repoRoot, m[1]), 'index.lock');
}

// The running processes as [{pid, comm}] from /proc. null when /proc cannot be listed (macOS, Windows): the caller then keeps the lock.
function defaultProcLister() {
  wkLap('stale-lock-sweep: defaultProcLister');
  let names;
  try { names = fs.readdirSync('/proc'); } catch { return null; }
  const out = [];
  for (const n of names) {
    if (!/^\d+$/.test(n)) continue;
    try { out.push({ pid: Number(n), comm: fs.readFileSync(`/proc/${n}/comm`, 'utf8').trim() }); } catch { /* exited meanwhile */ }
  }
  return out;
}

// -> {removed: boolean, reason: string, ageSec?: number}. Removes .git/index.lock only when it is >= minAgeSec old and no
// git process is alive (own pid excluded). Never removes a younger lock, and never removes one while a git runs.
function sweepStaleIndexLock({ repoRoot, now, minAgeSec = 60, procLister = defaultProcLister } = {}) {
  wkLap('stale-lock-sweep: sweepStaleIndexLock');
  try {
    const lock = resolveLockPath(String(repoRoot || ''));
    if (!lock) return { removed: false, reason: 'no .git under repoRoot' };
    let st;
    try { st = fs.statSync(lock); } catch { return { removed: false, reason: 'no index.lock' }; }
    if (!st.isFile()) return { removed: false, reason: 'index.lock is not a regular file' };
    const t = now instanceof Date ? now.getTime() : (typeof now === 'number' ? now : Date.now());
    const ageSec = Math.trunc((t - st.mtimeMs) / 1000);
    if (ageSec < minAgeSec) return { removed: false, reason: `index.lock is ${ageSec}s old, younger than ${minAgeSec}s`, ageSec };
    const procs = procLister();
    if (!Array.isArray(procs)) return { removed: false, reason: 'cannot list processes, lock kept', ageSec };
    const live = procs.filter((p) => p && p.comm === 'git' && p.pid !== process.pid);
    if (live.length > 0) return { removed: false, reason: `live git process ${live[0].pid}, lock kept`, ageSec };
    fs.unlinkSync(lock);
    return { removed: true, reason: 'stale index.lock removed', ageSec };
  } catch (e) {
    return { removed: false, reason: `error, lock kept: ${(e && e.message) || e}` };
  }
}

// The registry guard: a git-touching shell call sweeps first, then allows. Never refuses.
function gitTouching(ctx) {
  wkLap('stale-lock-sweep: gitTouching');
  if (!SHELL_TOOLS.includes(String((ctx || {}).toolName || ''))) return false;
  return GIT_RE.test(String(((ctx || {}).toolInput || {}).command || ''));
}

module.exports = {
  sweepStaleIndexLock,
  name: 'stale-lock-sweep',
  event: 'pre',
  tag: 'stale-lock-sweep',
  order: 4.9,
  check(ctx) {
    wkLap('stale-lock-sweep: check');
    try {
      if (!gitTouching(ctx)) return { verdict: 'allow' };
      sweepStaleIndexLock({ repoRoot: ctx.repoRoot || ctx.cwd, now: new Date() });
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
};
