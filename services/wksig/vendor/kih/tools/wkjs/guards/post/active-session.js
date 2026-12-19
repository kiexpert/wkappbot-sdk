'use strict';
// JS twin of the B6 duty in tools/wkharness-claude-post.ps1 lines 83-148 (ACTIVE-SESSION WRITER).
// Event: post. When the model is real (not empty, ROOT or UNKNOWN, compared without case: ps1 line 117 -notin) and this
// process is not a subagent (ps1 lines 118-120), it writes <home>/.claude/wkharness/active-session-<slug>.json
// (ps1 lines 127-144) as one compressed JSON object {model, cwd, ts, pid}, through a temp file renamed over the target.
// The slug is the cwd with each / \ or : made "-", then one leading and one trailing "-" removed (ps1 line 132).
//
// The four inputs now come from the twin itself (1214 sector A follow-up); a ctx field still wins, as a test seam:
//   - the model: committer-model.js, the port of Get-WkCommitterModel as the post hook calls it (ps1 line 104).  ctx.model
//   - the subagent test: the first --model ancestor in the same snapshot is not claude (ps1 lines 118-120).    ctx.isSubagent
//   - the cwd: git rev-parse --show-toplevel in the hook folder, else the hook folder (ps1 lines 122-125).      ctx.recordCwd
//   - the claude pid: the newest claude.exe in the snapshot (ps1 lines 138-139).                                ctx.claudePid
// One Win32_Process snapshot (committer-model.winProcMap) serves the model walk, the subagent test and the pid; ctx.procMap
// is its seam. ctx.hookCwd is the ps1 Get-Location seam (default process.cwd()), ctx.homeDir the $env:USERPROFILE seam,
// ctx.now an optional Date.
// The record matches the ps1 byte for byte: a UTF-8 byte-order mark (WriteAllText with UTF8), the ts in local time with
// seven fraction digits and the offset ([DateTimeOffset]::Now.ToString('o')).
// When committer-model reaches a resolver it does not port (codex thread, gemini or agy time-join, agy or gemini
// last resort) the twin writes nothing and says so (notPorted); the ps1 would write that family's model.
// POSIX: writes nothing (intended difference, spokesman 1214, 2026-12-14).
// Fail-open: any throw returns allow.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');
const cm = require('./committer-model');
const ps = require('./ps-shim');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'active-session';
const DIR_PARTS = ['.claude', 'wkharness']; // ps1 line 128: "$env:USERPROFILE\.claude\wkharness"
const NOT_A_MODEL = ['', 'ROOT', 'UNKNOWN']; // ps1 line 117

// ps1 line 117: a real model name. -notin compares without case, so 'root' counts as ROOT.
function isRealModel(model) {
  wkLap('active-session: isRealModel');
  return !NOT_A_MODEL.includes(String(model || '').toUpperCase());
}

// ps1 line 132: cwd to slug. Each / \ or : becomes "-", then one leading and one trailing "-" go.
function slugOf(cwd) {
  wkLap('active-session: slugOf');
  return String(cwd).replace(/[\/\\:]/g, '-').replace(/^-|-$/g, '');
}

// ps1 lines 127-141: the record, in the ps1 key order, compressed as ConvertTo-Json -Compress writes it; ts as 'o'.
function recordOf(model, cwd, claudePid, now) {
  wkLap('active-session: recordOf');
  return JSON.stringify({
    model: String(model),
    cwd: String(cwd),
    ts: ps.localRoundTrip(now),
    pid: Number(claudePid || 0),
  });
}

// ps1 lines 122-125: git rev-parse --show-toplevel in the hook folder (git prints forward slashes), else the folder.
function recordCwdOf(hookCwd) {
  wkLap('active-session: recordCwdOf');
  try {
    const r = spawnSync('git', ['rev-parse', '--show-toplevel'], { cwd: hookCwd, encoding: 'utf8', timeout: 5000, windowsHide: true });
    const top = r && !r.error && r.status === 0 ? String(r.stdout || '').trim() : '';
    return top || hookCwd;
  } catch (_) { return hookCwd; }
}

// ps1 lines 130-144: create the folder when missing (New-Item -Force creates the parents too), write a temp file
// named <target>.tmp.<pid> (ps1 line 142), then rename it over the target (ps1 line 143).
function writeRecord(home, slug, json) {
  wkLap('active-session: writeRecord');
  const dir = path.join(home, ...DIR_PARTS);
  fs.mkdirSync(dir, { recursive: true });
  const file = path.join(dir, 'active-session-' + slug + '.json');
  const tmp = file + '.tmp.' + process.pid;
  fs.writeFileSync(tmp, '\uFEFF' + json, 'utf8'); // WriteAllText with [Text.Encoding]::UTF8 writes the mark
  fs.renameSync(tmp, file);
  return file;
}

// ps1 lines 83-148 as one function. Returns allow, with written true and the file path when the record was written.
function check(ctx) {
  wkLap('active-session: check');
  try {
    if (!ctx) return { verdict: 'allow', written: false };
    if ((ctx.platform || process.platform) !== 'win32') return { verdict: 'allow', written: false }; // POSIX: intended difference (spokesman 1214, 2026-12-14), the ps1 writes nothing off Windows
    const home = String(ctx.homeDir || os.homedir());
    const hookCwd = String(ctx.hookCwd || process.cwd());
    const now = ctx.now instanceof Date ? ctx.now : new Date();
    let map = ctx.procMap instanceof Map ? ctx.procMap : null;
    const snapshot = () => { if (!map) map = cm.winProcMap() || new Map(); return map; };
    let model = ctx.model;
    if (model === undefined) {
      const r = cm.resolve({ homeDir: home, cwd: hookCwd, pid: ctx.pid || process.pid, procMap: snapshot(), now, env: ctx.env });
      if (r.notPorted) return { verdict: 'allow', written: false, notPorted: r.reason };
      model = r.model;
    }
    if (!isRealModel(model)) return { verdict: 'allow', written: false };
    const sub = typeof ctx.isSubagent === 'boolean' ? ctx.isSubagent : cm.isSubagent(snapshot(), ctx.pid || process.pid);
    if (sub) return { verdict: 'allow', written: false };
    const cwd = String(ctx.recordCwd || recordCwdOf(hookCwd));
    const claudePid = ctx.claudePid !== undefined ? ctx.claudePid : cm.newestClaudePid(snapshot());
    const json = recordOf(model, cwd, claudePid, now);
    const file = writeRecord(home, slugOf(cwd), json);
    return { verdict: 'allow', written: true, file };
  } catch (_) {
    return { verdict: 'allow', written: false };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { isRealModel, slugOf, recordOf, recordCwdOf, writeRecord, DIR_PARTS },
};
