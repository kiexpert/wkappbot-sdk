'use strict';
// .tmp/post-ports/wknews.js -- PROTO (not wired). JS twin of the Agent-completion wknews run in
// tools/wkharness-claude-post.ps1 lines 719-724 (gate at line 719, call at line 722), with the logic of
// bin/wknews.ps1 lines 1-57 (the -Force skill branch, lines 44-54, is never passed by the hook and is not ported).
// Event: post. The module is pure: every read, every suggest lookup and every write goes through ctx.
// It contains no filesystem import, no process spawn and no direct write, and it never calls wkappbot.
// ctx.readText(path) returns the marker text or null. ctx.suggestList() returns the text of `wkappbot suggest list`.
// ctx.setMarker is NOT called here: the marker write is returned as an action for the runner.
// Fail-open: a throw inside the run drops only that part, and check() never throws.
// order: placeholder 91. ROOT sets the real slot against the post-hook order table before wiring.
// NOTE: bin/wknews.ps1 line 8 hashes the cwd with .NET String.GetHashCode, which is randomized per process,
// so the ps1 marker name cannot be reproduced in JS. cwdHashOf below is a documented JS hash with the same
// output shape (8 lowercase hex digits, absolute value). The JS marker and the ps1 marker are different files.
// AUDIT 1214 (sector C) fixes, each pinned by wknews.selftest.js:
//   - the Agent gate is case-insensitive (host line 719: -eq on strings ignores case).
//   - the suggest regex uses the .NET classes of ps1 line 27: \s takes U+0085 and not U+FEFF, and the index \d+
//     takes any Unicode decimal digit; a line is trimmed with String.Trim (char.IsWhiteSpace).
//   - a marker that starts with a BOM is still read (Get-Content strips it).
// KNOWN DIFFERENCES (kept on purpose):
//   - output channel: the ps1 prints with Write-Host (a blank line, then the header and up to 3 items, in color) to
//     the hook's plain stdout. That never reaches the model, and on that call it also makes the post hook's stdout
//     non-JSON, so the call's additionalContext is lost (ps1 defect). The twin returns the header and items as
//     context lines, without the blank line, which the runner joins with ' | '.
//   - the ps1 runs only when Get-Command finds wknews.ps1 on PATH (host line 721); the twin needs no script, so it
//     runs on every Agent completion. Both need wkappbot on PATH for the suggest list.
//   - the marker name hash (see NOTE above), and the marker body: the ps1 writes pretty ConvertTo-Json with a local
//     'o' ts (and a BOM on Windows PowerShell 5.1); the twin writes compact JSON with a UTC ISO ts. Only the twin
//     reads its own marker, and both ts forms name the same instant.
//   - ps1 defect on Linux/macOS: "$env:TEMP\wknews_<hash>.json" has a backslash (and $env:TEMP is unset there), so the
//     ps1 marker is not inside the temp folder; the twin joins with the temp folder's own separator.
//   - the cwd: the ps1 takes $env:PWD first (ps1 line 7; under git-bash on Windows that is the /c/... form), the twin
//     takes ctx.cwd (the payload cwd). The string only keys and fills the twin's own marker, so nothing visible differs.
//   - the ps1 also runs `wkappbot skill list` (lines 44-54) and prints nothing from it without -Force; not ported.
//   - the ps1 reads the suggest list with 2>&1; the runner's suggestList seam reads stdout only.
//   - ParseExact uses the current culture, where ':' is the culture's time separator; on a culture whose separator
//     is not ':' the ps1 parses no suggest at all. The twin always reads HH:mm.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'wknews';
const HEADER_PREFIX = '  [wknews] ';        // ps1 line 39 (printed after one blank line, ps1 line 38)
const ITEM_PREFIX = '    ';                  // ps1 line 40
const LINE_CAP = 3;                          // ps1 line 40: Select-Object -First 3
// .NET regex \s (and char.IsWhiteSpace): [\f\n\r\t\v\x85\p{Z}]. JS \s adds U+FEFF and lacks U+0085.
const NET_WS = '[\\f\\n\\r\\t\\v\\x85\\p{Z}]';
// ps1 line 27. The date capture keeps ONE space where the ps1 has \s+: ParseExact('yyyy-MM-dd HH:mm') refuses any other
// gap (and any non-ASCII date digit), and its catch skips that line, so the outcome is the same as no match here.
const SUGGEST_RE = new RegExp('^' + NET_WS + '*\\[' + NET_WS + '*\\p{Nd}+\\]' + NET_WS + '+([0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2})', 'u');
const NET_TRIM_RE = new RegExp('^' + NET_WS + '+|' + NET_WS + '+$', 'gu');

// ps1 line 8: [System.Math]::Abs(cwd.GetHashCode()).ToString("x8"). Here: 31-multiplier string hash, then abs, then 8 hex digits.
function cwdHashOf(cwd) {
  wkLap('wknews: cwdHashOf');
  const s = String(cwd);
  let h = 0;
  for (let i = 0; i < s.length; i += 1) h = (Math.imul(h, 31) + s.charCodeAt(i)) | 0;
  return Math.abs(h).toString(16).padStart(8, '0');
}

