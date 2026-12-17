'use strict';
// get-wk-perf-hotspot.js -- node port of tools/wkharness-common-perfhot/Get-WkPerfHotspot.ps1.
// PROTO (not wired). The ps1 file defines two functions, Set-WkPerfHotspot and Get-WkPerfHotspotText;
// they are ported as setPerfHotspot and getPerfHotspotText. No function is named exactly
// Get-WkPerfHotspot in that file (the file name is the only match).
// PORTED: champion rule (floor, strict beat, equal keeps first), HOTSPOT text layout, the call-site
//   lookup of "_wkPerf '<at>'" in the *.ps1 files of the tools root (case-insensitive, first file
//   wins, first line wins), and PowerShell [int] rounding (round half to even).
// NOT PORTABLE: frame names. Get-PSCallStack and Error.stack name different frames, so the selftest
//   compares the frame count and every other line of the text, not the frame names.
// FAIL DIRECTION: every function swallows its own errors; getPerfHotspotText returns '' when no
//   champion exists. The text is appended to a refusal that is already decided.
// Selftest: get-wk-perf-hotspot.selftest.js (same folder).

let wkLap = function () {};
try { const c = require('../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');

const NL = String.fromCharCode(10);
const DEFAULT_FLOOR_MS = 200;
const MAX_FRAMES = 8;

// One champion per process, the same scope the ps1 keeps in $script:_wkHotMs, _wkHotAt, _wkHotStack.
const state = { ms: null, at: null, stack: null };

function resetPerfHotspot() {
  wkLap('get-wk-perf-hotspot: resetPerfHotspot');
  state.ms = null; state.at = null; state.stack = null;
}

// PowerShell [int] on a double rounds half to even: [int]332.5 is 332, [int]333.5 is 334.
function roundHalfEven(x) {
  wkLap('get-wk-perf-hotspot: roundHalfEven');
  const f = Math.floor(x);
  const diff = x - f;
  if (diff < 0.5) return f;
  if (diff > 0.5) return f + 1;
  return (f % 2 === 0) ? f : f + 1;
}

function captureFrames() {
  wkLap('get-wk-perf-hotspot: captureFrames');
  const frames = [];
  const lines = String(new Error().stack || '').split(NL);
  for (const line of lines) {
    const m = /^\s+at (?:(.+?) \()?(.+?):(\d+):\d+\)?$/.exec(line);
    if (!m) continue;
    const fn = m[1] || '<anonymous>';
    frames.push('  ' + path.basename(m[2]) + ':' + m[3] + '  ' + fn);
    if (frames.length >= MAX_FRAMES) break;
  }
  return frames;
}

function setPerfHotspot(opts) {
  wkLap('get-wk-perf-hotspot: setPerfHotspot');
  try {
    const o = opts || {};
    const at = (o.at === undefined || o.at === null) ? '' : String(o.at);
    const deltaMs = Number(o.deltaMs === undefined ? 0 : o.deltaMs);
    const floorMs = (o.floorMs === undefined) ? DEFAULT_FLOOR_MS : Number(o.floorMs);
    if (deltaMs < floorMs) return;
    if (state.ms !== null && deltaMs <= state.ms) return;
    state.ms = deltaMs;
    state.at = at;
    state.stack = captureFrames();
  } catch (_) { /* fail open: a diagnostic must never break a call */ }
}

// Lookup of the checkpoint name at exactly one call site, as the ps1 does with Select-String
// -SimpleMatch -List. Select-String matches case-insensitively by default, so this does too.
function findCheckpointSite(root, at) {
  wkLap('get-wk-perf-hotspot: findCheckpointSite');
  const needle = ("_wkPerf '" + at + "'").toLowerCase();
  const names = fs.readdirSync(root)
    .filter((n) => n.toLowerCase().endsWith('.ps1'))
    .filter((n) => { try { return fs.statSync(path.join(root, n)).isFile(); } catch (_) { return false; } })
    .sort();
  for (const n of names) {
    let text;
    try { text = fs.readFileSync(path.join(root, n), 'utf8'); } catch (_) { continue; }
    const lines = text.split(/\r?\n/);
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].toLowerCase().indexOf(needle) >= 0) return { file: n, line: i + 1 };
    }
  }
  return null;
}

function getPerfHotspotText(opts) {
  wkLap('get-wk-perf-hotspot: getPerfHotspotText');
  try {
    if (state.ms === null) return '';
    const o = opts || {};
    const toolsRoot = (o.toolsRoot === undefined || o.toolsRoot === null || String(o.toolsRoot) === '')
      ? __dirname : String(o.toolsRoot);
    let where = '';
    try {
      const hit = findCheckpointSite(toolsRoot, state.at);
      if (hit) where = ' (' + hit.file + ':' + hit.line + ')';
    } catch (_) { /* unreadable root: no site, same as the ps1 */ }
    let out = NL + 'HOTSPOT -- the slowest segment of THIS call, and the stack it was standing in:' + NL;
    out += '  ' + roundHalfEven(state.ms) + ' ms in ' + state.at + where + NL;
    if (state.stack && state.stack.length > 0) out += state.stack.join(NL) + NL;
    out += 'That stack was captured WHEN the segment ran, not when this refusal was raised -- so the' + NL;
    out += 'frames name the code that spent the time. The segment is what runs between that' + NL;
    out += 'checkpoint and the one before it.' + NL;
    return out;
  } catch (_) { return ''; }
}

module.exports = {
  setPerfHotspot,
  getPerfHotspotText,
  resetPerfHotspot,
  roundHalfEven,
  DEFAULT_FLOOR_MS,
  _state: state,
};
