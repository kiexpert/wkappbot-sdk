'use strict';
// .tmp/post-ports/autosplit-cs.js -- PROTO (not wired). JS twin of the three background arms of
// tools/wkharness-claude-post.ps1 lines 886-960:
//   ARM ps1-autosplit : .ps1 over 400 lines -> wksplit-ps1.ps1 (deterministic splitter), no stamp.
//   ARM cs-build      : .cs -> dotnet build of the nearest .csproj, debounced 90s by a per-project stamp.
//   ARM cs-split      : .cs over 400 lines -> wksplit-cs.cmd -m 100, no stamp.
// Event: post. Wire into tools/wkjs/guards/post/ only after ROOT verification.
// DECISION ONLY: decide() returns the actions. The caller launches each one (detached, output to logPath),
//   honours the WKHARNESS_CS_NOLAUNCH=1 switch named by nolaunchEnv, and writes the stamp when writeStamp is set.
//   This module never launches a process and never writes a file.
// notesOf() returns the ps1 stderr lines (each exactly the string the ps1 hands to WriteLine, leading or trailing
//   newline and the '  -> ' prefix included). contextOf() returns the [harness:cs-analyze] additionalContext line the ps1
//   emits as a second hookSpecificOutput when the cs-build arm fires. NOTE: post-runner.js does not read contextOf()
//   yet, so that line is not delivered until the runner forwards it as context.
// TRIGGER: the ps1 runs these arms only for the state its syntax block passed (a .ps1 that parsed, a .cs whose file and
//   backup exist), whatever tool wrote it (Edit, Write, Update, and Bash/PowerShell writes the PreToolUse hook arms).
//   syntax-rollback-ps1.js (order 79) consumes that state and records it; decide() uses that record when the guard ran for
//   this session id. When it did not run (a shadow row, a selftest), the payload is the fallback trigger: an edit tool
//   (Edit, Write, MultiEdit, Update) with tool_input.file_path.
// ROOT: the ps1 puts the output folder under the git toplevel of the FILE's folder, else under Get-Location (the hook's cwd,
//   which the payload reports as cwd). Here: the nearest folder above the file holding .git, else input.cwd, else
//   input.repoRoot. KNOWN DIFFERENCE: a root outside input.repoRoot (a file in another repo) is replaced by input.repoRoot,
//   since post-actions.js refuses a log path outside its roots and nothing would launch.
// INJECTED fs: exists(p), lineCount(p) -> number or -1, statMtime(p) -> ms or undefined,
//   plus optional listDir(d) -> names, onPath(name) -> bool, tmpDir() -> string, now() -> ms.
// FAIL-OPEN: a throw or a missing payload returns [].
// KNOWN DIFFERENCES (left on purpose):
//   1. a single quote in the file or output path is doubled inside the -Command string; the ps1 pastes it raw, so a path
//      with a quote breaks (or injects into) its splitter command line.
//   2. fallback trigger only (no syntax-rollback-ps1 run): MultiEdit and a Write that creates a new file trigger here; the
//      ps1 PreToolUse arms neither (no backup, so no state).
//   3. runner side (post-actions.js, not this file): under WKHARNESS_CS_NOLAUNCH=1 the ps1 still writes the 90 s stamp, the
//      runner does not; the ps1 creates the .cs output folder even when no arm fires, the runner only for a launched arm.
// Selftest: autosplit-cs.selftest.js and autosplit-cs.notes.selftest.js (both directions, injected fs, no spawn).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const path = require('path');
const os = require('os');

const TAG = 'autosplit-cs';
const PS1_CAP = 400;
const CS_CAP = 400;
const DEBOUNCE_SEC = 90;
const SOURCE_EXT = new Set(['.ps1', '.cs']);
const EDIT_TOOLS = new Set(['Edit', 'Write', 'MultiEdit', 'Update']);
const SPLIT_REL = path.join('.tmp', 'wkharness-split');
const NOLAUNCH_ENV = 'WKHARNESS_CS_NOLAUNCH';

const NL = String.fromCharCode(10);
const BS = String.fromCharCode(92);

function filePathOf(input) {
  wkLap('autosplit-cs: filePathOf');
  const t = input && input.tool_input;
  return t && typeof t.file_path === 'string' ? t.file_path : '';
}