// ps1 line 9: "$env:TEMP\wknews_$cwdHash.json". The separator follows the temp folder's style, as the other ports do.
function markerPathOf(tempDir, cwd) {
  wkLap('wknews: markerPathOf');
  const t = String(tempDir);
  const sep = (t.indexOf('\\') >= 0 && t.indexOf('/') < 0) ? '\\' : '/';
  return t.replace(/[\\/]+$/, '') + sep + 'wknews_' + cwdHashOf(cwd) + '.json';
}

// String.Trim: removes char.IsWhiteSpace characters at both ends (ps1 line 32).
function netTrim(s) {
  wkLap('wknews: netTrim');
  return String(s).replace(NET_TRIM_RE, '');
}

// ps1 lines 13-18: a marker counts only when its cwd equals this cwd. -eq on strings is case-insensitive in PowerShell.
// Any parse failure, a bad ts, or a different cwd gives null, which means every suggest counts as new.
function readLastRun(raw, cwd) {
  wkLap('wknews: readLastRun');
  if (raw === null || raw === undefined || raw === '') return null;
  try {
    const saved = JSON.parse(String(raw).replace(/^\uFEFF/, ''));
    if (!saved || String(saved.cwd).toLowerCase() !== String(cwd).toLowerCase()) return null;
    const d = new Date(saved.ts);
    return isNaN(d.getTime()) ? null : d;
  } catch (_) {
    return null;
  }
}

// ps1 line 30: ParseExact("<year>-MM-dd HH:mm"). The year is the CURRENT year (Get-Date), not the suggest's year.
// A date that does not exist (02-30) is rejected, as ParseExact throws and the ps1 catch skips it (line 34).
function parseSuggestDate(dateStr, year) {
  wkLap('wknews: parseSuggestDate');
  const m = /^(\d{2})-(\d{2}) (\d{2}):(\d{2})$/.exec(dateStr);
  if (!m) return null;
  const mo = parseInt(m[1], 10), d = parseInt(m[2], 10);
  const h = parseInt(m[3], 10), mi = parseInt(m[4], 10);
  const dt = new Date(year, mo - 1, d, h, mi);
  if (dt.getFullYear() !== year || dt.getMonth() !== mo - 1 || dt.getDate() !== d ||
      dt.getHours() !== h || dt.getMinutes() !== mi) return null;
  return dt;
}

// ps1 lines 24-36: each matching line is trimmed and kept when its date is strictly after lastRun (or lastRun is null).
function newSuggestsOf(text, year, lastRun) {
  wkLap('wknews: newSuggestsOf');
  const out = [];
  for (const raw of String(text || '').split('\n')) {
    const m = SUGGEST_RE.exec(raw);
    if (!m) continue;
    const d = parseSuggestDate(m[1], year);
    if (!d) continue;
    if (lastRun === null || d > lastRun) out.push(netTrim(raw));
  }
  return out;
}

// ps1 line 57: ConvertTo-Json of [PSCustomObject]@{ts=...; cwd=...}. Field order ts, cwd. ts is ISO 8601.
function markerJsonOf(now, cwd) {
  wkLap('wknews: markerJsonOf');
  return JSON.stringify({ ts: now.toISOString(), cwd: String(cwd) });
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 91,
  check(payload, ctx) {
    wkLap('wknews: check');
    const out = { context: [], actions: [] };
    const c = ctx || {};
    // ps1 line 719: only the Agent tool. No env gate exists in the ps1 block; the Get-Command gate (line 721) is
    // the presence of wknews.ps1, which the JS twin does not need.
    if (!payload || typeof payload.tool_name !== 'string' || payload.tool_name.toLowerCase() !== 'agent') return out;
    try {
      const cwd = String(c.cwd || '');
      const now = typeof c.now === 'function' ? c.now() : new Date();
      const markPath = markerPathOf(c.tempDir, cwd);
      let lastRun = null;
      try { lastRun = readLastRun(c.readText(markPath), cwd); } catch (_) { lastRun = null; }
      let suggestText = '';
      try { suggestText = String(c.suggestList() || ''); } catch (_) { suggestText = ''; }
      const fresh = newSuggestsOf(suggestText, now.getFullYear(), lastRun);
      if (fresh.length > 0) {
        out.context.push(HEADER_PREFIX + fresh.length + ' new suggest(s) since last agent:');
        for (const l of fresh.slice(0, LINE_CAP)) out.context.push(ITEM_PREFIX + l);
      }
      // ps1 line 57 runs whether or not any suggest printed, so the marker is always returned as an action.
      out.actions.push({ kind: 'setMarker', path: markPath, json: markerJsonOf(now, cwd) });
    } catch (_) { /* fail-open: a failed run is silent, as the ps1 try/catch at lines 22-42 and 57 */ }
    return out;
  },
  _internals: { netTrim, cwdHashOf, markerPathOf, readLastRun, parseSuggestDate, newSuggestsOf, markerJsonOf, LINE_CAP, HEADER_PREFIX, ITEM_PREFIX },
};
