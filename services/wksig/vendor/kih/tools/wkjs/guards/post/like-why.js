'use strict';
// PROTO (not wired) - JS twin of Invoke-WkLikeWhyFromToolCall (tools/wkharness-likewhy/Invoke-WkLikeWhyFromToolCall.ps1
// lines 5-120) and of its sibling Update-WkImpressionTrace (tools/wkharness-likewhy/Update-WkImpressionTrace.ps1 lines 1-73).
// Call sites: tools/wkharness-claude-post.ps1 lines 837 and 970 (a second call finds the trace present and only re-writes the same text).
// Event: post. For a shell call "wkappbot skill edit ID ... --like ANCHOR --why TEXT" (ps1 lines 32-36) whose tool output
// does not say error, failed, not found or no match (ps1 line 70), it finds the first step of ID that contains ANCHOR
// (ps1 lines 84-101), appends " //why:TEXT-MODEL" by the trace rules (keep the last two earlier traces, dedupe the same
// text), and writes the step back with wkappbot skill edit --find/--replace (ps1 lines 110-115).
// Seams: ctx.modelTag (default: on Windows run wkagent-name.cmd as ps1 lines 73-81 do; elsewhere the ps1 call fails and
// gives 'unknown', so the twin does not run it), ctx.skillRoots (default: the skill-roots resolver order that
// Get-WkSkillStoreRoots follows, falling back to <repoRoot>/skills), ctx.runEdit(id, find, replace) (default runs the
// wkappbot CLI, as the ps1 does). The command is the first truthy of tool_input.command, output_params.command,
// params.command and the top-level command (ps1 lines 26-28). INTENDED DIFFERENCE: the ps1's earlier fallback to
// Get-wkharnessCommandText (prompt, content, file_path) is not ported, because it lets the text of a Write or an Agent
// prompt that merely mentions a skill edit with --like and --why rewrite a skill.
// PowerShell -match ignores case, so every command regex here carries the i flag; the trace regexes are [regex]::Matches,
// which is case-sensitive but Unicode-aware: \w is [\p{L}\p{Mn}\p{Nd}\p{Pc}] and $ also matches before a final newline.
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const psInput = require('./ps-input.js');
const { execFileSync } = require('child_process');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark: this proto sits outside tools/wkjs until ROOT wires it */ }

const TAG = 'like-why';
const EDIT_RE = /wkappbot\s+skill\s+edit/i; // ps1 line 32
const LIKE_FLAG_RE = /--like\s+/i; // ps1 line 35
const WHY_FLAG_RE = /--why\s+/i; // ps1 line 36
const SKILL_ID_RE = /edit\s+([^\s]+)/i; // ps1 line 40
const ERR_RE = /error|failed|not found|no match/i; // ps1 line 70
const FAMILY_RE = /^(claude|gpt|gemini|agy|codex)[\p{L}\p{Mn}\p{Nd}\p{Pc}.-]*$/iu; // ps1 line 77
const NET_W = '[\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}]'; // .NET \w
const TRACE_SRC = '\\s//why:(.+?)-(' + NET_W + '+)(?=\\s//why:|\\n?$)'; // Update-WkImpressionTrace.ps1 line 39

// ps1 line 31-32: the command text of the shell call. Missing or non-string command is empty.
function commandOf(ctx) {
  wkLap('like-why: commandOf');
  const p = (ctx.input && typeof ctx.input === 'object') ? ctx.input : { tool_input: ctx.toolInput };
  const sub = (o, k) => psInput.prop(psInput.prop(p, o), k);
  for (const c of [sub('tool_input', 'command'), sub('output_params', 'command'), sub('params', 'command'), psInput.prop(p, 'command')]) {
    if (psInput.psTruthy(c)) return psInput.psString(c); // [string]$cand: an argv array joins with spaces
  }
  return '';
}

// ps1 lines 44-48: double-quoted, then single-quoted, then unquoted anchor.
function anchorOf(cmd) {
  wkLap('like-why: anchorOf');
  let m = /--like\s+"([^"]+)"/i.exec(cmd);
  if (!m) m = /--like\s+'([^']+)'/i.exec(cmd);
  if (!m) m = /--like\s+([^\s\-][^\s]*)/i.exec(cmd);
  return m ? m[1] : '';
}

