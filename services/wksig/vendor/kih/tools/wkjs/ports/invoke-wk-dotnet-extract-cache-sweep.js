'use strict';
// invoke-wk-dotnet-extract-cache-sweep.js -- node port of tools/Invoke-WkDotnetExtractSweep.ps1 (function Invoke-WkDotnetExtractSweep).
// NAME: the brief named Invoke-WkDotnetExtractCacheSweep. No file or function of that name exists in the repo.
//   tools/wkharness.ps1 line 160 dot-sources wkharness\Invoke-WkDotnetExtractCacheSweep.ps1 behind a Test-Path guard,
//   so that line is a silent no-op. The live sweep is Invoke-WkDotnetExtractSweep, called with -Base, -OlderThanMinutes
//   and -StampFile from tools/wkharness-claude-stop.ps1 line 831 and tools/wkharness-claude-main.ps1 line 839.
// PORTED: the stamp gate (skip when the stamp is under 60 minutes old); the Base-not-found return; removal of child
//   folders whose LastWriteTime is older than OlderThanMinutes; freed MB = recursive file-length sum / 1MB, rounded to
//   2 places half-to-even as [Math]::Round does; the stamp is written after the loop only, never on an early return.
// NOT PORTED: (a) Test-FolderInUse, which opens each file with FileShare.None. Node has no share-mode open, so the port
//   takes an optional inUse(filePath) predicate that defaults to "never in use". A folder held open elsewhere is removed
//   here and skipped by the ps1. (b) the Base value 'self-test', which runs the ps1 self-test suite.
//   (c) the stamp body: the ps1 writes Get-Date ticks, this port writes epoch milliseconds. Only existence and age are read.
// WRITES: removal is the only write, and only inside the base folder the caller passes. No fixed path is used.
// Selftest: invoke-wk-dotnet-extract-cache-sweep.selftest.js (same folder).

let wkLap = function () {};
try { const c = require('../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');

const MB = 1024 * 1024;
const MINUTE_MS = 60 * 1000;

// PowerShell [Math]::Round(x, 2) rounds the midpoint to the even neighbour.
function roundHalfEven2(x) {
  wkLap('invoke-wk-dotnet-extract-cache-sweep: roundHalfEven2');
  const s = x * 100;
  const f = Math.floor(s);
  const d = s - f;
  let r;
  if (Math.abs(d - 0.5) < 1e-9) r = (f % 2 === 0) ? f : f + 1;
  else r = Math.round(s);
  return r / 100;
}

function isDirectory(p) {
  wkLap('invoke-wk-dotnet-extract-cache-sweep: isDirectory');
  try { return fs.statSync(p).isDirectory(); } catch (_) { return false; }
}

// Sum of file lengths under dir, recursive. Directories add nothing, as Measure-Object -Property Length does.
function dirSizeBytes(dir) {
  wkLap('invoke-wk-dotnet-extract-cache-sweep: dirSizeBytes');
  let total = 0;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) total += dirSizeBytes(p);
    else if (e.isFile()) total += fs.statSync(p).size;
  }
  return total;
}

// opts: { base, olderThanMinutes (default 120), stampFile (default ''), inUse (optional predicate) }
// returns: { removed, freedMB, skipped } -- the same three keys the ps1 hashtable carries.
function invokeWkDotnetExtractSweep(opts) {
  wkLap('invoke-wk-dotnet-extract-cache-sweep: invokeWkDotnetExtractSweep');
  const o = opts || {};
  const base = (o.base === undefined || o.base === null) ? '' : String(o.base);
  const olderThan = (o.olderThanMinutes === undefined || o.olderThanMinutes === null) ? 120 : Number(o.olderThanMinutes);
  const stampFile = o.stampFile ? String(o.stampFile) : '';
  const inUse = (typeof o.inUse === 'function') ? o.inUse : function () { return false; };
  const now = Date.now();

  if (stampFile && fs.existsSync(stampFile)) {
    const ageMin = (now - fs.statSync(stampFile).mtimeMs) / MINUTE_MS;
    if (ageMin < 60) return { removed: 0, freedMB: 0, skipped: 'ran within the hour' };
  }
  if (!isDirectory(base)) return { removed: 0, freedMB: 0, skipped: 'Base not found: ' + base };

  const cutoff = now - olderThan * MINUTE_MS;
  let removed = 0;
  let freedMB = 0;
  try {
    for (const e of fs.readdirSync(base, { withFileTypes: true })) {
      if (!e.isDirectory()) continue;
      const full = path.join(base, e.name);
      if (fs.statSync(full).mtimeMs < cutoff && !inUse(full)) {
        try {
          const sizeMB = dirSizeBytes(full) / MB;
          fs.rmSync(full, { recursive: true, force: true });
          removed++;
          freedMB += sizeMB;
        } catch (_) { /* the ps1 catch is empty as well */ }
      }
    }
  } catch (err) {
    return { removed: removed, freedMB: roundHalfEven2(freedMB), skipped: String(err && err.message) };
  }

  if (stampFile) {
    fs.mkdirSync(path.dirname(stampFile), { recursive: true });
    fs.writeFileSync(stampFile, String(Date.now()));
  }
  return { removed: removed, freedMB: roundHalfEven2(freedMB), skipped: '' };
}

module.exports = {
  invokeWkDotnetExtractSweep,
  roundHalfEven2,
  dirSizeBytes,
};
