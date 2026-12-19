'use strict';
// Shared PowerShell-behaviour readers for the sector A post twins (stall-reset-agent, bg-pending, agent-done,
// direct-exec, gitignore-ensure, debug-log, root-beat, forced-like-pay). Each function mirrors one ps1 idiom so the
// twins agree with tools/wkharness-claude-post.ps1 on every platform:
//   inputObject / inputValue / commandText -- Get-wkharnessInputObject, Get-wkharnessInputValue and
//     Get-wkharnessCommandText (tools/wkharness-common-utils.ps1 lines 93-142). PSObject.Properties[name] matches a
//     key without case, and [string] of an array joins the items with spaces.
//   psTruthy -- the PowerShell if ($x) test.
//   psString -- the PowerShell [string] cast for JSON values.
//   tempDir -- $env:TEMP (wkharness-run.sh points TEMP at <repo>/.tmp on posix, so os.tmpdir() alone is wrong).
//   eolOf -- [Environment]::NewLine, which Add-Content and Set-Content append (CRLF on Windows).
//   round1 -- [math]::Round(x, 1), which rounds a midpoint to even.
//   selfTestOn -- the $env:wkharness_SELFTEST -ne '1' gates.
// Pure helpers: nothing here touches the file system.

const os = require('os');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const COMMAND_NAMES = ['CommandLine', 'command', 'prompt', 'content', 'file_path']; // utils.ps1 line 137
const PATH_ALTS = ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path']; // utils.ps1 line 120

// PowerShell if ($x): null, '', 0, $false and an empty array are false; a one-item array takes its item's truth.
function psTruthy(v) {
  wkLap('ps-shim: psTruthy');
  if (v === null || v === undefined) return false;
  if (Array.isArray(v)) return v.length === 0 ? false : (v.length === 1 ? psTruthy(v[0]) : true);
  if (typeof v === 'string') return v.length > 0;
  if (typeof v === 'number') return v !== 0;
  if (typeof v === 'boolean') return v;
  return true; // a PSCustomObject is true even when empty
}

// PowerShell [string] of a ConvertFrom-Json value: arrays join with a space ($OFS), booleans read True and False,
// objects read @{key=value; ...}.
function psString(v) {
  wkLap('ps-shim: psString');
  if (v === null || v === undefined) return '';
  if (typeof v === 'string') return v;
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (typeof v === 'number') return String(v);
  if (Array.isArray(v)) return v.map(psString).join(' ');
  if (typeof v === 'object') return '@{' + Object.keys(v).map((k) => k + '=' + psString(v[k])).join('; ') + '}';
  return String(v);
}

// PSObject.Properties[name]: the first key equal to name without case, or undefined.
function propKey(source, name) {
  wkLap('ps-shim: propKey');
  if (!source || typeof source !== 'object' || Array.isArray(source)) return undefined;
  if (Object.prototype.hasOwnProperty.call(source, name)) return name;
  const low = String(name).toLowerCase();
  return Object.keys(source).find((k) => k.toLowerCase() === low);
}

// Get-wkharnessInputObject: tool_input, else input, else arguments (each only when truthy), else null.
function inputObject(payload) {
  wkLap('ps-shim: inputObject');
  if (!payload || typeof payload !== 'object') return null;
  for (const name of ['tool_input', 'input', 'arguments']) {
    const k = propKey(payload, name);
    if (k !== undefined && psTruthy(payload[k])) return payload[k];
  }
  return null;
}

// One property read with the ps1 test: present, not null, and [string] not empty.
function pick(source, name) {
  wkLap('ps-shim: pick');
  const k = propKey(source, name);
  if (k === undefined) return undefined;
  const val = source[k];
  if (val === null || val === undefined || psString(val) === '') return undefined;
  return val;
}

// Get-wkharnessInputValue: the input object first, then the top-level payload, then (for paths) the aliases.
function inputValue(payload, name) {
  wkLap('ps-shim: inputValue');
  const obj = inputObject(payload);
  let v = pick(obj, name);
  if (v !== undefined) return v;
  v = pick(payload, name);
  if (v !== undefined) return v;
  if (name === 'file_path' || name === 'path') {
    for (const alt of PATH_ALTS) {
      v = pick(obj, alt);
      if (v !== undefined) return v;
      v = pick(payload, alt);
      if (v !== undefined) return v;
    }
  }
  return undefined;
}

// Get-wkharnessCommandText: [string] of the first truthy value among COMMAND_NAMES, or ''.
function commandText(payload) {
  wkLap('ps-shim: commandText');
  for (const name of COMMAND_NAMES) {
    const v = inputValue(payload, name);
    if (psTruthy(v)) return psString(v);
  }
  return '';
}

