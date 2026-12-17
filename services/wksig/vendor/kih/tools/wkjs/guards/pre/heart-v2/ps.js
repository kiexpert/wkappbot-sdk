'use strict';
// tools/wkjs/guards/pre/heart-v2/ps.js -- the PowerShell semantics the heart-v2 port keeps, in one place.
//   * PowerShell -match, -eq, -in and -contains are CASE-INSENSITIVE by default, so every regex here gets the 'i' flag
//     and every string comparison goes through ciEq / ciIn. (?i) and (?s) are inline modifiers JavaScript does not take
//     inline: they become flags.
//   * .NET \w and \b are Unicode-aware, so they are widened to any non-ASCII code point (netToJs).
//   * PS patterns are written with String.raw so the source text is copied from the .ps1 unchanged.
// netToJs, rx and ciIn live in tools/wkjs/core/harness-core.js (one pure module the Worker and the app share); this file delegates to them.
const { wkLap } = require('../../../contract');
const core = require('../../../core/harness-core');

const WORD = '\\w\\u0080-\\uFFFF';

function netToJs(src) {
  wkLap('heart-v2: netToJs');
  return core.netToJs(src);
}

// rx(src, extra): compile one PS pattern. Compile once at module load; never per call on the hot path.
function rx(src, extra) {
  wkLap('heart-v2: rx');
  return core.rx(src, extra);
}

function escapeRe(s) {
  wkLap('heart-v2: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function isNullOrWhiteSpace(s) {
  wkLap('heart-v2: isNullOrWhiteSpace');
  return s === null || s === undefined || String(s).trim() === '';
}

function isNullOrEmpty(s) {
  wkLap('heart-v2: isNullOrEmpty');
  return s === null || s === undefined || String(s) === '';
}

// PowerShell -eq / -ieq on strings: case-insensitive.
function ciEq(a, b) {
  wkLap('heart-v2: ciEq');
  return String(a).toLowerCase() === String(b).toLowerCase();
}

// PowerShell -in / -contains: case-insensitive membership.
function ciIn(x, list) {
  wkLap('heart-v2: ciIn');
  return core.ciIn(x, list);
}

// .Trim('a', 'b') and .TrimEnd(...): strip the given characters from the ends.
function trimChars(s, chars) {
  wkLap('heart-v2: trimChars');
  let a = 0;
  let b = s.length;
  while (a < b && chars.indexOf(s[a]) >= 0) a++;
  while (b > a && chars.indexOf(s[b - 1]) >= 0) b--;
  return s.slice(a, b);
}

function trimEndChars(s, chars) {
  wkLap('heart-v2: trimEndChars');
  let b = s.length;
  while (b > 0 && chars.indexOf(s[b - 1]) >= 0) b--;
  return s.slice(0, b);
}

// The quote-stripping tokenizer shared by wkharness-anti-knowledge.ps1 (_WkAk_Tokens, _WkAkRestTokens) and
// wkharness-write-target.ps1 (Split-WkTokens): quotes toggle and are NOT emitted; only unquoted space/tab splits.
function splitTokens(cmd) {
  wkLap('heart-v2: splitTokens');
  const tokens = [];
  let cur = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; continue; }
    if (ch === '"' && !inS) { inD = !inD; continue; }
    if (!inS && !inD && (ch === ' ' || ch === '\t')) {
      if (cur.length > 0) { tokens.push(cur); cur = ''; }
      continue;
    }
    cur += ch;
  }
  if (cur.length > 0) tokens.push(cur);
  return tokens;
}

// The command name of a path: [System.IO.Path]::GetFileNameWithoutExtension on a single token.
function fileNameWithoutExt(p) {
  wkLap('heart-v2: fileNameWithoutExt');
  const m = String(p).match(/[^\\/]*$/);
  const name = m ? m[0] : String(p);
  const dot = name.lastIndexOf('.');
  return dot >= 0 ? name.slice(0, dot) : name;
}

module.exports = { rx, netToJs, escapeRe, isNullOrWhiteSpace, isNullOrEmpty, ciEq, ciIn, trimChars, trimEndChars, splitTokens, fileNameWithoutExt, WORD };
