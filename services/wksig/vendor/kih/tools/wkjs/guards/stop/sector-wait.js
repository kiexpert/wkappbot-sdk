// wkappbot skill read harness-stop-guard  # Usage: the SECTOR-WAIT Stop duty, JS twin of Test-WkRootPendingSectors.ps1
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical tools/wkjs/guards/stop/
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: sector-wait.selftest.js run from a scratch layout
// sector-wait: Stop gate that holds a wkroot-commanded ROOT while its background sectors are still running.
// A background Bash or Agent call is pending when its tool_use launched it, no later
// <tool-use-id>ID</tool-use-id> task-notification closes it, and it launched less than 30 minutes ago.
// BLOCKS only through check(): returns { deny: text } when sectors are pending, else null.
// Every error fails open. Zero npm dependencies. Node 18+ CommonJS.
'use strict';

let wkLap = function () {};
for (const p of ['../../contract', '../../tools/wkjs/contract']) {
  try { const c = require(p); if (c && typeof c.wkLap === 'function') { wkLap = c.wkLap; break; } } catch (_) {}
}
const fs = require('fs');
const path = require('path');

const TAIL_BYTES = 102400;
const STALE_MINUTES = 30;

// Reads the last 100 KB of the transcript as UTF-8, or null. A directory or a missing file reads as null.
function tailText(transcriptPath) {
  wkLap('sector-wait: tailText');
  if (!transcriptPath) return null;
  let fd = null;
  try {
    if (!fs.existsSync(transcriptPath) || fs.statSync(transcriptPath).isDirectory()) return null;
    const size = fs.statSync(transcriptPath).size;
    const n = Math.min(TAIL_BYTES, size);
    const buf = Buffer.alloc(n);
    fd = fs.openSync(transcriptPath, 'r');
    const got = fs.readSync(fd, buf, 0, n, Math.max(0, size - n));
    return buf.toString('utf8', 0, got);
  } catch (_) {
    return null;
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) {} }
  }
}

// Timestamp in ms, or the fallback when the stamp does not parse.
function parseTime(stamp, nowMs) {
  wkLap('sector-wait: parseTime');
  const t = Date.parse(String(stamp));
  return Number.isFinite(t) ? t : nowMs;
}

// Pending background calls in the tail: [{ id, ageMins, name }], in launch order.
function pendingIds(tail, nowMs) {
  wkLap('sector-wait: pendingIds');
  const launched = new Map();
  const completed = new Set();
  const uses = new Map();
  const asyncIds = new Set();
  let m;
  // An Agent call can go async WITHOUT run_in_background: its tool_result then says "Async agent launched".
  const reAsync = /"tool_use_id":"(toolu_[A-Za-z0-9]+)"[^\n]{0,400}?Async agent launched/g;
  while ((m = reAsync.exec(tail)) !== null) asyncIds.add(m[1]);
  const reDone = /tool-use-id>(toolu_[A-Za-z0-9]+)</g;
  while ((m = reDone.exec(tail)) !== null) completed.add(m[1]);
  for (const raw of tail.split('\n')) {
    // trim() also drops a leading byte-order mark (U+FEFF), as the ps1 TrimStart does.
    const line = raw.trim();
    if (!line) continue;
    let obj;
    try { obj = JSON.parse(line); } catch (_) { continue; }
    if (!obj || obj.type !== 'assistant' || !obj.message || !obj.message.content) continue;
    const items = Array.isArray(obj.message.content) ? obj.message.content : [obj.message.content];
    for (const item of items) {
      if (!item || item.type !== 'tool_use' || !item.id || !item.input) continue;
      const id = String(item.id);
      uses.set(id, { id: id, time: parseTime(obj.timestamp, nowMs), name: String(item.name || '') });
      const bg = item.input.run_in_background;
      if (bg === true || String(bg) === 'true') launched.set(id, uses.get(id));
    }
  }
  for (const id of asyncIds) { if (uses.has(id)) launched.set(id, uses.get(id)); }
  const out = [];
  for (const [id, u] of launched) {
    if (completed.has(id)) continue;
    const ageMins = (nowMs - u.time) / 60000;
    if (ageMins < STALE_MINUTES) out.push({ id: id, ageMins: Math.trunc(ageMins), name: u.name });
  }
  return out;
}

// Pending sectors of one transcript: [{ id, ageMins, name }]. Fails open to [].
function pendingSectors(transcriptPath, nowMs) {
  wkLap('sector-wait: pendingSectors');
  try {
    const tail = tailText(transcriptPath);
    if (!tail) return [];
    return pendingIds(tail, nowMs == null ? Date.now() : nowMs);
  } catch (_) {
    return [];
  }
}

// Scope: only a wkroot-commanded ROOT (WKROOT_REPO, WKROOT_SESSION_ID or WKROOT_RESUME_ID set) is ever held.
function isWkrootScoped(env) {
  wkLap('sector-wait: isWkrootScoped');
  const e = env || {};
  return !!(e.WKROOT_REPO || e.WKROOT_SESSION_ID || e.WKROOT_RESUME_ID);
}

// True when the lease directory holds at least one lease-*.json file.
function hasLease(leaseDir) {
  wkLap('sector-wait: hasLease');
  try {
    return fs.readdirSync(leaseDir).some(function (n) { return /^lease-.*\.json$/.test(n); });
  } catch (_) {
    return false;
  }
}

// The block reason, byte for byte as wkharness-claude-stop.ps1 line 680 emits it.
function blockText(pending) {
  wkLap('sector-wait: blockText');
  const ids = pending.map(function (p) { return p.id; }).join(', ');
  return 'SECTOR-WAIT: ' + pending.length + ' background sector(s) still pending (' + ids + '). Wait for them in the foreground (blocking Bash/PowerShell call, max 280s) then try again.';
}

// Stop-hook check entry. ctx: { input: { transcript_path }, repoRoot | leaseDir, env, isSubagent }.
// Returns { deny: text } when sectors are pending, else null. Never throws.
function check(ctx) {
  wkLap('sector-wait: check');
  try {
    const c = ctx || {};
    const input = c.input || {};
    if (c.isSubagent) return null;
    if (!isWkrootScoped(c.env || process.env)) return null;
    const leaseDir = c.leaseDir || (c.repoRoot ? path.join(c.repoRoot, '.tmp', 'wkroot-leases') : null);
    if (!leaseDir || !hasLease(leaseDir)) return null;
    const pending = pendingSectors(input.transcript_path, Date.now());
    if (pending.length === 0) return null;
    return { deny: blockText(pending) };
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'sector-wait', event: 'stop', tag: 'sector-wait', order: 37, check, pendingSectors, blockText, STALE_MINUTES };
