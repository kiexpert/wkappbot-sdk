'use strict';
// .tmp/1209a/syntaxrollback/syntax-rollback.js -- PROTO (not wired). JS twin of the syntax-check and rollback block of
// tools/wkharness-claude-post.ps1 lines 841-968 (census row 38, the only VERDICT block in the post hook; see
// .tmp/1209a/post-duties.md). Event: post. Wire into tools/wkjs/guards/post/ only after ROOT verification.
// PORTED: .js (node --check; NEW, the ps1 has no .js branch), .json (JSON.parse), .py (python -m py_compile),
//         .sh and .bash (bash -n). A broken edit is reverted from the backup; the broken copy is kept at <file>-syntax-err.txt.
// NOT PORTED: .ps1 (Parser::ParseInput), .cs (dotnet build, wksplit-cs) and the .ps1 auto-split (wksplit-ps1.ps1 over 400 lines).
//   The ps1 post still owns those, so this guard allows them and leaves the state file in place for it to consume.
// TRIGGER: the state file wksyntax_state_<sid>.json written by Save-WkSyntaxBackup.ps1 at PreToolUse. It is read from
//   <repo>/.tmp/wkharness when that folder exists, else the OS temp folder (the same order the ps1 uses for $env:TEMP).
// FAIL-OPEN: a throw, a corrupt state file, a non-file target or a checker that cannot run allows. A missing backup is
//   reported and the edited file is never deleted.
// Selftest: syntax-rollback.selftest.js (both directions, injected checker, no spawn).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const cp = require('child_process');

const TAG = 'syntax-rollback';
const PORTED = new Set(['.js', '.json', '.py', '.sh', '.bash']);
const ERR_MAX = 600;
const BOM = String.fromCharCode(0xfeff);
const NL = String.fromCharCode(10);

function stateDirOf(ctx) {
  wkLap('syntax-rollback: stateDirOf');
  const root = String(ctx.repoRoot || ctx.cwd || process.cwd());
  const cand = path.join(root, '.tmp', 'wkharness');
  return fs.existsSync(cand) ? cand : os.tmpdir();
}

function stripBom(text) {
  wkLap('syntax-rollback: stripBom');
  return text.split(BOM).join('');
}

function readState(file) {
  wkLap('syntax-rollback: readState');
  try {
    const j = JSON.parse(stripBom(fs.readFileSync(file, 'utf8')));
    return j && typeof j === 'object' ? j : null;
  } catch (_) { return null; }
}

function isFile(p) {
  wkLap('syntax-rollback: isFile');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

function removeQuiet(p) {
  wkLap('syntax-rollback: removeQuiet');
  try { if (p && fs.existsSync(p)) fs.unlinkSync(p); } catch (_) { /* fail-open */ }
}

function finish(stateFile, bp) {
  wkLap('syntax-rollback: finish');
  removeQuiet(stateFile);
  removeQuiet(bp);
}

function defaultRun(cmd, args) {
  wkLap('syntax-rollback: defaultRun');
  const r = cp.spawnSync(cmd, args, { encoding: 'utf8', timeout: 5000, windowsHide: true });
  return { status: r.status, stdout: String(r.stdout || ''), stderr: String(r.stderr || ''), error: r.error || null };
}

// {ok:true} parses; {ok:false, msg} is broken; {ok:true, skipped} means the checker could not run (fail open).
function syntaxCheck(ext, fp, run) {
  wkLap('syntax-rollback: syntaxCheck');
  if (ext === '.json') {
    try { JSON.parse(stripBom(fs.readFileSync(fp, 'utf8'))); return { ok: true }; }
    catch (e) { return { ok: false, msg: String((e && e.message) || e) }; }
  }
  let cmd;
  let args;
  if (ext === '.js') { cmd = process.execPath; args = ['--check', fp]; }
  else if (ext === '.py') { cmd = process.env.PYTHON_CMD || 'python'; args = ['-m', 'py_compile', fp]; }
  else { cmd = 'bash'; args = ['-n', fp]; }
  const r = run(cmd, args);
  if (!r || r.error || typeof r.status !== 'number') {
    return { ok: true, skipped: String((r && r.error && r.error.message) || 'checker did not run') };
  }
  if (r.status !== 0) return { ok: false, msg: (String(r.stderr || '') + String(r.stdout || '')).trim() };
  return { ok: true };
}

// Copy the broken file aside, then restore the backup over it. Copy, not move, so a failed restore never leaves the path empty.
function rollback(fp, bp) {
  wkLap('syntax-rollback: rollback');
  const errPath = fp + '-syntax-err.txt';
  fs.copyFileSync(fp, errPath);
  fs.copyFileSync(bp, fp);
  return errPath;
}

function judge(st, stateFile, run) {
  wkLap('syntax-rollback: judge');
  const ext = String(st.ext || '').toLowerCase();
  if (!PORTED.has(ext)) return { verdict: 'allow' }; // the ps1 post owns this extension and consumes the state file
  const fp = String(st.filePath || '');
  const bp = String(st.backupPath || '');
  if (!fp || !bp || path.resolve(fp) === path.resolve(bp)) { removeQuiet(stateFile); return { verdict: 'allow' }; }
  const name = path.basename(fp);
  if (!isFile(fp)) { finish(stateFile, bp); return { verdict: 'allow' }; }
  if (!isFile(bp)) {
    removeQuiet(stateFile);
    return { verdict: 'context', text: '[syntax-rollback] ' + name + ': no backup at ' + path.basename(bp) + ', so the ' + ext + ' check was not run and the file was left as written.' };
  }
  const res = syntaxCheck(ext, fp, run);
  if (res.ok) {
    finish(stateFile, bp);
    if (res.skipped) return { verdict: 'context', text: '[syntax-rollback] ' + name + ': check skipped (' + String(res.skipped).slice(0, 200) + ').' };
    return { verdict: 'allow' };
  }
  const msg = String(res.msg || '').slice(0, ERR_MAX) || 'checker exited non-zero';
  try {
    const errPath = rollback(fp, bp);
    finish(stateFile, bp);
    return { verdict: 'context', text: NL + '[harness:syntax-rollback] SYNTAX ERROR DETECTED! Your edit was REVERTED.' + NL + 'Error: ' + msg + NL + 'Broken code saved to: ' + path.basename(errPath) + NL };
  } catch (e) {
    removeQuiet(stateFile); // keep the backup for a hand repair
    return { verdict: 'context', text: '[syntax-rollback] ' + name + ' fails the ' + ext + ' check and the restore FAILED (' + String((e && e.message) || e).slice(0, 200) + '); the backup is kept at ' + path.basename(bp) + '.' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 55,
  check(ctx) {
    wkLap('syntax-rollback: check');
    try {
      if (!ctx || !ctx.sid) return { verdict: 'allow' };
      const run = (ctx.deps && typeof ctx.deps.run === 'function') ? ctx.deps.run : defaultRun;
      const stateFile = path.join(stateDirOf(ctx), 'wksyntax_state_' + String(ctx.sid) + '.json');
      if (!fs.existsSync(stateFile)) return { verdict: 'allow' };
      const st = readState(stateFile);
      if (!st) return { verdict: 'allow' };
      return judge(st, stateFile, run);
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  _internals: { PORTED, stateDirOf, readState, syntaxCheck, judge },
};
