'use strict';
// PROTO (not wired) - JS twin of the B7 duty in tools/wkharness-claude-post.ps1 lines 159-189 (DEFERRED SURFACING: auto-spokesperson cache recall).
// Event: post. For each *.json file in the cache folder <temp>\.wkharness-spokesperson (ps1 lines 162, 164, 166) that was written in the
// last 45 seconds (ps1 lines 165, 167), and whose flag <basename>.flag in the .surfaced folder (ps1 lines 163, 168) is missing or older
// than the file (ps1 lines 169-173):
//   1. reads the JSON array and takes the text of each item that has one (ps1 lines 175-176),
//   2. when there is at least one text, makes one notice naming the first three (ps1 lines 177-179),
//   3. writes the flag with an ISO time (ps1 lines 182-185), whether or not a notice was made.
// The ps1 writes the notice to stderr; this twin returns it as text and the caller prints it. Several files give several
// notices, joined with a newline.
// The duty is skipped when the env var wkharness_SELFTEST is '1' (ps1 line 160).
// ctx shape: { tempDir, nowMs, env }. tempDir overrides the temp folder (ps1 $env:TEMP), nowMs overrides the clock (ps1 UtcNow),
// env overrides process.env (ps1 $env:wkharness_SELFTEST). A null ctx does nothing and allows.
// Differences from the ps1: the flag holds UTC ISO time with milliseconds (the ps1 'o' format writes local offset and 7 digits).
// Fail-open: any throw returns allow.

const fs = require('fs');
const os = require('os');
const path = require('path');
const psInput = require('./ps-input.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'spokesperson-recall';
const CACHE_DIR = '.wkharness-spokesperson'; // ps1 line 162
const FLAG_DIR = '.surfaced'; // ps1 line 163
const WINDOW_MS = 45000; // ps1 line 165: AddSeconds(-45)
const MAX_TEXTS = 3; // ps1 line 178: Math.Min(3, ...)
const NOTICE_PREFIX = '  [spokesperson] (just recalled) the user has historically said here: '; // ps1 line 179

function envOf(ctx) {
  wkLap('spokesperson-recall: envOf');
  return (ctx && ctx.env) || process.env;
}

function tempOf(ctx) {
  wkLap('spokesperson-recall: tempOf');
  return String((ctx && ctx.tempDir) || os.tmpdir());
}

function nowOf(ctx) {
  wkLap('spokesperson-recall: nowOf');
  return ctx && typeof ctx.nowMs === 'number' ? ctx.nowMs : Date.now();
}

// ps1 lines 162-163: the cache folder and its .surfaced flag folder under the temp folder.
function pathsOf(ctx) {
  wkLap('spokesperson-recall: pathsOf');
  const spDir = path.join(tempOf(ctx), CACHE_DIR);
  return { spDir, flagDir: path.join(spDir, FLAG_DIR) };
}

function isDir(p) {
  wkLap('spokesperson-recall: isDir');
  try { return fs.statSync(p).isDirectory(); } catch (_) { return false; }
}

function isFile(p) {
  wkLap('spokesperson-recall: isFile');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

function mtimeMs(p) {
  wkLap('spokesperson-recall: mtimeMs');
  return fs.statSync(p).mtimeMs;
}

// ps1 lines 175-178: the text of each item of the JSON array that has one. Corrupt JSON gives none.
function textsOf(file) {
  wkLap('spokesperson-recall: textsOf');
  try {
    let raw = fs.readFileSync(file, 'utf8');
    if (raw.charCodeAt(0) === 0xFEFF) raw = raw.slice(1); // ps1 -Encoding UTF8 drops a BOM
    const parsed = JSON.parse(raw);
    const arr = Array.isArray(parsed) ? parsed : (parsed ? [parsed] : []);
    const texts = [];
    for (const it of arr) {
      const t = psInput.prop(it, 'text'); // $_spIt.text finds the key ignoring case
      if (it && psInput.psTruthy(t)) texts.push(psInput.psString(t));
    }
    return texts;
  } catch (_) {
    return [];
  }
}

// Get-Date -Format 'o' (ps1 line 183): local time with seven fraction digits and the UTC offset, 2026-12-14T15:21:52.1230000+09:00.
function roundTripOf(ms) {
  wkLap('spokesperson-recall: roundTripOf');
  const d = new Date(ms);
  const p = (n, w) => String(n).padStart(w, '0');
  const off = -d.getTimezoneOffset();
  const sign = off >= 0 ? '+' : '-';
  const a = Math.abs(off);
  return d.getFullYear() + '-' + p(d.getMonth() + 1, 2) + '-' + p(d.getDate(), 2) + 'T' + p(d.getHours(), 2) + ':' + p(d.getMinutes(), 2) + ':' +
    p(d.getSeconds(), 2) + '.' + p(d.getMilliseconds(), 3) + '0000' + sign + p(Math.floor(a / 60), 2) + ':' + p(a % 60, 2);
}

// ps1 lines 178-179: "1) first | 2) second | 3) third" after the prefix.
function noticeOf(texts) {
  wkLap('spokesperson-recall: noticeOf');
  const parts = [];
  for (let i = 0; i < Math.min(MAX_TEXTS, texts.length); i++) parts.push((i + 1) + ') ' + texts[i]);
  return NOTICE_PREFIX + parts.join(' | ');
}

// ps1 lines 159-189 as one function. Returns { verdict: 'allow', text? } where text is the notice lines, if any.
function check(ctx) {
  wkLap('spokesperson-recall: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    if (envOf(ctx).wkharness_SELFTEST === '1') return { verdict: 'allow' }; // ps1 line 160
    const { spDir, flagDir } = pathsOf(ctx);
    if (!isDir(spDir)) return { verdict: 'allow' }; // ps1 line 164
    const now = nowOf(ctx);
    const threshold = now - WINDOW_MS; // ps1 line 165
    const notices = [];
    for (const name of fs.readdirSync(spDir)) {
      try { // a throw on one file loses only that file: the ps1 has already printed the notices of the files before it
        if (!/\.json$/i.test(name)) continue; // ps1 line 166: -Filter '*.json' -File
        const file = path.join(spDir, name);
        if (!isFile(file)) continue;
        const fileMs = mtimeMs(file);
        if (fileMs < threshold) continue; // ps1 line 167
        const flag = path.join(flagDir, name.slice(0, -5) + '.flag'); // ps1 line 168: BaseName + '.flag'
        if (fs.existsSync(flag) && !(fileMs > mtimeMs(flag))) continue; // ps1 lines 169-173
        const texts = textsOf(file);
        if (texts.length > 0) notices.push(noticeOf(texts)); // ps1 lines 177-179
        try { // ps1 lines 182-185: the flag is written whether or not a notice was made
          fs.mkdirSync(flagDir, { recursive: true });
          fs.writeFileSync(flag, roundTripOf(now) + os.EOL, 'ascii'); // Set-Content -Value (Get-Date -Format 'o') ends the line
        } catch (_) { /* ps1 -ErrorAction SilentlyContinue */ }
      } catch (_) { /* per-file fail-open */ }
    }
    return notices.length ? { verdict: 'allow', text: notices.join('\n') } : { verdict: 'allow' };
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
  _internals: { roundTripOf, textsOf, noticeOf, pathsOf, WINDOW_MS, MAX_TEXTS, NOTICE_PREFIX, CACHE_DIR, FLAG_DIR },
};
