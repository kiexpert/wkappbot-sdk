'use strict';
// PROTO (not wired) - JS twin of duty B5 in tools/wkharness-claude-post.ps1 line 81 (early root beat).
// The ps1 line, quoted:
//   try { $_bsid = ''; if ($j) { ... $_bsid = [string]$j.session_id ... }; if ($_bsid -and $env:wkharness_SELFTEST -ne '1') { $kihRoot = Split-Path -Parent $PSScriptRoot; $null = Invoke-WkRootReportBeat -Sid $_bsid -SessionsDir (Join-Path $kihRoot '.tmp/wkroot-sessions') -StatusDir (Join-Path $kihRoot '.tmp/wkroot-status') -ToolPath (Join-Path $PSScriptRoot 'wkroot-report.ps1') } } catch { }
// The function it calls is tools/wkharness-claude-post/Invoke-WkRootReportBeat.ps1 lines 1-290. Its return value is discarded.
// Event: post. ctx fields: sessionId (or session_id), repoDir (test seam; default is the repo root of a wired file),
//   now (Date, default new Date()), stopped (bool, the ps1 -Stopped switch), dueSeconds (300), lockStaleSeconds (120),
//   spawnFn(exe, args) (test seam; default is a detached child process that is not waited for).
// Returns { verdict: 'allow', beat: STATUS } where STATUS is the word the ps1 function returns.
// Fail-open: any throw returns allow.
// NOT PORTED here: the -EscalationFile urgent keyword path (ps1 lines 139-143; the B5 call passes no escalation file),
// the alive-check Write-Warning in wkroot-send.ps1, and the report script itself (tools/wkroot-report.ps1) that
// writes the <sid8>.md status file after the launch. The ps1 SELFTEST env skip is the caller's gate and is NOT copied
// here at first; parity 1214 moved it in (ps-shim selfTestOn), because the hub, the wired caller, has no such check.
// Parity 1214 (ps-shim): the root is the folder that holds the tools the hook runs from ($kihRoot = Split-Path -Parent
// $PSScriptRoot), so on a --global Windows seat, where ctx.repoRoot is the user's project, it is the hub's own root;
// ctx.repoRoot is kept only when it holds tools/wkjs/hub.js (a non-global seat, or the post-diff scratch tree, whose
// tools folder is a symlink). The session record is read with a byte-order mark dropped (Get-Content -Raw). The inbox
// append fails silently inside Add-WkRootInbox, so the sent marker is still written; a missing tools/wkroot-send.ps1
// writes the error file, as the ps1 throw does; AppendAllText writes a BOM when the file is new or empty. The sent
// marker and the error file carry Get-Date -Format 'o' (local time and offset) and end in [Environment]::NewLine.
// Once the lock-create try is entered, its finally removes the lock on every return, SKIPPED-LOCKED and ERROR too.
// Left as is: the error file has no byte-order mark; on posix the ps1 child report's output can reach the hook's stdout
// (a ps1 leak); Start-Process splits arguments with spaces, which a quoted spawn does not.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn } = require('child_process');
const ps = require('./ps-shim.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'root-beat';
const DUE_SECONDS = 300;        // Invoke-WkRootReportBeat.ps1 line 10 ($DueSeconds default)
const LOCK_STALE_SECONDS = 120; // Invoke-WkRootReportBeat.ps1 line 11 ($LockStaleSeconds default)

// Folder layout. ps1 line 31-32 normalises both folders; ps1 line 37 puts the inbox beside wkroot-sessions.
function pathsOf(ctx) {
  wkLap('root-beat: pathsOf');
  const repo = harnessRoot(ctx);
  return {
    repo,
    sessionsDir: path.join(repo, '.tmp', 'wkroot-sessions'),
    statusDir: path.join(repo, '.tmp', 'wkroot-status'),
    inboxDir: path.join(repo, '.tmp', 'wkroot-inbox'),
    toolPath: path.join(repo, 'tools', 'wkroot-report.ps1'),
  };
}

// $kihRoot = Split-Path -Parent $PSScriptRoot: the folder whose tools the hook runs from. ctx.repoDir is the test seam.
// ctx.repoRoot counts only when it is a harness root itself; else the hub's own root (process.argv[1] is .../tools/wkjs/
// hub.js, not resolved through a symlink), else this file's own root.
function harnessRoot(ctx) {
  wkLap('root-beat: harnessRoot');
  if (ctx && ctx.repoDir) return String(ctx.repoDir);
  const isRoot = (d) => { try { return !!d && fs.existsSync(path.join(String(d), 'tools', 'wkjs', 'hub.js')); } catch (_) { return false; } };
  if (ctx && isRoot(ctx.repoRoot)) return String(ctx.repoRoot);
  const argv1 = (ctx && ctx.hubPath) || process.argv[1] || '';
  if (/(^|[\\/])hub\.js$/i.test(argv1)) {
    const r = path.resolve(path.dirname(argv1), '..', '..');
    if (isRoot(r)) return r;
  }
  return path.resolve(__dirname, '..', '..', '..', '..');
}

// PowerShell property access is case-insensitive (ps1 lines 53-55). An absent or null field reads as ''.
function field(rec, name) {
  wkLap('root-beat: field');
  if (!rec || typeof rec !== 'object') return '';
  const key = Object.keys(rec).find((k) => k.toLowerCase() === name.toLowerCase());
  const v = key === undefined ? undefined : rec[key];
  return v === undefined || v === null ? '' : String(v);
}

// ps1 lines 46-57: a record that does not parse reads as empty, so the repo check that follows returns ERROR.
function readRecord(file) {
  wkLap('root-beat: readRecord');
  try { return JSON.parse(ps.stripBom(fs.readFileSync(file, 'utf8'))); } catch (_) { return null; }
}

// Age in seconds from the last-write time (ps1 Get-Item LastWriteTime). A missing file is infinitely old.
function ageSec(file, now) {
  wkLap('root-beat: ageSec');
  try { return (now.getTime() - fs.statSync(file).mtime.getTime()) / 1000; } catch (_) { return Infinity; }
}

// ps1 lines 129-137 with wkroot-send.ps1 lines 163-169: one line appended to <spokesman>.txt in the inbox folder.
// Add-WkRootInbox wraps its whole body in try / catch {}, so a failed append is silent here too.
function addInbox(inboxDir, spokesman, message) {
  wkLap('root-beat: addInbox');
  try {
    fs.mkdirSync(inboxDir, { recursive: true });
    const file = path.join(inboxDir, spokesman + '.txt');
    let size = 0;
    try { size = fs.statSync(file).size; } catch (_) { size = 0; }
    const bom = size === 0 ? String.fromCharCode(0xFEFF) : ''; // AppendAllText with UTF8 writes the preamble at position 0 only
    fs.appendFileSync(file, bom + message + os.EOL, 'utf8');
  } catch (_) { /* wkroot-send.ps1 Add-WkRootInbox: silently fail */ }
}

// Windows only. A detached child gets DETACHED_PROCESS (no console), and powershell.exe started that way exits 0 without
// running its -File script (parity 1214, wkappbot-sdk QA probe W on windows-latest). Start-Process -WindowStyle Hidden
// gives the child a hidden console of its own. So a detached node starts powershell.exe with a hidden console
// (windowsHide with ignored stdio is CREATE_NO_WINDOW) and waits for it; the hub does not wait for either.
const WIN_RELAY = "require('child_process').spawn('powershell.exe', JSON.parse(process.argv[1]), { stdio: 'ignore', windowsHide: true }).on('error', () => {});";
function windowsLaunchPlan(args) {
  wkLap('root-beat: windowsLaunchPlan');
  return { exe: process.execPath, argv: ['-e', WIN_RELAY, JSON.stringify(args)], opts: { detached: true, stdio: 'ignore', windowsHide: true } };
}

// ps1 lines 244-265: run the report script hidden and detached. pwsh off Windows, powershell.exe on Windows.
function launch(ctx, args) {
  wkLap('root-beat: launch');
  const exe = process.platform === 'win32' ? 'powershell.exe' : 'pwsh';
  if (typeof ctx.spawnFn === 'function') return ctx.spawnFn(exe, args);
  const plan = process.platform === 'win32'
    ? windowsLaunchPlan(args)
    : { exe, argv: args, opts: { detached: true, stdio: 'ignore', windowsHide: true } };
  const child = spawn(plan.exe, plan.argv, plan.opts);
  child.on('error', () => {});
  child.unref();
  return undefined;
}

// ps1 lines 15-290 as one function. Returns the status word the ps1 function returns.
function runBeat(ctx) {
  wkLap('root-beat: runBeat');
  const sid = String(ctx.sessionId || ctx.session_id || ctx.sid || ''); // the hub ctx carries the session as ctx.sid
  if (!sid) return 'ERROR';                                             // ps1 line 23 (the caller skips an empty sid)
  if (ps.selfTestOn(ctx)) return 'SKIPPED-SELFTEST';                    // caller gate, ps1 post line 81: SELFTEST -ne '1'
  const p = pathsOf(ctx);
  if (!p.toolPath) return 'SKIPPED-NOTOOL';                             // ps1 line 33
  const sessionFile = path.join(p.sessionsDir, sid + '.json');          // ps1 line 40 (same path the stop gate tests, Get-WkStopFrameVerdict.ps1 line 48)
  if (!fs.existsSync(sessionFile)) return 'SKIPPED-NOT-ROOT';           // ps1 lines 41-43
  const rec = readRecord(sessionFile);
  const repo = field(rec, 'Repo');                                      // ps1 line 53
  const model = field(rec, 'Model') || 'unknown';                       // ps1 lines 54, 64-66
  const spokesman = field(rec, 'Spokesman');                            // ps1 line 55
  if (!repo) return 'ERROR';                                            // ps1 lines 59-61
  try { fs.mkdirSync(p.statusDir, { recursive: true }); } catch (_) { return 'ERROR'; } // ps1 lines 69-75
  if (sid.length < 8) return 'ERROR';                                   // ps1 line 77 Substring(0, 8) throws, outer catch
  const short = sid.slice(0, 8);
  const statusFile = path.join(p.statusDir, short + '.md');             // ps1 line 77
  const lockFile = path.join(p.statusDir, short + '.lock');             // ps1 line 78
  const sentFile = path.join(p.statusDir, short + '.inbox-sent');       // ps1 line 79
  const errFile = path.join(p.statusDir, short + '.inbox-error');       // ps1 line 152
  const now = ctx.now instanceof Date ? ctx.now : new Date();           // ps1 -Now default
  const due = typeof ctx.dueSeconds === 'number' ? ctx.dueSeconds : DUE_SECONDS;
  const staleSec = typeof ctx.lockStaleSeconds === 'number' ? ctx.lockStaleSeconds : LOCK_STALE_SECONDS;
  const stopped = ctx.stopped === true;

  const statusExists = fs.existsSync(statusFile);                       // ps1 line 81
  const statusAge = statusExists && !stopped ? ageSec(statusFile, now) : null; // ps1 lines 82-88

  // Async beat, ps1 lines 92-158: queue one ROOT line to the spokesman inbox.
  if (spokesman) {
    let queue = true;
    let tag;
    if (stopped) {                                                      // ps1 lines 96-98
      tag = 'STOPPED';
    } else if (!statusExists) {                                         // ps1 lines 99-102
      tag = 'STARTED';
    } else {                                                            // ps1 lines 103-113
      tag = 'PERIODIC';
      if (fs.existsSync(sentFile) && ageSec(sentFile, now) < due) queue = false;
    }
    if (queue) {
      const message = 'ROOT ' + short + ' ' + tag;                      // ps1 line 129
      const eol = ps.eolOf(ctx);
      try {
        const sendPath = path.join(p.repo, 'tools', 'wkroot-send.ps1');   // ps1 lines 118-124: dot-source or throw
        if (!fs.existsSync(sendPath)) throw new Error('wkroot-send.ps1 not found at ' + sendPath);
        fs.mkdirSync(p.inboxDir, { recursive: true });                  // ps1 lines 131-133 (outside Add-WkRootInbox)
        addInbox(p.inboxDir, spokesman, message);                       // ps1 line 136
        try { fs.writeFileSync(sentFile, ps.localRoundTrip(new Date()) + eol, 'ascii'); } catch (_) { /* ps1 lines 146-148 */ }
      } catch (e) {
        try {                                                           // ps1 lines 150-155
          fs.writeFileSync(errFile, 'Inbox queue failed: ' + String(e && e.message) + '\nTime: ' + ps.localRoundTrip(new Date()) + eol, 'utf8');
        } catch (_) { /* ps1 SilentlyContinue */ }
      }
    }
  }

  // Fresh status returns before any lock work, ps1 lines 161-165.
  if (statusExists && !stopped && statusAge <= due) return 'SIGNALLED-FRESH';

  // Live lock, ps1 lines 167-176.
  if (!stopped && fs.existsSync(lockFile) && ageSec(lockFile, now) <= staleSec) return 'SKIPPED-LOCKED';

  // Exclusive create of the lock (ps1 FileMode.CreateNew), ps1 lines 178-240. The ps1 opens its try/finally before the
  // create, so every return below, SKIPPED-LOCKED and ERROR included, removes the lock file in the finally.
  let fd = null;
  try {
    try {
      fd = fs.openSync(lockFile, 'wx');
    } catch (e) {
      if (!e || e.code !== 'EEXIST') return 'ERROR';                    // ps1 lines 204-206
      if (ageSec(lockFile, now) <= staleSec) return 'SKIPPED-LOCKED';   // ps1 lines 188-194
      try {                                                             // ps1 lines 195-202: stale lock is replaced
        fs.unlinkSync(lockFile);
        fd = fs.openSync(lockFile, 'wx');
      } catch (_) {
        return 'SKIPPED-LOCKED';
      }
    }
    const args = ['-NoProfile', '-File', p.toolPath, '-Repo', repo, '-Sid', sid, '-Model', model, '-StatusDir', p.statusDir]; // ps1 lines 244-252
    if (stopped) args.push('-Stopped');                                 // ps1 lines 253-255
    launch(ctx, args);                                                  // ps1 lines 256-265
    return 'STARTED';                                                   // ps1 line 271
  } catch (_) {
    return 'ERROR';                                                     // ps1 lines 267-269
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) { /* ps1 lines 275-279 */ } }
    try { fs.rmSync(lockFile, { force: true }); } catch (_) { /* ps1 lines 280-284 */ }
  }
}

// Fail-open entry point. A null ctx allows and reports ERROR; a throw anywhere allows.
function check(ctx) {
  wkLap('root-beat: check');
  try {
    if (!ctx) return { verdict: 'allow', beat: 'ERROR' };
    return { verdict: 'allow', beat: runBeat(ctx) };
  } catch (_) {
    return { verdict: 'allow', beat: 'ERROR' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { harnessRoot, pathsOf, field, readRecord, ageSec, addInbox, launch, windowsLaunchPlan, WIN_RELAY, runBeat, DUE_SECONDS, LOCK_STALE_SECONDS },
};