// ps1 lines 50-56: double-quoted, then single-quoted, then the text up to the next flag or end. Trimmed.
function whyOf(cmd) {
  wkLap('like-why: whyOf');
  let m = /--why\s+"([^"]+)"/i.exec(cmd);
  if (!m) m = /--why\s+'([^']+)'/i.exec(cmd);
  if (!m) m = /--why\s+(.+?)(?:\s+--|\s*(?=\n?$))/i.exec(cmd);
  return m ? m[1].trim() : '';
}

// [string] of a parsed JSON object, as PowerShell prints a PSCustomObject: @{key=value; key=value}.
function psObjectString(v) {
  wkLap('like-why: psObjectString');
  if (v === null || v === undefined) return '';
  if (Array.isArray(v)) return v.map(psObjectString).join(' ');
  if (typeof v === 'object') return '@{' + Object.keys(v).map((k) => k + '=' + psObjectString(v[k])).join('; ') + '}';
  return String(v);
}

// ps1 lines 59-66: the first truthy of tool_response.output, tool_response.stdout, tool_response, then the top-level output
// and stdout. An array joins with a newline; anything else is cast with [string], so a response object whose stdout is
// empty is read as @{stdout=; stderr=...} and an error in its stderr still stops the trace (ps1 line 70).
function outputOf(ctx) {
  wkLap('like-why: outputOf');
  const p = (ctx.input && typeof ctx.input === 'object') ? ctx.input : { tool_response: ctx.toolResponse };
  const r = psInput.prop(p, 'tool_response');
  const cands = [psInput.prop(r, 'output'), psInput.prop(r, 'stdout'), r, psInput.prop(p, 'output'), psInput.prop(p, 'stdout')];
  for (const c of cands) {
    if (!psInput.psTruthy(c)) continue;
    if (Array.isArray(c)) return c.map(psObjectString).join('\n');
    return psObjectString(c);
  }
  return '';
}

// ps1 lines 73-81: a family-shaped model line, with claude-X reduced to X. Anything else is 'unknown'.
function modelOf(ctx) {
  wkLap('like-why: modelOf');
  const src = ctx.modelTag !== undefined ? ctx.modelTag : defaultAgentName();
  const lines = String(src || '').split(/\r\n|\r|\n/).map((l) => l.trim()).filter(Boolean); // ps1 line 75: each output line, trimmed
  const raw = lines.find((l) => FAMILY_RE.test(l)) || ''; // ps1 lines 76-78: the first family-shaped line
  if (!raw) return 'unknown';
  const m = new RegExp('^claude-(' + NET_W + '+)', 'iu').exec(raw); // ps1 line 81
  return m ? m[1] : raw;
}

// ps1 line 75: & wkagent-name.cmd. Only on Windows: elsewhere the .cmd does not run and the ps1 catch leaves 'unknown'.
// cmd.exe gets a fixed argument list (no payload text), with a bound so a slow namer cannot hold the hook.
function defaultAgentName() {
  wkLap('like-why: defaultAgentName');
  if (process.platform !== 'win32') return '';
  try {
    return execFileSync('cmd.exe', ['/d', '/c', 'wkagent-name.cmd'], { encoding: 'utf8', timeout: 3000, windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'] });
  } catch (_) {
    return '';
  }
}

// Get-ChildItem -Recurse -Depth 2 for <id>.skill.json under one root (ps1 line 90). Returns the first hit or null.
function findSkillFile(dir, wanted, depth) {
  wkLap('like-why: findSkillFile');
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return null; }
  for (const e of entries) {
    if (e.isFile() && e.name.toLowerCase() === wanted) return path.join(dir, e.name);
  }
  if (depth <= 0) return null;
  for (const e of entries) {
    if (e.isDirectory()) {
      const f = findSkillFile(path.join(dir, e.name), wanted, depth - 1);
      if (f) return f;
    }
  }
  return null;
}

// ps1 lines 84-100: the first step of the skill that contains the anchor (ordinal, case-sensitive). '' when none.
function stepOf(skillId, anchor, roots) {
  wkLap('like-why: stepOf');
  const wanted = (skillId + '.skill.json').toLowerCase();
  for (const root of roots) {
    const file = findSkillFile(root, wanted, 2);
    if (!file) continue;
    let doc;
    try { doc = JSON.parse(fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '')); } catch (_) { return ''; } // Get-Content -Encoding UTF8 drops a BOM; the ps1 catch sets $null
    const raw = psInput.prop(doc, 'steps'); // @($doc.steps): the key ignoring case, a single step as a list of one
    const steps = raw === undefined || raw === null ? [] : (Array.isArray(raw) ? raw : [raw]);
    for (const st of steps) {
      const s = String(st);
      if (s && s.includes(anchor)) return s;
    }
  }
  return '';
}

