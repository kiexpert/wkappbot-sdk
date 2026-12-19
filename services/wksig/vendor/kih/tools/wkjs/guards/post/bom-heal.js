'use strict';
// PROTO (not wired) - JS twin of the B19 BOM auto-heal duty in tools/wkharness-claude-post.ps1 lines 773-786.
// Event: post. When the input names a file (ps1 line 776, file_path) that is a leaf file (ps1 line 777) and whose first
// three bytes are EF BB BF (ps1 line 779), the file is rewritten without its BOM (ps1 lines 780-781) and the notice
// '[harness] BOM removed: <leaf>' is returned as text (ps1 line 782 writes the same string to stderr).
// The ps1 has no extension gate and no tool-name gate, so this twin has neither: any call whose input names a BOM file heals it.
// ctx.toolInput is the input object, the same field direct-exec.js reads. The body is decoded as UTF-8 after the BOM, which is
// what the ps1 ReadAllText(UTF8) returns for the same bytes.
// Fail-open: any throw returns allow with no text.

const fs = require('fs');
const path = require('path');
const psInput = require('./ps-input.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'bom-heal';
const NOTICE_PREFIX = '[harness] BOM removed: '; // ps1 line 782

// ps1 line 776: the file_path input value, '' when absent.
function pathOf(ctx) {
  wkLap('bom-heal: pathOf');
  // Get-wkharnessInputValue -Name file_path (tools/wkharness-common-utils.ps1 lines 104-130): tool_input, input or
  // arguments, then the top level, then AbsolutePath, TargetFile, path, absolute_path, so a Grep path or a codex/agy
  // payload's AbsolutePath is healed as the ps1 heals it. A ctx with no payload falls back to its toolInput.
  const entry = (ctx && ctx.input && typeof ctx.input === 'object') ? ctx.input : { tool_input: (ctx && ctx.toolInput) || {} };
  return psInput.psString(psInput.inputValue(entry, 'file_path'));
}

// ps1 line 782: [System.IO.Path]::GetFileName, which also splits on a backslash.
function leafOf(p) {
  wkLap('bom-heal: leafOf');
  return path.basename(String(p).replace(/\\/g, '/'));
}

// ps1 line 777: Test-Path -LiteralPath -PathType Leaf.
function isLeaf(p) {
  wkLap('bom-heal: isLeaf');
  try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

// ps1 lines 778-779: the three UTF-8 BOM bytes at the head of the file.
function hasBom(buf) {
  wkLap('bom-heal: hasBom');
  return buf.length >= 3 && buf[0] === 0xef && buf[1] === 0xbb && buf[2] === 0xbf;
}

// ps1 lines 780-781: decode the bytes after the BOM as UTF-8 and write them back with no BOM.
function healFile(p, buf) {
  wkLap('bom-heal: healFile');
  fs.writeFileSync(p, buf.subarray(3).toString('utf8'), 'utf8');
}

// ps1 lines 773-786 as one function.
function check(ctx) {
  wkLap('bom-heal: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    const p = pathOf(ctx);
    if (!p || !isLeaf(p)) return { verdict: 'allow' };
    const buf = fs.readFileSync(p);
    if (!hasBom(buf)) return { verdict: 'allow' };
    healFile(p, buf);
    return { verdict: 'allow', text: NOTICE_PREFIX + leafOf(p), stderr: NOTICE_PREFIX + leafOf(p) }; // ps1 line 782 writes it to stderr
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
  _internals: { hasBom, leafOf, NOTICE_PREFIX },
};
