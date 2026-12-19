'use strict';
// tools/wkjs/guards/pre/emergency9/effects.js -- the three emergency9 checks that act on the filesystem, ported from
// tools/emergency9-quarantine/: Invoke-WkE9SandboxQuarantine.ps1 (E3 sandbox quarantine: the first destroy of a .tmp
// or -proto/-probe file renames it to <name>-freedelete.txt), Test-WkDeleteBackupOk.ps1 (E3 delete-backup: a verified
// .bak copy before rm/del/git rm) and Invoke-WkStaleGitLockGuard.ps1 (E19: a delete of .git/index.lock is always refused,
// and the harness removes the lock itself when it is stale).
//
// fx = {base, act, now, gitProcStarts}. base: the directory relative targets resolve against (the ps1 resolves against
// the hub's current directory, which is the payload cwd). act: false means DO NOT TOUCH THE DISK -- a shadow row (the
// ps1 hub already acted) or a dry run; the verdict is the one the ps1 reaches by acting. gitProcStarts: Date[] of the
// running git processes, or null to enumerate them.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const cp = require('child_process');
const { wkLap } = require('../../../contract');

const DOC = ' -> wkappbot skill read ';

function rxi(src) {
  wkLap('emergency9-fx: rxi');
  return new RegExp(src, 'i');
}

