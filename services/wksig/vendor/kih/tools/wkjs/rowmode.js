'use strict';
// Effective mode of a registry row for the OS this process runs on (owner order 2026-12-13, spokesman 1213: per-OS flip).
// A row may carry "modePosix": on Linux and macOS it overrides "mode"; on Windows it is ignored, so a row whose ps1 behaviour
// differs on Windows (BOM, CRLF, TEMP) keeps its ps1 road there until the SDK Windows leg reads it green.
let wkLap = function () {};
try { const c = require('./contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

function effectiveMode(row, platform) {
  wkLap('rowmode: effectiveMode');
  const p = platform || process.platform;
  const base = row && typeof row.mode === 'string' && row.mode ? row.mode : 'shadow';
  if (p !== 'win32' && row && typeof row.modePosix === 'string' && row.modePosix) return row.modePosix;
  return base;
}

module.exports = { effectiveMode };
