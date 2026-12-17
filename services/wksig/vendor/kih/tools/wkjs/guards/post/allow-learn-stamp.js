'use strict';
// PROTO (not wired) - JS twin of the B28 duty in tools/wkharness-claude-post.ps1 lines 971-995 (learned rules: approved allow learning seam, owner 2026-10-25).
// Event: post. When wkharness-claude-allows-learn.py sits beside the hooks (ps1 lines 975-976), and the stamp
// <home>\.claude\.wk-allow-learn-post-stamp is at least 600 seconds old (ps1 lines 977-983), and no powershell.exe or python.exe
// process has a command line naming the install or the learner (ps1 lines 985-987), it:
//   1. writes the current unix seconds to the stamp (ps1 line 988),
//   2. starts one hidden powershell.exe that runs the harvest, then the installer merge (ps1 lines 990-991).
// The ps1 prints no notice, so this twin returns no text.
// ctx shape: { homeDir, scriptDir, nowSec, listProcesses, spawnFn }.
//   homeDir      overrides the user profile (ps1 $env:USERPROFILE).
//   scriptDir    the hooks folder (ps1 $PSScriptRoot). The hub ctx carries none, so it defaults to the harness tools/ folder
//                this file sits under (tools/wkjs/guards/post -> tools), which is where the ps1 post hook itself lives.
//   nowSec       overrides the clock in unix seconds (ps1 UtcNow.ToUnixTimeSeconds).
//   listProcesses returns [{ name, commandLine }] for the processes Get-CimInstance reads (ps1 lines 985-986).
//   spawnFn(file, args) starts the background process (ps1 Start-Process line 991). The test seam.
// Differences from the ps1: the default listProcesses and spawnFn are the Windows-only real calls; the selftest passes seams for both.
// Stamp is written with no mkdir, as the ps1 WriteAllText does. Fail-open: any throw returns allow.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn, execFileSync } = require('child_process');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'allow-learn-stamp';
const LEARN_PY = 'wkharness-claude-allows-learn.py'; // ps1 line 975
const INSTALL_PS1 = 'wkharness-claude-install.ps1'; // ps1 line 990
const STAMP_NAME = '.wk-allow-learn-post-stamp'; // ps1 line 977
const THROTTLE_SEC = 600; // ps1 line 983
const PROC_NAMES = ['powershell.exe', 'python.exe']; // ps1 line 985
const PROC_MATCH = /wkharness-claude-install|wkharness-claude-allows-learn/i; // ps1 line 986 (-match ignores case)
const SPAWN_FILE = 'powershell.exe'; // ps1 line 991

// ps1 line 990: one shell line, single quotes around each path.
function bgCommand(scriptDir) {
  wkLap('allow-learn-stamp: bgCommand');
  const learnPy = path.join(scriptDir, LEARN_PY);
  const install = path.join(scriptDir, INSTALL_PS1);
  return "python -I '" + learnPy + "' --harvest-reflex --since 24h; powershell -NoProfile -ExecutionPolicy Bypass -File '" + install + "' -SkipRepoint";
}

// ps1 line 991: the Start-Process argument list.
function argsOf(bg) {
  wkLap('allow-learn-stamp: argsOf');
  return ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', bg];
}

// ps1 line 977: <home>\.claude\.wk-allow-learn-post-stamp.
function stampOf(ctx) {
  wkLap('allow-learn-stamp: stampOf');
  return path.join(String((ctx && ctx.homeDir) || os.homedir()), '.claude', STAMP_NAME);
}

// ps1 lines 979-982: the last run in unix seconds. A missing or unreadable stamp counts as 0.
function lastRunOf(stamp) {
  wkLap('allow-learn-stamp: lastRunOf');
  try {
    if (!fs.existsSync(stamp)) return 0;
    const n = Number(fs.readFileSync(stamp, 'utf8').trim());
    return Number.isFinite(n) ? Math.trunc(n) : 0;
  } catch (_) {
    return 0;
  }
}

// ps1 lines 985-986 in the Windows-only default: Get-CimInstance for powershell.exe and python.exe. Any failure reads as none running,
// as the ps1 -ErrorAction SilentlyContinue does.
function defaultListProcesses() {
  wkLap('allow-learn-stamp: defaultListProcesses');
  if (process.platform !== 'win32') return [];
  try {
    const script = "Get-CimInstance Win32_Process -Filter \"Name='powershell.exe' OR Name='python.exe'\" | ForEach-Object { $_.Name + [char]9 + $_.CommandLine }";
    const out = execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', script], { encoding: 'utf8', windowsHide: true, timeout: 5000 }); // a hung CIM query must not hold the hook
    return out.split(/\r?\n/).filter(Boolean).map((line) => {
      const i = line.indexOf('\t');
      return i < 0 ? { name: line, commandLine: '' } : { name: line.slice(0, i), commandLine: line.slice(i + 1) };
    });
  } catch (_) {
    return [];
  }
}

// ps1 lines 985-986: a powershell.exe or python.exe (case-insensitive name) whose command line names the install or the learner.
function busyOf(ctx) {
  wkLap('allow-learn-stamp: busyOf');
  const procs = (ctx.listProcesses || defaultListProcesses)() || [];
  return procs.some((p) => PROC_NAMES.includes(String(p.name || '').toLowerCase()) && PROC_MATCH.test(String(p.commandLine || '')));
}

// Windows-only default for ps1 line 991: a hidden, detached powershell.exe the caller does not wait for.
function defaultSpawn(file, args) {
  wkLap('allow-learn-stamp: defaultSpawn');
  const child = spawn(file, args, { detached: true, stdio: 'ignore', windowsHide: true });
  child.on('error', () => {});
  child.unref();
  return child;
}

// ps1 $PSScriptRoot: the folder of tools/wkharness-claude-post.ps1, the harness tools/ folder above tools/wkjs.
// The payload cwd is not used, since it can be the user's own project rather than the harness.
function defaultScriptDir() {
  wkLap('allow-learn-stamp: defaultScriptDir');
  return path.resolve(__dirname, '..', '..', '..');
}

// ps1 lines 974-995 as one function.
function check(ctx) {
  wkLap('allow-learn-stamp: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    if ((ctx.platform || process.platform) !== 'win32') return { verdict: 'allow' }; // POSIX: intended difference (spokesman 1214, 2026-12-14), no stamp and no spawn off Windows
    const scriptDir = String(ctx.scriptDir || defaultScriptDir());
    if (!fs.existsSync(path.join(scriptDir, LEARN_PY))) return { verdict: 'allow' }; // ps1 lines 975-976
    const stamp = stampOf(ctx);
    const now = typeof ctx.nowSec === 'number' ? Math.trunc(ctx.nowSec) : Math.floor(Date.now() / 1000); // ps1 line 978
    const last = lastRunOf(stamp);
    if (now - last < THROTTLE_SEC) return { verdict: 'allow' }; // ps1 line 983
    if (busyOf(ctx)) return { verdict: 'allow' }; // ps1 lines 985-987: never start a second one
    try { fs.writeFileSync(stamp, String(now), 'ascii'); } catch (_) { /* ps1 try around WriteAllText */ } // ps1 line 988
    const bg = bgCommand(scriptDir); // ps1 line 990
    (ctx.spawnFn || defaultSpawn)(SPAWN_FILE, argsOf(bg)); // ps1 line 991
    return { verdict: 'allow' };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { defaultScriptDir, bgCommand, argsOf, stampOf, lastRunOf, busyOf, THROTTLE_SEC, LEARN_PY, INSTALL_PS1, STAMP_NAME, PROC_MATCH },
};