// PowerShell's String.Trim('"', "'") -- strips either quote from both ends.
function trimQuotes(s) {
  wkLap('emergency9-fx: trimQuotes');
  return String(s).replace(/^["']+/, '').replace(/["']+$/, '');
}

function abs(fx, p) {
  wkLap('emergency9-fx: abs');
  return path.resolve(fx.base || process.cwd(), p);
}

function isLeaf(p) {
  wkLap('emergency9-fx: isLeaf');
  try { return fs.statSync(p).isFile(); } catch { return false; }
}

// E3 sandbox quarantine -> {action: 'none'|'allow'|'renamed', original, newPath}
function sandboxQuarantine(cmd, head, fx) {
  wkLap('emergency9-fx: sandboxQuarantine');
  const res = { action: 'none', original: null, newPath: null };
  if (!cmd) return res;
  const destroy = String.raw`(?:git\s+)?(?:rm|Remove-Item|mv|Move-Item|Rename-Item|ren|del|erase|unlink|cp|Copy-Item)\b`;
  if (!rxi(head + destroy).test(cmd)) return res;
  const after = cmd.replace(rxi(head + destroy), '').trim();
  const tokens = after.split(/\s+/).filter((t) => t !== '').filter((t) => !t.startsWith('-')).map(trimQuotes);
  if (tokens.length !== 1) return res;
  const target = tokens[0];
  const isTmp = /\.tmp[/\\]/i.test(target);
  const isProto = /-(?:proto|probe|haiku|sonnet|opus)\d*\.[A-Za-z0-9]+$/i.test(target.replace(/-freedelete\.txt$/i, ''));
  if (!isTmp && !isProto) return res;
  if (/-freedelete\.txt$/i.test(target)) return { action: 'allow', original: target, newPath: null };
  const newPath = target + '-freedelete.txt';
  const full = abs(fx, target);
  if (!isLeaf(full)) {
    // A shadow row runs AFTER the ps1 hub, which has already renamed the target: predict what the ps1 did.
    if (!fx.act && isLeaf(full + '-freedelete.txt')) return { action: 'renamed', original: target, newPath };
    return res;
  }
  if (fx.act) fs.renameSync(full, full + '-freedelete.txt');
  return { action: 'renamed', original: target, newPath };
}

// Get-WkDeleteTargets -- every path an rm/Remove-Item/del/git rm names (no wildcard or variable), deduplicated.
function deleteTargets(cmd) {
  wkLap('emergency9-fx: deleteTargets');
  if (!cmd || !cmd.trim()) return [];
  const out = [];
  const re = /(?:^|[;&|]\s*)(?:Remove-Item|rm|del|git\s+rm)\b(?<args>[^;&|]*)/gi;
  let m;
  while ((m = re.exec(cmd)) !== null) {
    const toks = (m.groups.args.match(/"[^"]+"|'[^']+'|\S+/g) || []).map(trimQuotes).filter((t) => !t.startsWith('-'));
    for (const t of toks) if (!/[*?$%]/.test(t) && !out.includes(t)) out.push(t);
    if (m.index === re.lastIndex) re.lastIndex++;
  }
  return out;
}

function stamp(d) {
  wkLap('emergency9-fx: stamp');
  const z = (n, w = 2) => String(n).padStart(w, '0');
  return `${d.getFullYear()}${z(d.getMonth() + 1)}${z(d.getDate())}-${z(d.getHours())}${z(d.getMinutes())}${z(d.getSeconds())}.${z(d.getMilliseconds(), 3)}`;
}

function sha256(p) {
  wkLap('emergency9-fx: sha256');
  return crypto.createHash('sha256').update(fs.readFileSync(p)).digest('hex').toUpperCase();
}

// Backup-WkPreDeleteTargets -- null on success (or nothing to back up), else the refusal reason.
function backupTarget(target, fx) {
  wkLap('emergency9-fx: backupTarget');
  try {
    if (!target || !target.trim()) return null;
    const full = abs(fx, target);
    if (!isLeaf(full)) return null;
    if (!fx.act) return null; // the ps1 hub already made the copy; a dry verdict assumes the ordinary success
    const bakDir = path.join(path.dirname(full), '.bak');
    fs.mkdirSync(bakDir, { recursive: true });
    const bak = path.join(bakDir, `${path.basename(full)}.${stamp(fx.now || new Date())}.bak`);
    fs.copyFileSync(full, bak);
    if (!isLeaf(bak)) return `[delete-backup] BLOCKED: backup copy failed to be created at ${bak}`;
    const a = sha256(full);
    const b = sha256(bak);
    if (a !== b) return `[delete-backup] BLOCKED: backup SHA256 hash mismatch. Original: ${a}, Backup: ${b}`;
    return null;
  } catch (e) {
    return `[delete-backup] BLOCKED: ${(e && e.message) || e}`;
  }
}

// Test-WkDeleteBackupOk -- the refusal reason of the first target whose backup failed, else null.
function deleteBackup(cmd, fx) {
  wkLap('emergency9-fx: deleteBackup');
  try {
    for (const t of deleteTargets(cmd)) {
      if (/-proto\.ps1$/.test(t)) continue;
      const r = backupTarget(t, fx);
      if (r) return r;
    }
    return null;
  } catch (e) {
    return `[delete-backup] BLOCKED: ${(e && e.message) || e}`;
  }
}

// Start times of the running git processes (Get-Process -Name git). An unknown platform or a failed listing yields one
// epoch-2000 start -- the value the ps1 substitutes for an unreadable StartTime: a holder, so nothing is deleted.
function listGitStarts() {
  wkLap('emergency9-fx: listGitStarts');
  const unknown = [new Date('2000-01-01T00:00:00')];
  if (process.platform === 'win32') return unknown;
  try {
    const r = cp.spawnSync('ps', ['-A', '-o', 'lstart=,comm='], { encoding: 'utf8', timeout: 400 });
    if (r.error || r.status !== 0) return unknown;
    const out = [];
    for (const line of String(r.stdout).split('\n')) {
      const m = /^\s*(\S+\s+\S+\s+\d+\s+[\d:]+\s+\d{4})\s+(.*)$/.exec(line);
      if (!m) continue;
      if (path.basename(m[2].trim()) !== 'git') continue;
      const d = new Date(m[1]);
      out.push(isNaN(d) ? unknown[0] : d);
    }
    return out;
  } catch { return unknown; }
}

// Get-WkIndexLockTarget -- the repo a delete of .git/index.lock names, or null when the command is not one.
function indexLockTarget(cmd) {
  wkLap('emergency9-fx: indexLockTarget');
  if (!cmd || !cmd.trim()) return null;
  if (!/(?:^|[;&|]\s*)(?:Remove-Item|rm|del|erase|unlink)\b/i.test(cmd)) return null;
  const m = /(?<p>[^\s"'\x60;|&]*?)[\\/]?\.git[\\/]index\.lock/i.exec(cmd);
  if (!m) return null;
  let p = trimQuotes(m.groups.p || '');
  if (!p.trim()) p = '.';
  return p;
}

// Invoke-WkStaleGitLockGuard -- null when the command deletes no index.lock, else the refusal text (always a refusal).
function staleLock(cmd, fx, minAgeSec = 60) {
  wkLap('emergency9-fx: staleLock');
  const repo = indexLockTarget(cmd);
  if (repo === null) return null;
  const tag = '[emergency9:E19-stale-index-lock]';
  try {
    const root = abs(fx, repo);
    if (!fs.existsSync(root)) throw new Error(`Cannot find path '${root}' because it does not exist.`);
    const lockPath = path.join(root, '.git', 'index.lock');
    if (!isLeaf(lockPath)) return `${tag} BLOCKED: there is no index.lock at ${lockPath}, so nothing needs deleting. Run your git command again (wkpush.sh -m FILES)${DOC}git-blocked-land-it`;
    const mtime = fs.statSync(lockPath).mtime;
    const now = fx.now || new Date();
    const age = Math.trunc((now - mtime) / 1000);
    const starts = fx.gitProcStarts || listGitStarts();
    const holders = starts.filter((s) => s.getTime() <= mtime.getTime() + 5000);
    if (age < minAgeSec) return `${tag} BLOCKED: the index.lock is only ${age}s old, so another git is probably working. Nothing was deleted. Wait 20 seconds and run the same command again; never delete it by hand${DOC}git-blocked-land-it`;
    if (holders.length > 0) return `${tag} BLOCKED: a git process started before this lock and may still hold it, so nothing was deleted. Wait 20 seconds and run the same command again${DOC}git-blocked-land-it`;
    if (fx.act) {
      fs.unlinkSync(lockPath);
      const logDir = path.join(root, '.tmp');
      fs.mkdirSync(logDir, { recursive: true });
      const iso = new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, 19);
      fs.appendFileSync(path.join(logDir, 'wkgit-unlock.log'), `${iso} removed stale ${lockPath} age=${age}s by the harness guard\n`, 'utf8');
    }
    return `${tag} BLOCKED, NOTHING TO APPROVE: the harness itself removed the stale index.lock (age ${age}s, no git process could hold it). Your delete command was not run because it is already done. Run your git command again now (wkpush.sh -m FILES)${DOC}git-blocked-land-it`;
  } catch (e) {
    return `${tag} BLOCKED: could not inspect the lock (${(e && e.message) || e}). Wait 20 seconds and run your git command again${DOC}git-blocked-land-it`;
  }
}

module.exports = { sandboxQuarantine, deleteTargets, deleteBackup, indexLockTarget, staleLock, listGitStarts };