function insideOf(child, parent) {
  wkLap('autosplit-cs: insideOf');
  const rel = path.relative(path.resolve(parent), path.resolve(child));
  return rel === '' || (!!rel && rel.split(path.sep)[0] !== '..' && !path.isAbsolute(rel));
}

// git rev-parse --show-toplevel of the file's folder: the nearest folder holding .git (a folder or a worktree file).
function gitTopOf(dir, fs) {
  wkLap('autosplit-cs: gitTopOf');
  let d = dir;
  for (let i = 0; i < 64 && d; i++) {
    if (fs.exists(path.join(d, '.git'))) return d;
    const up = path.dirname(d);
    if (up === d) break;
    d = up;
  }
  return '';
}

function repoRootOf(input, fp, fs) {
  wkLap('autosplit-cs: repoRootOf');
  const allowed = String(input.repoRoot || '');
  const want = gitTopOf(path.dirname(fp), fs) || String(input.cwd || '') || allowed || path.dirname(fp);
  if (allowed && !insideOf(want, allowed)) return allowed;
  return want;
}

function outDirOf(root, fp) {
  wkLap('autosplit-cs: outDirOf');
  return path.join(root, SPLIT_REL, path.basename(fp));
}

// A value inside a PowerShell single-quoted string: a quote is doubled.
function psQuote(v) {
  wkLap('autosplit-cs: psQuote');
  return "'" + String(v).split("'").join("''") + "'";
}

function ps1Plan(fp, root, fs, plan) {
  wkLap('autosplit-cs: ps1Plan');
  const n = fs.lineCount(fp);
  if (!(n > PS1_CAP)) return;
  if (typeof fs.onPath === 'function' && !fs.onPath('wksplit-ps1.ps1')) return;
  const outDir = outDirOf(root, fp);
  plan.notes.push(NL + '[harness:auto-split] File exceeds 400 lines (' + n + ' lines). Running SPLIT-FIRST analysis...');
  plan.notes.push('  -> Split artifact will be available at: ' + outDir + NL);
  plan.arms.push({
    arm: 'ps1-autosplit',
    cmd: 'powershell',
    args: ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command',
      "& 'wksplit-ps1.ps1' " + psQuote(fp) + ' -OutputDir ' + psQuote(outDir)],
    stampPath: null,
    writeStamp: false,
    logPath: path.join(outDir, 'split.log'),
    nolaunchEnv: null,
    lineCount: n
  });
}

function findCsproj(dir, fs) {
  wkLap('autosplit-cs: findCsproj');
  let d = dir;
  for (let i = 0; i < 12 && d; i++) {
    const names = typeof fs.listDir === 'function' ? (fs.listDir(d) || []) : [];
    const hit = names.find((n) => /\.csproj$/i.test(n));
    if (hit) return path.join(d, hit);
    const up = path.dirname(d);
    if (up === d) break;
    d = up;
  }
  return null;
}

function stampFor(csproj, fs) {
  wkLap('autosplit-cs: stampFor');
  const key = csproj.replace(/[^A-Za-z0-9]/g, '_');
  const tmp = typeof fs.tmpDir === 'function' ? fs.tmpDir() : os.tmpdir();
  return path.join(tmp, 'wkhpost_csbuild_' + key + '.stamp');
}

function stampFresh(stamp, fs) {
  wkLap('autosplit-cs: stampFresh');
  if (!fs.exists(stamp)) return false;
  const m = fs.statMtime(stamp);
  if (typeof m !== 'number') return false;
  const now = typeof fs.now === 'function' ? fs.now() : Date.now();
  return (now - m) / 1000 < DEBOUNCE_SEC;
}

