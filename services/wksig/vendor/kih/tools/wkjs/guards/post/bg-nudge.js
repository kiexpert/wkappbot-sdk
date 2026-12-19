'use strict';
// .tmp/post-ports/bg-nudge.js -- PROTO (not wired). JS twin of the background-delegation jisikhwa nudge in
// tools/wkharness-claude-post.ps1 lines 705-717 (comment 705-708, gate line 709, body 710-716).
// Event: post. check() returns the nudge text in context; the caller prints or joins it.
// Trigger (ps1 lines 711-713), either of:
//   A. tool_name Agent with run_in_background truthy (read from tool_input, else from the top-level payload).
//   B. a launcher dispatch: tool Bash, PowerShell or shell_command whose command, with quoted substrings stripped,
//      matches the launcher pattern of Test-OpusParallelDelegationTarget (tools/wkharness-common-classify.ps1:221-244).
// Input readers mirror Get-wkharnessInputObject, Get-wkharnessInputValue and Get-wkharnessCommandText
// (tools/wkharness-common-utils.ps1:93-142). Every read is a plain property read of the payload argument.
// State: the ps1 WRITES $script:_wkPostNudgeContext, an in-process script variable of the hook run, not a file.
//   This port ports only the decision and the text. It writes nothing; the caller joins context with ' | ' as the ps1 does.
// Gate: skipped when ctx.env.wkharness_SELFTEST is '1' (ps1 line 709). The env is read through ctx, never from the process.
// Fail-open: any throw inside check() returns context [].
// .NET semantics ported (audit 1214, fixed here): -eq 'Agent' and -notin the launch tools compare case-insensitively; PSObject
//   property lookup (Get-wkharnessInputValue) is case-insensitive on the key; [string] of an array joins with spaces and a value's
//   truthiness follows PowerShell (an empty or one-falsy-element array is false); the launcher regex uses the .NET classes:
//   \w = [\p{L}\p{Mn}\p{Nd}\p{Pc}], \b word chars = \w plus U+200C/U+200D, \s = [\t\n\v\f\r\x85\p{Z}] (so a Unicode
//   folder prefix such as ./<hangul>/wkcodex counts, as in .NET).
// KNOWN DIFFERENCES left (exotic only): case folding of non-ASCII look-alikes (Kelvin sign, long s, dotted I) under (?i) follows
//   JS u-mode simple folding, not the .NET culture table; [string] of a nested object or a non-integer number is approximated;
//   PowerShell 7 ConvertFrom-Json turns an ISO date string into a DateTime, which this port keeps as the string.
// order: null. ROOT assigns the slot against the post-hook order table when wiring.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'bg-nudge';

// ps1 line 714, byte for byte (single-quoted PowerShell string, no escapes inside).
const NUDGE_TEXT = '[jisikhwa-reflex] delegation dispatched -- FIRST, in this same turn, run one live check that the order is really running and print its line (for a root: wkroot.cmd roots -json shows alive; for a sector: its output file grows; for a fix: the command that used to fail); waiting for the report is never the check and a check left for the successor is not done. THEN do not idle: knowledge-ify the process + any failures, or connect a reflex (wkappbot skill read knowledge-ification-procedure-jisikhwa)';

// ps1 line 711 tests the name Agent; ps1 line 712 passes these tool names to Test-OpusParallelDelegationTarget.
const LAUNCH_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
// ps1 wkharness-common-utils.ps1:137 search order for the command text.
const COMMAND_NAMES = ['CommandLine', 'command', 'prompt', 'content', 'file_path'];
// ps1 wkharness-common-utils.ps1:120, used only when the name is file_path or path.
const PATH_ALTS = ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path'];
// .NET regex classes as JS u-mode classes (contents only, to be wrapped in [...]).
const NET_WS = '\\t\\n\\v\\f\\r\\x85\\p{Z}';          // .NET \s
const NET_W = '\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}';                 // .NET \w
const NET_B = NET_W + '\\u200C\\u200D';                       // .NET \b word chars; \b after a word char = (?![NET_B])
// ps1 wkharness-common-classify.ps1:243, with \A as ^ and \z as $ (no m flag, so each is the whole-input anchor),
// \s, \w and \b written as the .NET classes above.
const LAUNCHER_RE = new RegExp('(?:^|[\\r\\n]|(?:&&|\\|\\||;|\\|&|\\||&)[' + NET_WS + ']+)(?:[' + NET_W + './\\\\]*[\\\\/])?' +
  '(?:Agent\\.(?:cmd|ps1)|codex(?![' + NET_B + '])|wk(?:codex|gemini|gpt|opus|sonnet|haiku|groq|cerbras|claude|ask)(?![' + NET_B + '])|' +
  'wkroot(?:\\.cmd)?(?=[' + NET_WS + ']|$)(?![' + NET_WS + ']+(?:roots|list|status|help)(?![' + NET_B + '])|[' + NET_WS + ']+-))', 'iu');

// ps1 wkharness-common-classify.ps1:241, quoted substrings removed before the launcher match.
function stripQuoted(cmd) {
  wkLap('bg-nudge: stripQuoted');
  return String(cmd).replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
}

