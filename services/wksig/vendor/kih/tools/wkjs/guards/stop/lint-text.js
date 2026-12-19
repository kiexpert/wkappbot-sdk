// lint-text -- node port of two lint text helpers in tools/wkharness-claude-stop/Invoke-WkStopLint.ps1.
// Ports: Get-WkLintReasonText (PS lines 36-43) and Convert-WkMarkdownDraftText (PS lines 47-60).
// PowerShell -replace and -match are case-insensitive, .NET \s and \w are Unicode, and .NET '.' skips only \n.
// Those three facts are reproduced here with explicit classes, so node matches the ps1 byte for byte.
// Zero npm dependencies. Node 18+ CommonJS.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const WS = '[\\p{Z}\\t\\n\\v\\f\\r\\x85]';          // .NET \s and Char.IsWhiteSpace
const NS = '[^\\p{Z}\\t\\n\\v\\f\\r\\x85]';         // .NET \S
const WORD = '[\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}]';       // .NET \w (Unicode, so Hangul counts)

function psTrim(s) {
  wkLap('psTrim');
  return s.replace(new RegExp('^' + WS + '+', 'u'), '').replace(new RegExp(WS + '+$', 'u'), '');
}

function psTrimEnd(s) {
  wkLap('psTrimEnd');
  return s.replace(new RegExp(WS + '+$', 'u'), '');
}

// Get-WkLintReasonText: first line keeps the prefix, each later non-blank line sits two spaces under it.
function getLintReasonText(reason = '', prefix = '') {
  wkLap('getLintReasonText');
  const parts = String(reason == null ? '' : reason).split('\n');
  const lines = [String(prefix == null ? '' : prefix) + parts[0]];
  for (const x of parts.slice(1)) {
    if (psTrim(x) !== '') lines.push('  ' + psTrimEnd(x));
  }
  return lines.join('\n');
}

// Convert-WkMarkdownDraftText: drops heading lines, strips a blockquote marker, backticks around a
// wkappbot evidence line, bold and italic markers. A .md draft only; the caller decides when to run it.
function convertMarkdownDraftText(text = '') {
  wkLap('convertMarkdownDraftText');
  if (text === null || text === undefined) return '';
  const headingRe = new RegExp('^' + WS + '{0,3}#{1,6}' + WS, 'u');
  const quoteRe = new RegExp('^(' + WS + '*)>' + WS + '?', 'u');
  const tickRe = new RegExp('^(' + WS + '*)`(wkappbot' + WS + '[^`]*)`' + WS + '*$', 'iu');
  const boldRe = new RegExp('\\*\\*([^\\n]+?)\\*\\*', 'gu');
  const italicRe = new RegExp('(?<!\\*|' + WORD + ')\\*(?=' + NS + ')([^*]+?)\\*(?!\\*|' + WORD + ')', 'gu');
  const out = [];
  for (const ln of String(text).split(/\r?\n/)) {
    if (headingRe.test(ln)) continue;
    let l = ln.replace(quoteRe, '$1');
    l = l.replace(tickRe, '$1$2');
    l = l.replace(boldRe, '$1');
    l = l.replace(italicRe, '$1');
    out.push(l);
  }
  return out.join('\n');
}

module.exports = { getLintReasonText, convertMarkdownDraftText };