function escapeRe(s) {
  wkLap('like-why: escapeRe');
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// Update-WkImpressionTrace.ps1 lines 1-73. Returns the new step text.
function updateImpressionTrace(stepText, impressionText, modelTag) {
  wkLap('like-why: updateImpressionTrace');
  try {
    if (!stepText || !String(stepText).trim()) return stepText; // lines 10-12
    if (!impressionText || !String(impressionText).trim()) return stepText; // lines 15-17
    const text = String(impressionText).trim(); // line 20
    const present = new RegExp('\\s//why:' + escapeRe(text) + '(?:-' + NET_W + '+)?(?=\\s//why:|\\n?$)', 'u'); // lines 24-25
    if (present.test(stepText)) return stepText; // dedupe, plain or with any -TAG suffix
    const newTrace = !modelTag || modelTag === 'unknown' ? ' //why:' + text : ' //why:' + text + '-' + modelTag; // lines 30-35
    const matches = [];
    const re = new RegExp(TRACE_SRC, 'gu');
    let m;
    while ((m = re.exec(stepText)) !== null) matches.push(m); // line 42
    if (matches.length === 0) return stepText + newTrace; // lines 44-47
    const keep = matches.slice(-2); // line 50: last two earlier traces
    const cleanText = stepText.replace(new RegExp(TRACE_SRC, 'gu'), ''); // line 53
    const traceString = keep.map((x) => ' //why:' + x[1] + '-' + x[2]).join('') + newTrace; // lines 56-64
    return cleanText + traceString;
  } catch (_) {
    return stepText; // lines 69-71
  }
}

// The default edit: the wkappbot CLI, as the ps1 runs it (lines 110-115). The selftest never uses it.
function defaultEdit(id, find, replace) {
  wkLap('like-why: defaultEdit');
  execFileSync('wkappbot', ['skill', 'edit', id, '--find', find, '--replace', replace], { stdio: 'ignore', timeout: 15000, windowsHide: true });
}

// Invoke-WkLikeWhyFromToolCall.ps1 lines 20-119 as one function. Returns allow in every case.
function check(ctx) {
  wkLap('like-why: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    const cmd = commandOf(ctx);
    if (!cmd || !EDIT_RE.test(cmd) || !LIKE_FLAG_RE.test(cmd) || !WHY_FLAG_RE.test(cmd)) return { verdict: 'allow' };
    const idM = SKILL_ID_RE.exec(cmd);
    if (!idM) return { verdict: 'allow' };
    const skillId = idM[1];
    const anchor = anchorOf(cmd);
    if (!anchor) return { verdict: 'allow' };
    const why = whyOf(cmd);
    if (!why) return { verdict: 'allow' };
    const out = outputOf(ctx);
    if (out && ERR_RE.test(out)) return { verdict: 'allow' }; // line 70: a failed edit is not recorded
    const root = String(ctx.repoRoot || process.cwd());
    let roots; // ps1 lines 86-90: Get-WkSkillStoreRoots; the twin uses the shared resolver order, as forced-study-out does
    if (Array.isArray(ctx.skillRoots)) roots = ctx.skillRoots.map(String);
    else { try { roots = require('../common/skill-roots').resolverRoots({ cwdRepo: root, env: process.env }).map((r) => r.dir); } catch (_) { roots = []; } if (!roots.length) roots = [path.join(root, 'skills')]; }
    const step = stepOf(skillId, anchor, roots);
    if (!step) return { verdict: 'allow' };
    const next = updateImpressionTrace(step, why, modelOf(ctx));
    const edit = typeof ctx.runEdit === 'function' ? ctx.runEdit : defaultEdit;
    try { edit(skillId, step, next); } catch (_) { /* fail-open: a failed edit leaves the skill unchanged */ }
    return { verdict: 'allow' };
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
  _internals: { psObjectString, commandOf, anchorOf, whyOf, outputOf, modelOf, stepOf, updateImpressionTrace },
};
