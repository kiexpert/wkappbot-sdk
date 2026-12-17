'use strict';
// .tmp/post-ports/syntax-rollback-ps1.js -- PROTO (not wired). JS twin of the .ps1 parse arm of the syntax-check and
// rollback block of tools/wkharness-claude-post.ps1 lines 865-886 (the Parser::ParseInput branch and its revert).
// Event: post. Wire into tools/wkjs/guards/post/ only after ROOT verification.
// PORTED: .ps1 only. A .ps1 edit is parsed with the PowerShell parser through pwsh (or PWSH_CMD) and reverted on error.
// NOT PORTED: .json, .py, .sh, .bash (syntax-rollback.js owns those), .cs and the .ps1 auto-split.
// TRIGGER: the state file wksyntax_state_<sid>.json written at PreToolUse, read from <repo>/.tmp/wkharness when that
//   folder exists, else the OS temp folder (the same order the ps1 uses for $env:TEMP).
// REVERT: the broken copy is copied to <file>-syntax-err.txt, then the backup is copied over the file. Copy, not move,
//   so a failed restore never leaves the path empty. The ps1 arm uses Move-Item for the first step.
// EDGE RULES (from the ps1 arm): a state whose edited file or backup is missing is consumed and allowed silently, and the
//   edited file is never touched. When the edited file is gone but the backup is there, the backup is deleted too, as the ps1
//   tail (if (Test-Path bp) Remove-Item bp) does. A state of an extension syntax-rollback.js owns (.js .json .py .sh .bash)
//   is left in place for it. Every other non-.ps1 state (.cs .md .psm1 .cmd, none) is consumed the way the ps1 block does
//   it: no check, the state and the backup are deleted (nothing else in JS consumes them). A state file that parses as JSON
//   but is not an object is deleted (the ps1 Remove-Item runs before its if ($state)); one that does not parse is kept.
// SPLIT HAND-OFF: the ps1 runs its auto-split (.ps1 over 400 lines, .cs build and split) only for a state this block passed:
//   a .ps1 that parsed, or a .cs whose file and backup both exist. check() records those, per session id, for this process;
//   autosplit-cs.js (order 80) reads them through splitCandidates(sid) after this guard (order 79) consumed the state file.
// STDERR: the REVERTED notice is returned as context (so the model reads it) AND as stderr, the ps1 channel, byte for byte.
// KNOWN DIFFERENCES (ps1 defects kept out on purpose):
//   1. filePath equal to backupPath: the ps1 parses, then its tail Remove-Item deletes the edited file itself. Here the
//      state is consumed and both are left alone.
//   2. a failed restore: under the ps1's ErrorActionPreference SilentlyContinue a failed Copy-Item is silent, so the ps1
//      still prints REVERTED and then deletes the backup. Here the backup is kept and the notice says the restore FAILED.
//   3. the error text is cut to 600 chars; the ps1 prints $errs[0].Message whole.
//   4. the parse runs in pwsh (7) instead of the hook's own host; a parser difference between hosts is for a Windows run.
// FAIL-OPEN: a throw, a corrupt state file, a non-file target or a pwsh that cannot run allows. The edited file is kept.
// SECURITY: pwsh is spawned with an argument array and no shell. The file path travels in the WK_PS1_PATH environment
//   variable, never in argv, so a path cannot inject PowerShell.
// Selftest: syntax-rollback-ps1.selftest.js (both directions, injected checker, no real pwsh).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');