// PowerShell truthiness: an array is false when empty, its element's truthiness when it has one element, else true.
function psTruthy(v) {
  wkLap('bg-nudge: psTruthy');
  if (Array.isArray(v)) return v.length === 0 ? false : (v.length === 1 ? psTruthy(v[0]) : true);
  return Boolean(v);
}

// One element inside [string] of a collection: a nested array prints its type name, an object its @{k=v} form.
function psElemString(v) {
  wkLap('bg-nudge: psElemString');
  if (Array.isArray(v)) return 'System.Object[]';
  return psString(v);
}

// PowerShell [string] cast of a ConvertFrom-Json value: an array joins its elements with a space ($OFS).
function psString(v) {
  wkLap('bg-nudge: psString');
  if (v === null || v === undefined) return '';
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (Array.isArray(v)) return v.map(psElemString).join(' ');
  if (typeof v === 'object') {
    const keys = Object.keys(v);
    return keys.length ? '@{' + keys.map((k) => k + '=' + psElemString(v[k])).join('; ') + '}' : '';
  }
  return String(v);
}

// PSObject.Properties[name]: the key is matched case-insensitively (an exact key wins).
function ciKey(source, key) {
  wkLap('bg-nudge: ciKey');
  if (!source || typeof source !== 'object' || Array.isArray(source)) return undefined;
  if (Object.prototype.hasOwnProperty.call(source, key)) return key;
  const low = String(key).toLowerCase();
  return Object.keys(source).find((k) => k.toLowerCase() === low);
}

// ps1 Get-wkharnessInputObject: tool_input, else input, else arguments, else null (each by a case-insensitive key, if truthy).
function inputObject(payload) {
  wkLap('bg-nudge: inputObject');
  if (!payload) return null;
  for (const name of ['tool_input', 'input', 'arguments']) {
    const k = ciKey(payload, name);
    if (k !== undefined && psTruthy(payload[k])) return payload[k];
  }
  return null;
}

// One property of one source, as the ps1 Properties test plus the null and empty-string test.
function pick(source, key) {
  wkLap('bg-nudge: pick');
  const k = ciKey(source, key);
  if (k === undefined) return undefined;
  const val = source[k];
  if (val === null || val === undefined || psString(val) === '') return undefined;
  return val;
}

// ps1 Get-wkharnessInputValue: the input object first, then the top-level payload, then (for paths) the aliases.
function inputValue(payload, name) {
  wkLap('bg-nudge: inputValue');
  const obj = inputObject(payload);
  const direct = pick(obj, name);
  if (direct !== undefined) return direct;
  const top = pick(payload, name);
  if (top !== undefined) return top;
  if (name === 'file_path' || name === 'path') {
    for (const alt of PATH_ALTS) {
      const fromObj = pick(obj, alt);
      if (fromObj !== undefined) return fromObj;
      const fromTop = pick(payload, alt);
      if (fromTop !== undefined) return fromTop;
    }
  }
  return undefined;
}

// ps1 Get-wkharnessCommandText: the first non-empty of COMMAND_NAMES, as text, or ''.
function commandText(payload) {
  wkLap('bg-nudge: commandText');
  for (const name of COMMAND_NAMES) {
    const val = inputValue(payload, name);
    if (psTruthy(val)) return psString(val);
  }
  return '';
}

// [string]$j.tool_name, with the case-insensitive property read of a PSCustomObject.
function toolNameOf(payload) {
  wkLap('bg-nudge: toolNameOf');
  const k = ciKey(payload, 'tool_name');
  return k === undefined ? '' : psString(payload[k]);
}

// ps1 line 711: tool_name -eq 'Agent' (case-insensitive) and the run_in_background value is truthy.
function isBackgroundAgent(payload) {
  wkLap('bg-nudge: isBackgroundAgent');
  if (!payload || toolNameOf(payload).toLowerCase() !== 'agent') return false;
  return psTruthy(inputValue(payload, 'run_in_background'));
}

// ps1 line 712 with Test-OpusParallelDelegationTarget (classify.ps1:221-244): -notin is case-insensitive; false when tool or command is empty.
function isLauncherDispatch(payload) {
  wkLap('bg-nudge: isLauncherDispatch');
  const tool = toolNameOf(payload).toLowerCase();
  if (!LAUNCH_TOOLS.some((t) => t.toLowerCase() === tool)) return false;
  const cmd = commandText(payload);
  if (!cmd) return false;
  return LAUNCHER_RE.test(stripQuoted(cmd));
}

// ps1 lines 709-717 as one function. The gate is read from ctx.env; nothing is read from the process.
function check(payload, ctx) {
  wkLap('bg-nudge: check');
  try {
    const c = ctx || {};
    const env = c.env || {};
    if (env.wkharness_SELFTEST === '1') return { context: [] };
    if (!payload) return { context: [] };
    if (isBackgroundAgent(payload) || isLauncherDispatch(payload)) return { context: [NUDGE_TEXT] };
    return { context: [] };
  } catch (_) {
    return { context: [] };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null,
  check,
  _internals: { stripQuoted, psTruthy, psString, psElemString, ciKey, inputObject, pick, inputValue, commandText, toolNameOf,
    isBackgroundAgent, isLauncherDispatch, NUDGE_TEXT, LAUNCHER_RE, LAUNCH_TOOLS, COMMAND_NAMES, PATH_ALTS, NET_WS, NET_W, NET_B },
};
