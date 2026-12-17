'use strict';
// Guard WRAPPER for tools/wkjs/post/like-trace.js. The library has no name, event, order or check; this file gives it the hub contract.
// It calls addLikedReflexToMd the way tools/wkharness-claude-post.ps1 line 816 calls Add-WkLikedReflexToMd:
//   Add-WkLikedReflexToMd -Command <cmd> -Output <out> -Cwd ([string]$j.cwd) -Family 'claude' -SessionId ([string]$j.session_id)
// Output source order follows the same ps1 line: tool_response.output, then .stdout, then .content, then tool_response as a string.
// JS argument order: addLikedReflexToMd(command, output, cwd, family, homeRoot, opts). opts carries -SessionId (opts.sessionId) and the
// Get-WkFamilyMdPair twin (opts.familyMdPair = lib.familyGlobalMd), so both md routes of Get-WkLikedMdTarget run as in the ps1.
// Command: Get-wkharnessCommandText $j (ps-input.commandText: CommandLine, command, prompt, content, file_path). Cwd: [string]$j.cwd, so an
// empty cwd writes nothing. A unit-test ctx with no raw input object falls back to ctx.toolInput.command and ctx.cwd.
// Event: post. Verdict is always allow. text = the library's returned note, or '' when it returns nothing.
// Library path: ../../post/like-trace.js resolves from tools/wkjs/guards/post/ (this file's canonical folder).
//
// Earlier open differences (from .tmp/like-trace-assess.txt), and where each stands now:
//   D1 SPOKESMAN seat (CLOSED 2026-12-14). The session id goes in as opts.sessionId; like-trace.js spokesmanSeat (Test-WkSpokesmanSeat twin)
//      sends a seat's like to SPOKESMAN.md and keeps it off the family route.
//   D2 FOREIGN skill (CLOSED 2026-12-14). opts.familyMdPair = familyGlobalMd (Get-WkFamilyMdPair twin): a skill not under this repo's skills/
//      goes to the family GLOBAL md (~/.claude/CLAUDE.md for claude), and nothing is written when that file is missing, like the ps1.
//   D3 CAP MEASURE (intended). The library measures the cap against HEAD bytes (git show HEAD:), which is what the fat-md gate checks.
//   D4 NOT-ENGRAVED NOTE (CLOSED earlier). The library returns the same note as Add-WkLikedReflexToMd.ps1 line 359.
// Fail-open: any throw returns { verdict: 'allow', text: '' }.

const os = require('os');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark outside tools/wkjs */ }

let lib = null;
try { lib = require('../../post/like-trace.js'); } catch (_) { lib = null; }
let psInput = null;
try { psInput = require('./ps-input.js'); } catch (_) { psInput = null; }

function rawInput(ctx) {
  wkLap('like-trace-wrap: rawInput');
  return ctx && ctx.input && typeof ctx.input === 'object' && psInput ? ctx.input : null;
}

const NAME = 'like-trace-wrap';
const FAMILY = 'claude'; // ps1 line 816: -Family 'claude'

function pickOutput(ctx) {
  wkLap('like-trace-wrap: pickOutput');
  const j = rawInput(ctx);
  const r = j ? psInput.prop(j, 'tool_response') : ctx.toolResponse;
  if (r && typeof r === 'object' && !Array.isArray(r)) {
    for (const k of ['output', 'stdout', 'content']) {
      const v = psInput ? psInput.prop(r, k) : r[k];
      if (psInput ? psInput.psTruthy(v) : (typeof v === 'string' && v)) return psInput ? psInput.psString(v) : v;
    }
  }
  if (typeof r === 'string' && r) return r;
  if (j) return ''; // ps1 line 816 reads tool_response only
  return typeof ctx.toolOutput === 'string' ? ctx.toolOutput : '';
}

function pickCommand(ctx) {
  wkLap('like-trace-wrap: pickCommand');
  const j = rawInput(ctx);
  if (j) return psInput.psString(psInput.commandText(j)); // ps1: [string](Get-wkharnessCommandText $j)
  const ti = ctx.toolInput;
  if (ti && typeof ti.command === 'string') return ti.command;
  return '';
}

function pickCwd(ctx) {
  wkLap('like-trace-wrap: pickCwd');
  const j = rawInput(ctx);
  if (j) return psInput.psString(psInput.prop(j, 'cwd')); // ps1: -Cwd ([string]$j.cwd); empty writes nothing
  return String(ctx.cwd || ctx.repoRoot || '');
}

function pickSessionId(ctx) {
  wkLap('like-trace-wrap: pickSessionId');
  const j = rawInput(ctx);
  if (j) return psInput.psString(psInput.prop(j, 'session_id')); // ps1: -SessionId ([string]$j.session_id)
  return String(ctx.sid || '');
}

function libLoaded() {
  wkLap('like-trace-wrap: libLoaded');
  return lib !== null && typeof lib.addLikedReflexToMd === 'function';
}

function check(ctx) {
  wkLap('like-trace-wrap: check');
  try {
    if (!ctx || !libLoaded()) return { verdict: 'allow', text: '' };
    const homeRoot = ctx.homeRoot || os.homedir();
    const opts = { sessionId: pickSessionId(ctx) };
    if (typeof lib.familyGlobalMd === 'function') opts.familyMdPair = lib.familyGlobalMd;
    const note = lib.addLikedReflexToMd(pickCommand(ctx), pickOutput(ctx), pickCwd(ctx), FAMILY, homeRoot, opts);
    const n = typeof note === 'string' ? note : '';
    return { verdict: 'allow', text: n, context: n, stderr: '' }; // the ps1 puts the engrave line in additionalContext, not stderr
  } catch (_) {
    return { verdict: 'allow', text: '' };
  }
}

module.exports = {
  name: NAME,
  event: 'post',
  tag: NAME,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { pickOutput, pickCommand, pickCwd, pickSessionId, libLoaded },
};