function csPlan(fp, root, fs, plan) {
  wkLap('autosplit-cs: csPlan');
  const leaf = path.basename(fp);
  const outDir = outDirOf(root, fp);
  const csproj = findCsproj(path.dirname(fp), fs);
  if (csproj) {
    const stamp = stampFor(csproj, fs);
    if (!stampFresh(stamp, fs)) {
      const buildLog = path.join(outDir, 'build.log');
      plan.notes.push(NL + '[harness:cs-syntax] compiler check: dotnet build ' + path.basename(csproj) + ' (background)');
      plan.notes.push('  -> build result -> ' + buildLog);
      plan.context.push('[harness:cs-analyze] ' + leaf + ': C# compiler check (dotnet build) running in background -> .tmp/wkharness-split/' + leaf +
        '/build.log. If over 400 lines, partial-class split analysis (wksplit-cs) also ran -> split.log; consider splitting this file.');
      plan.arms.push({
        arm: 'cs-build',
        cmd: 'cmd.exe',
        args: ['/c', 'dotnet', 'build', csproj, '--nologo', '-clp:ErrorsOnly'],
        stampPath: stamp,
        writeStamp: true,
        logPath: buildLog,
        nolaunchEnv: NOLAUNCH_ENV
      });
    }
  } else {
    plan.notes.push(NL + '[harness:cs-syntax] no .csproj above ' + leaf + ' -- compiler check skipped');
  }
  const lines = fs.lineCount(fp);
  if (!(lines > CS_CAP)) return;
  const splitLog = path.join(outDir, 'split.log');
  if (typeof fs.onPath === 'function' && !fs.onPath('wksplit-cs.cmd')) {
    plan.notes.push('  -> wksplit-cs not on PATH; split skipped' + NL);
    return;
  }
  plan.notes.push('[harness:auto-split] .cs exceeds 400 lines (' + lines + '). Running partial-class split (wksplit-cs -m 100, background)...');
  plan.notes.push('  -> split artifacts: .tmp' + BS + leaf + BS + '  (log: ' + splitLog + ')' + NL);
  plan.arms.push({
    arm: 'cs-split',
    cmd: 'cmd.exe',
    args: ['/c', 'wksplit-cs.cmd', fp, '-m', '100'],
    stampPath: null,
    writeStamp: false,
    logPath: splitLog,
    nolaunchEnv: NOLAUNCH_ENV,
    lineCount: lines
  });
}

// The files to plan for: the record of syntax-rollback-ps1 when it ran for this session, else the payload (fallback).
function targetsOf(input) {
  wkLap('autosplit-cs: targetsOf');
  let rec = null;
  try {
    const sid = String(input.session_id || input.sessionId || '');
    if (sid) rec = require('./syntax-rollback-ps1').splitCandidates(sid);
  } catch (_) { rec = null; }
  if (Array.isArray(rec)) {
    return rec.map((c) => String((c && c.filePath) || '')).filter((fp) => fp && SOURCE_EXT.has(path.extname(fp).toLowerCase()));
  }
  if (!EDIT_TOOLS.has(String(input.tool_name || ''))) return [];
  const fp = filePathOf(input);
  return fp && SOURCE_EXT.has(path.extname(fp).toLowerCase()) ? [fp] : [];
}

// One plan for decide(), notesOf() and contextOf(), so the three always agree. {arms, notes, context}.
function planOf(input, fs) {
  wkLap('autosplit-cs: planOf');
  const plan = { arms: [], notes: [], context: [] };
  if (!input || typeof input !== 'object') return plan;
  for (const fp of targetsOf(input)) {
    const root = repoRootOf(input, fp, fs);
    if (path.extname(fp).toLowerCase() === '.ps1') ps1Plan(fp, root, fs, plan);
    else csPlan(fp, root, fs, plan);
  }
  return plan;
}

// Returns an array of actions {arm, cmd, args, stampPath, writeStamp, logPath, nolaunchEnv}; [] when nothing applies.
function decide(input, fs) {
  wkLap('autosplit-cs: decide');
  try { return planOf(input, fs).arms; } catch (_) { return []; }
}

// The ps1 stderr lines (tools/wkharness-claude-post.ps1 lines 895-899 and 933-958), one entry per WriteLine. Pure.
function notesOf(input, fs) {
  wkLap('autosplit-cs: notesOf');
  try { return planOf(input, fs).notes; } catch (_) { return []; }
}

// The ps1 second hookSpecificOutput additionalContext (line ~941), one entry per .cs build launched. Pure.
function contextOf(input, fs) {
  wkLap('autosplit-cs: contextOf');
  try { return planOf(input, fs).context; } catch (_) { return []; }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  decide,
  notesOf,
  contextOf,
  _internals:{ PS1_CAP, CS_CAP, DEBOUNCE_SEC, findCsproj, stampFor, stampFresh, gitTopOf, repoRootOf, psQuote, targetsOf, planOf }
};
