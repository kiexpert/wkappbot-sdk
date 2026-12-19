'use strict';
// PROTO (not wired) - JS twin of the B20 UTF-16 auto-heal duty: tools/wkharness-claude-post.ps1 lines 788-789 calls
// Repair-WkUtf16Source (tools/wkharness-claude-post/Repair-WkUtf16Source.ps1, lines 1-32).
// Event: post. The input's file_path (ps1 line 789) is repaired when it is a leaf file (Repair line 20), its extension
// (lower-cased, Repair line 21) is in the text list (Repair line 4), and the kind (Repair lines 5-17) is a UTF-16 kind:
//   le-bom (FF FE), be-bom (FE FF), le-nobom (NUL in every odd byte), be-nobom (NUL in every even byte).
// A repaired file is rewritten as UTF-8 without a BOM (Repair lines 26-29), and the notice
// '[harness] UTF-16 (<kind>) converted to UTF-8: <leaf>' is returned as text (Repair line 30 writes it to stderr).
// result is 'skip' (no file, or extension not in the list), 'clean' (no UTF-16 kind) or 'healed:<kind>' (Repair line 31).
// The ps1 has no tool-name gate, so this twin has none either.
// Differences from the ps1: the half-count uses psRoundInt, which rounds half to even as PowerShell [int] does (Repair line 13).
// The decode is Node utf16le (byte-swapped for be-*); an odd tail byte becomes U+FFFD as the .NET decoder's fallback gives.
// ctx.toolInput is the input object, the same field direct-exec.js reads.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const psInput = require('./ps-input.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'utf16-heal';
const TEXT_EXT = ['.py', '.pyw', '.ps1', '.psm1', '.psd1', '.cs', '.md', '.json', '.sh', '.cmd', '.bat', '.yml', '.yaml', '.txt', '.toml', '.ini', '.js', '.ts', '.html', '.css', '.csv']; // Repair line 4

// PowerShell [int] rounds half to even: [int]2.5 is 2 and [int]3.5 is 4.
function psRoundInt(x) {
  wkLap('utf16-heal: psRoundInt');
  const f = Math.floor(x);
  const d = x - f;
  if (d < 0.5) return f;
  if (d > 0.5) return f + 1;
  return f % 2 === 0 ? f : f + 1;
}

// ps1 line 789 input: the file_path value, '' when absent.
function pathOf(ctx) {
  wkLap('utf16-heal: pathOf');
  // Get-wkharnessInputValue -Name file_path (tools/wkharness-common-utils.ps1 lines 104-130): tool_input, input or
  // arguments, then the top level, then AbsolutePath, TargetFile, path, absolute_path, so a Grep path or a codex/agy
  // payload's AbsolutePath is healed as the ps1 heals it. A ctx with no payload falls back to its toolInput.
  const entry = (ctx && ctx.input && typeof ctx.input === 'object') ? ctx.input : { tool_input: (ctx && ctx.toolInput) || {} };
  return psInput.psString(psInput.inputValue(entry, 'file_path'));
}

// [System.IO.Path]::GetFileName, which also splits on a backslash.
function leafOf(p) {
  wkLap('utf16-heal: leafOf');
  return path.basename(String(p).replace(/\\/g, '/'));
}

// Repair line 20: Test-Path -LiteralPath -PathType Leaf.
function isLeaf(p) {
  wkLap('utf16-heal: isLeaf');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

// Get-WkUtf16Kind, Repair lines 7-16. The BOM checks come first and need only two bytes.
function kindOf(bytes) {
  wkLap('utf16-heal: kindOf');
  if (!bytes || bytes.length < 2) return '';
  if (bytes[0] === 0xff && bytes[1] === 0xfe) return 'le-bom';
  if (bytes[0] === 0xfe && bytes[1] === 0xff) return 'be-bom';
  const n = Math.min(bytes.length, 512);
  if (n < 8) return '';
  let oddNul = 0;
  let evenNul = 0;
  for (let i = 0; i < n; i++) {
    if (bytes[i] === 0) { if (i % 2) oddNul++; else evenNul++; }
  }
  const half = psRoundInt(n / 2);
  if (oddNul >= half * 0.4 && evenNul === 0) return 'le-nobom';
  if (evenNul >= half * 0.4 && oddNul === 0) return 'be-nobom';
  return '';
}

// Repair lines 26-28: decode with the kind's byte order, skipping a BOM when the kind has one.
function decode(kind, bytes) {
  wkLap('utf16-heal: decode');
  const skip = kind.endsWith('-bom') ? 2 : 0;
  let body = bytes.subarray(skip);
  const odd = body.length % 2 === 1;
  if (kind.startsWith('be')) {
    const swapped = Buffer.alloc(body.length - (body.length % 2));
    for (let i = 0; i + 1 < body.length; i += 2) { swapped[i] = body[i + 1]; swapped[i + 1] = body[i]; }
    body = swapped;
  }
  // .NET UnicodeEncoding (Repair line 27, replacement fallback) flushes a lone tail byte as U+FFFD; Node drops it.
  return body.toString('utf16le') + (odd ? '\uFFFD' : '');
}

// [System.IO.Path]::GetExtension (Repair line 21): the text from the last dot of the leaf name, '' when the dot is the
// last character. Unlike path.extname it keeps '.json' for a file named exactly '.json'.
function extOf(p) {
  wkLap('utf16-heal: extOf');
  const leaf = leafOf(p);
  const dot = leaf.lastIndexOf('.');
  return dot >= 0 && dot < leaf.length - 1 ? leaf.slice(dot) : '';
}

// Repair lines 18-32 without the notice. Returns { result, kind }.
function repair(p) {
  wkLap('utf16-heal: repair');
  if (!p || !isLeaf(p)) return { result: 'skip' };
  const ext = extOf(p).toLowerCase();
  if (!TEXT_EXT.includes(ext)) return { result: 'skip' };
  const bytes = fs.readFileSync(p);
  const kind = kindOf(bytes);
  if (!kind) return { result: 'clean' };
  fs.writeFileSync(p, decode(kind, bytes), 'utf8'); // Repair line 29: UTF-8 without BOM
  return { result: 'healed:' + kind, kind };
}

// ps1 lines 788-789 as one function.
function check(ctx) {
  wkLap('utf16-heal: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    const p = pathOf(ctx);
    const r = repair(p);
    if (r.kind) {
      return { verdict: 'allow', text: '[harness] UTF-16 (' + r.kind + ') converted to UTF-8: ' + leafOf(p), result: r.result };
    }
    return { verdict: 'allow', result: r.result };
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
  _internals: { psRoundInt, kindOf, decode, TEXT_EXT },
};