const TAG = 'syntax-rollback-ps1';
const OWNED = '.ps1';
// The extensions syntax-rollback.js owns (it consumes their state files). Read live from that module, else this copy.
const SIBLING_FALLBACK = ['.js', '.json', '.py', '.sh', '.bash'];
const ERR_MAX = 600;
const BOM = String.fromCharCode(0xfeff);
const NL = String.fromCharCode(10);
// sid -> [{filePath, ext}] of the states this process passed to the auto-split arms (see SPLIT HAND-OFF).
const RUNS = new Map();
// Fixed script. It reads the target path from the environment, so nothing from the file name reaches argv.
const PARSE_CMD = '$t=[System.IO.File]::ReadAllText($env:WK_PS1_PATH,[System.Text.Encoding]::UTF8);$e=$null;' +
  '[void][System.Management.Automation.Language.Parser]::ParseInput($t,$env:WK_PS1_PATH,[ref]$null,[ref]$e);' +
  'if($e -and $e.Count -gt 0){Write-Output $e[0].Message;exit 1};exit 0';

function stateDirOf(ctx) {
  wkLap('syntax-rollback-ps1: stateDirOf');
  const root = String(ctx.repoRoot || ctx.cwd || process.cwd());
  const cand = path.join(root, '.tmp', 'wkharness');
  return fs.existsSync(cand) ? cand : os.tmpdir();
}

function stripBom(text) {
  wkLap('syntax-rollback-ps1: stripBom');
  return text.split(BOM).join('');
}

function siblingOwned() {
  wkLap('syntax-rollback-ps1: siblingOwned');
  try {
    const set = require('./syntax-rollback')._internals.PORTED;
    if (set && typeof set.has === 'function') return set;
  } catch (_) { /* fall back to the copy */ }
  return new Set(SIBLING_FALLBACK);
}

// null: the file does not parse (kept, as the ps1 ConvertFrom-Json throw keeps it). {}: parses but is no object.
function readState(file) {
  wkLap('syntax-rollback-ps1: readState');
  try {
    const j = JSON.parse(stripBom(fs.readFileSync(file, 'utf8')));
    return j && typeof j === 'object' && !Array.isArray(j) ? j : { notObject: true };
  } catch (_) { return null; }
}

function exists(p) {
  wkLap('syntax-rollback-ps1: exists');
  try { return fs.existsSync(p); } catch (_) { return false; }
}

