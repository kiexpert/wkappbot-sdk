'use strict';
// .tmp/post-ports/post-actions.js -- PROTO (not wired). Shared EXECUTOR for the action lists the post twins return.
// The twins only DECIDE. This module PERFORMS their actions, and every effect comes through env.
// Sources of the action shapes:
//   error-trap.js      appendRecord {kind,path,line} (the module's name for appendLine), setMark {kind,path,line}, selfProtect {kind,path,line}
//   wknews.js          setMarker {kind,path,json}
//   autosplit-cs.js    decide() returns an array of arms {arm,cmd,args,stampPath,writeStamp,logPath,nolaunchEnv}
//   globalmd-backup.js calls ctx.writeAtomic(path,bytes) directly; makeWriteAtomic(env) below provides that function
// Action kinds accepted by run():
//   appendLine   {kind,path,line}      append line plus newline (alias: appendRecord)
//   setMark      {kind,path,line}      overwrite the file with line
//   setMarker    {kind,path,json}      overwrite the file with json
//   writeAtomic  {kind,path,bytes}     write a temp file beside the target, then rename it over the target
//   spawn        {arm,cmd,args,stampPath,writeStamp,logPath,nolaunchEnv}   detached launch (kind implied by arm plus cmd)
//   selfProtect  {kind,path,line}      NEVER executed here; reported back as {skipped:'selfProtect'}
// Env injected by the caller: env.fs {appendFile,writeFile,rename,mkdirp,stat,readFile}, env.spawnDetached(cmd,args,opts),
//   env.now(), env.vars (for nolaunchEnv), env.roots {repoRoot,home,tempDir}.
// ALLOWLIST: a touched path must resolve inside repoRoot/.tmp, home/.claude or tempDir, or be exactly one of the
//   repo root files global-CLAUDE.md, global-AGENTS.md, global-GEMINI.md. Anything else is refused.
//   A raw path with a '..' segment is refused even when path.resolve would normalise it away.
//   LIMIT: no symlink check. env.fs has no realpath, so a symlink inside an allowed root that points outside it is NOT detected.
// FAIL-OPEN: each action runs in its own try/catch. A throwing effect is listed in errors and the rest still run.
// Process spawn and file access happen only through env; this file has no direct import of the fs or process module.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const path = require('path');

const TAG = 'post-actions';
const ATOMIC_SUFFIX = '.wkatomic-tmp';
const EXACT_REPO_FILES = ['global-CLAUDE.md', 'global-AGENTS.md', 'global-GEMINI.md'];
const KIND_ALIASES = { appendRecord: 'appendLine' };
const KNOWN_KINDS = ['appendLine', 'setMark', 'setMarker', 'writeAtomic', 'spawn', 'selfProtect'];

// Case-insensitive comparison on win32 only, as the Windows file system is.
function normCase(p) {
  wkLap('post-actions: normCase');
  return process.platform === 'win32' ? String(p).toLowerCase() : String(p);
}

// Checks the RAW string, because path.resolve has already removed any '..' segment by the time the resolved path is compared.
function hasDotDot(raw) {
  wkLap('post-actions: hasDotDot');
  return String(raw).split(/[\\/]+/).indexOf('..') >= 0;
}

function insideRoot(abs, rootAbs) {
  wkLap('post-actions: insideRoot');
  const a = normCase(abs);
  const r = normCase(rootAbs);
  return a === r || a.indexOf(r + path.sep) === 0;
}

// Returns {ok:true} or {ok:false, reason}. Pure: reads no file and performs no effect.
function judge(raw, roots) {
  wkLap('post-actions: judge');
  if (typeof raw !== 'string' || raw === '') return { ok: false, reason: 'empty path' };
  if (hasDotDot(raw)) return { ok: false, reason: 'dot-dot segment' };
  if (!roots || !roots.repoRoot || !roots.home || !roots.tempDir) return { ok: false, reason: 'roots not injected' };
  const abs = path.resolve(raw);
  const repo = path.resolve(roots.repoRoot);
  const allowedRoots = [
    path.join(repo, '.tmp'),
    path.join(path.resolve(roots.home), '.claude'),
    path.resolve(roots.tempDir),
  ];
  for (const r of allowedRoots) if (insideRoot(abs, r)) return { ok: true };
  for (const name of EXACT_REPO_FILES) {
    if (normCase(abs) === normCase(path.join(repo, name))) return { ok: true };
  }
  return { ok: false, reason: 'outside allowlist' };
}

// Creates the parent folder only when the folder itself is allowed, so an exact repo file never creates the repo root.
function ensureDir(env, dir) {
  wkLap('post-actions: ensureDir');
  if (judge(dir, env.roots).ok) env.fs.mkdirp(dir);
}

// Atomic write. The temp path is target plus ATOMIC_SUFFIX and is written only after the target passed judge(),
// so it sits beside an allowed file. A failed rename leaves the temp file behind; env.fs has no unlink to clean it.
// Concurrent writers to one target share the temp name; this proto does not serialise them.
function writeAtomic(env, target, bytes) {
  wkLap('post-actions: writeAtomic');
  const j = judge(target, env.roots);
  if (!j.ok) throw new Error('refused: ' + target + ' (' + j.reason + ')');
  ensureDir(env, path.dirname(target));
  const tmp = target + ATOMIC_SUFFIX;
  env.fs.writeFile(tmp, bytes);
  env.fs.rename(tmp, target);
}