// The raw hook payload a twin should read: ctx.input from the hub; a test may pass ctx.payload.
function payloadOf(ctx) {
  wkLap('ps-shim: payloadOf');
  if (!ctx) return {};
  if (ctx.payload && typeof ctx.payload === 'object') return ctx.payload;
  if (ctx.input && typeof ctx.input === 'object') return ctx.input;
  // a hand-built ctx without the payload: rebuild the parts the readers use
  const p = {};
  if (ctx.toolName) p.tool_name = ctx.toolName;
  const ti = ctx.toolInput && typeof ctx.toolInput === 'object' ? Object.assign({}, ctx.toolInput) : {};
  if (ctx.command && !ti.command) ti.command = ctx.command;
  if (Object.keys(ti).length > 0) p.tool_input = ti;
  if (ctx.toolResponse !== undefined) p.tool_response = ctx.toolResponse;
  else if (ctx.tool_response !== undefined) p.tool_response = ctx.tool_response;
  if (ctx.sid) p.session_id = ctx.sid;
  return p;
}

// $env:TEMP. ctx.tempDir is the test seam; the env comes from ctx.env when given, else the process.
function tempDir(ctx) {
  wkLap('ps-shim: tempDir');
  if (ctx && ctx.tempDir) return String(ctx.tempDir);
  const env = (ctx && ctx.env) || process.env;
  return String(env.TEMP || env.TMP || os.tmpdir());
}

// [Environment]::NewLine. ctx.eol, then ctx.platform, are test seams.
function eolOf(ctx) {
  wkLap('ps-shim: eolOf');
  if (ctx && typeof ctx.eol === 'string') return ctx.eol;
  const plat = (ctx && ctx.platform) || process.platform;
  return plat === 'win32' ? '\r\n' : '\n';
}

// [math]::Round(x, 1): scale by 10, round a midpoint to even, scale back (the .NET double path).
function round1(x) {
  wkLap('ps-shim: round1');
  const r = Number(x) * 10;
  const f = Math.floor(r);
  const diff = r - f;
  let n;
  if (diff < 0.5) n = f;
  else if (diff > 0.5) n = f + 1;
  else n = (f % 2 === 0) ? f : f + 1;
  return n / 10;
}

// $env:wkharness_SELFTEST -eq '1'. ctx.harnessSelfTest (boolean) wins when a test sets it.
function selfTestOn(ctx) {
  wkLap('ps-shim: selfTestOn');
  if (ctx && typeof ctx.harnessSelfTest === 'boolean') return ctx.harnessSelfTest;
  const env = (ctx && ctx.env) || process.env;
  return env.wkharness_SELFTEST === '1';
}

// Get-Content -Raw drops a leading byte-order mark (Windows PowerShell 5.1 Set-Content -Encoding UTF8 writes one).
function stripBom(text) {
  wkLap('ps-shim: stripBom');
  const t = String(text);
  return t.charCodeAt(0) === 0xFEFF ? t.slice(1) : t;
}

// [DateTimeOffset]::UtcNow.ToString('o'): seven fraction digits and +00:00 (toISOString gives three digits and Z).
function utcRoundTrip(d) {
  wkLap('ps-shim: utcRoundTrip');
  return (d instanceof Date ? d : new Date()).toISOString().replace(/Z$/, '0000+00:00');
}

// Get-Date -Format 'o': local time, seven fraction digits and the local offset (+09:00).
function localRoundTrip(d) {
  wkLap('ps-shim: localRoundTrip');
  const t = d instanceof Date ? d : new Date();
  const p = (n, w) => String(n).padStart(w || 2, '0');
  const off = -t.getTimezoneOffset();
  const sign = off >= 0 ? '+' : '-';
  const a = Math.abs(off);
  return t.getFullYear() + '-' + p(t.getMonth() + 1) + '-' + p(t.getDate()) + 'T' + p(t.getHours()) + ':' + p(t.getMinutes()) +
    ':' + p(t.getSeconds()) + '.' + p(t.getMilliseconds(), 3) + '0000' + sign + p(Math.floor(a / 60)) + ':' + p(a % 60);
}

// tool_name -eq / -in: PowerShell compares strings without case.
function toolIs(name, list) {
  wkLap('ps-shim: toolIs');
  const low = String(name || '').toLowerCase();
  return list.some((t) => t.toLowerCase() === low);
}

module.exports = {
  name: 'ps-shim',
  psTruthy,
  psString,
  propKey,
  inputObject,
  inputValue,
  commandText,
  payloadOf,
  tempDir,
  eolOf,
  round1,
  selfTestOn,
  toolIs,
  stripBom,
  utcRoundTrip,
  localRoundTrip,
  COMMAND_NAMES,
  PATH_ALTS,
};