function isFile(p) {
  wkLap('syntax-rollback-ps1: isFile');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

function removeQuiet(p) {
  wkLap('syntax-rollback-ps1: removeQuiet');
  try { if (p && fs.existsSync(p)) fs.unlinkSync(p); } catch (_) { /* fail-open */ }
}

function defaultRun(cmd, args, opts) {
  wkLap('syntax-rollback-ps1: defaultRun');
  const r = cp.spawnSync(cmd, args, { encoding: 'utf8', timeout: 10000, windowsHide: true, env: opts.env });
  return { status: r.status, stdout: String(r.stdout || ''), stderr: String(r.stderr || ''), error: r.error || null };
}

// {ok:true} parses; {ok:false, msg} is broken; {ok:true, skipped} means pwsh could not run (fail open).
function psCheck(fp, run) {
  wkLap('syntax-rollback-ps1: psCheck');
  const pwsh = process.env.PWSH_CMD || 'pwsh';
  const args = ['-NoProfile', '-NonInteractive', '-Command', PARSE_CMD];
  const r = run(pwsh, args, { env: Object.assign({}, process.env, { WK_PS1_PATH: fp }) });
  if (!r || r.error || typeof r.status !== 'number') {
    return { ok: true, skipped: String((r && r.error && r.error.message) || 'pwsh did not run') };
  }
  if (r.status !== 0) return { ok: false, msg: (String(r.stdout || '') + String(r.stderr || '')).trim() };
  return { ok: true };
}

// Copy the broken file aside, then restore the backup over it. Copy, not move, so a failed restore never leaves the path empty.
function rollback(fp, bp) {
  wkLap('syntax-rollback-ps1: rollback');
  const errPath = fp + '-syntax-err.txt';
  fs.copyFileSync(fp, errPath);
  fs.copyFileSync(bp, fp);
  return errPath;
}

function judge(st, stateFile, run, cands) {
  wkLap('syntax-rollback-ps1: judge');
  const passed = Array.isArray(cands) ? cands : [];
  if (st.notObject) { removeQuiet(stateFile); return { verdict: 'allow' }; } // parsed, not a state: the ps1 deletes it
  const ext = String(st.ext || '').toLowerCase();
  if (ext !== OWNED && siblingOwned().has(ext)) return { verdict: 'allow' }; // syntax-rollback.js consumes this state file
  const fp = String(st.filePath || '');
  const bp = String(st.backupPath || '');
  if (!fp || !bp || path.resolve(fp) === path.resolve(bp)) { removeQuiet(stateFile); return { verdict: 'allow' }; }
  // An extension no JS module checks (.cs .md .psm1 .cmd ...): the ps1 runs no check, then deletes the state and the backup.
  if (ext !== OWNED) {
    if (ext === '.cs' && isFile(fp) && isFile(bp)) passed.push({ filePath: fp, ext: ext });
    removeQuiet(stateFile);
    if (isFile(bp)) removeQuiet(bp);
    return { verdict: 'allow' };
  }
  const name = path.basename(fp);
  // Edge rule from the ps1 arm: a missing edited file or backup is consumed and allowed silently. The ps1 tail still
  // deletes a backup whose edited file is gone; an edited path that exists but is no file throws there first, keeping it.
  if (!isFile(fp) || !isFile(bp)) {
    removeQuiet(stateFile);
    if (!exists(fp) && isFile(bp)) removeQuiet(bp);
    return { verdict: 'allow' };
  }
  const res = psCheck(fp, run);
  if (res.ok) {
    passed.push({ filePath: fp, ext: ext });
    removeQuiet(stateFile);
    removeQuiet(bp);
    if (res.skipped) return { verdict: 'context', text: '[syntax-rollback-ps1] ' + name + ': check skipped (' + String(res.skipped).slice(0, 200) + ').' };
    return { verdict: 'allow' };
  }
  const msg = String(res.msg || '').slice(0, ERR_MAX) || 'checker exited non-zero';
  try {
    const errPath = rollback(fp, bp);
    removeQuiet(stateFile);
    removeQuiet(bp);
    const notice = NL + '[harness:syntax-rollback] SYNTAX ERROR DETECTED! Your edit was REVERTED.' + NL + 'Error: ' + msg + NL + 'Broken code saved to: ' + path.basename(errPath) + NL;
    return { verdict: 'context', text: notice, stderr: notice };
  } catch (e) {
    removeQuiet(stateFile); // keep the backup for a hand repair
    return { verdict: 'context', text: '[syntax-rollback-ps1] ' + name + ' fails the .ps1 parse and the restore FAILED (' + String((e && e.message) || e).slice(0, 200) + '); the backup is kept at ' + path.basename(bp) + '.' };
  }
}

// The auto-split candidates this process recorded for a session, or null when check() has not run for it.
function splitCandidates(sid) {
  wkLap('syntax-rollback-ps1: splitCandidates');
  const key = String(sid || '');
  return key && RUNS.has(key) ? RUNS.get(key).slice() : null;
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 55,
  check(ctx) {
    wkLap('syntax-rollback-ps1: check');
    try {
      if (!ctx || !ctx.sid) return { verdict: 'allow' };
      const cands = [];
      RUNS.set(String(ctx.sid), cands); // this run happened: an empty list means no auto-split, as in the ps1
      const run = (ctx.deps && typeof ctx.deps.run === 'function') ? ctx.deps.run : defaultRun;
      const stateFile = path.join(stateDirOf(ctx), 'wksyntax_state_' + String(ctx.sid) + '.json');
      if (!fs.existsSync(stateFile)) return { verdict: 'allow' };
      const st = readState(stateFile);
      if (!st) return { verdict: 'allow' };
      return judge(st, stateFile, run, cands);
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  splitCandidates,
  _internals: { RUNS, OWNED, PARSE_CMD, SIBLING_FALLBACK, siblingOwned, stateDirOf, readState, psCheck, judge },
};