// The function globalmd-backup.js expects as ctx.writeAtomic(path, bytes).
function makeWriteAtomic(env) {
  wkLap('post-actions: makeWriteAtomic');
  return function (target, bytes) {
    return writeAtomic(env, target, bytes);
  };
}

function kindOf(a) {
  wkLap('post-actions: kindOf');
  if (!a || typeof a !== 'object') return 'unknown';
  if (typeof a.kind === 'string') return KIND_ALIASES[a.kind] || a.kind;
  if (typeof a.arm === 'string' && typeof a.cmd === 'string') return 'spawn';
  return 'unknown';
}

function pathOf(a) {
  wkLap('post-actions: pathOf');
  return a && typeof a.path === 'string' ? a.path : '';
}

function doAppend(env, a) {
  wkLap('post-actions: doAppend');
  ensureDir(env, path.dirname(a.path));
  env.fs.appendFile(a.path, String(a.line) + '\n');
}

function doOverwrite(env, p, data) {
  wkLap('post-actions: doOverwrite');
  ensureDir(env, path.dirname(p));
  env.fs.writeFile(p, data);
}

// Spawn arm. Both the log path and the stamp path are judged before anything runs.
// The stamp is written before the launch, so a failed stamp write launches nothing and the debounce is never skipped.
// The stamp is written only when the process is actually launched, not when nolaunchEnv skips it.
function doSpawn(a, env, res) {
  wkLap('post-actions: doSpawn');
  if (!spawnAllowed(a)) { res.refused.push({ refused: String(a.cmd), reason: 'spawn command not allowlisted' }); return; }
  const lj = judge(a.logPath, env.roots);
  if (!lj.ok) { res.refused.push({ refused: a.logPath, reason: lj.reason }); return; }
  if (a.stampPath) {
    const sj = judge(a.stampPath, env.roots);
    if (!sj.ok) { res.refused.push({ refused: a.stampPath, reason: sj.reason }); return; }
  }
  const vars = env.vars || {};
  if (a.nolaunchEnv && vars[a.nolaunchEnv] === '1') {
    res.skipped.push({ skipped: 'nolaunch', arm: a.arm, env: a.nolaunchEnv });
    return;
  }
  ensureDir(env, path.dirname(a.logPath));
  if (a.writeStamp === true && a.stampPath) env.fs.writeFile(a.stampPath, String(env.now()));
  env.spawnDetached(String(a.cmd), Array.isArray(a.args) ? a.args : [], { detached: true, logPath: a.logPath });
  res.done += 1;
}

// The only processes an action may start, by arm: each arm may run its own command with its own fixed argument prefix, the exact
// launch lines of ps1 post 889-960 as autosplit-cs.js builds them. Any other arm, command or prefix is refused (a twin must not be
// able to start an arbitrary process through this executor).
function spawnAllowed(a) {
  wkLap('post-actions: spawnAllowed');
  const args = Array.isArray(a.args) ? a.args : [];
  const arm = String(a.arm || '');
  const cmd = String(a.cmd || '');
  if (arm === 'ps1-autosplit') {
    return cmd === 'powershell' && args.slice(0, 5).join(' ') === '-NoProfile -NonInteractive -ExecutionPolicy Bypass -Command'
      && typeof args[5] === 'string' && args[5].indexOf("& 'wksplit-ps1.ps1' '") === 0;
  }
  if (arm === 'cs-build') return cmd === 'cmd.exe' && args.slice(0, 3).join(' ') === '/c dotnet build';
  if (arm === 'cs-split') return cmd === 'cmd.exe' && args.slice(0, 2).join(' ') === '/c wksplit-cs.cmd';
  return false;
}

// One action. Refusals and skips are recorded on res; a throw propagates to run(), which records it in errors.
function step(a, env, res) {
  wkLap('post-actions: step');
  const kind = kindOf(a);
  if (KNOWN_KINDS.indexOf(kind) < 0) {
    res.refused.push({ refused: pathOf(a) || '(no path)', reason: 'unknown action kind' });
    return;
  }
  if (kind === 'selfProtect') {
    res.skipped.push({ skipped: 'selfProtect', path: pathOf(a) });
    return;
  }
  if (kind === 'spawn') { doSpawn(a, env, res); return; }
  const j = judge(a.path, env.roots);
  if (!j.ok) { res.refused.push({ refused: a.path, reason: j.reason }); return; }
  if (kind === 'appendLine') doAppend(env, a);
  else if (kind === 'setMark') doOverwrite(env, a.path, String(a.line));
  else if (kind === 'setMarker') doOverwrite(env, a.path, String(a.json));
  else if (kind === 'writeAtomic') writeAtomic(env, a.path, a.bytes);
  res.done += 1;
}

// Non-array input, or an empty list, returns done 0 and never throws.
function run(actions, env) {
  wkLap('post-actions: run');
  const res = { done: 0, refused: [], skipped: [], errors: [] };
  if (!Array.isArray(actions) || actions.length === 0) return res;
  const e = env || {};
  for (const a of actions) {
    try {
      step(a, e, res);
    } catch (err) {
      res.errors.push({ kind: kindOf(a), path: pathOf(a), error: String((err && err.message) || err) });
    }
  }
  return res;
}

module.exports = {
  name: TAG,
  run,
  writeAtomic,
  makeWriteAtomic,
  judge,
  _internals: { normCase, hasDotDot, insideRoot, ensureDir, kindOf, pathOf, doAppend, doOverwrite, doSpawn, step,
    ATOMIC_SUFFIX, EXACT_REPO_FILES, KNOWN_KINDS },
};
