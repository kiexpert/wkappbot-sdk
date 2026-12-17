'use strict';
// .tmp/post-ports/onload-warn.js -- PROTO (not wired). JS twin of the on-load WARN in
// tools/wkharness-claude-post.ps1 lines 191-203 (host gates and nudge context at host line 199), with the
// stderr text of tools/wkharness-guards-onload-enforce.ps1 line 145 (Test-WkOnLoadCompliance).
// Event: post. DECISION ONLY: this module computes no compliance state. The state comes from
// ctx.complianceState(payload), which the runner wires to the pre guard's on-load/compliance.js.
// The module returns text; the runner prints it. It has no fs import, no process spawn and no write call.
// Fail-open: a throw from ctx.complianceState allows silently (enforce.ps1 lines 148-149 catch).
// order: placeholder 91. ROOT sets the real slot against the post-hook order table before wiring.
// AUDIT 1214 (sector C) fix, pinned by onload-warn.selftest.js: the reason is spliced in as PowerShell string
// interpolation does "$($state.reason)": $null is empty, a bool is True/False, an array joins its items with one space.
// KNOWN DIFFERENCES (kept on purpose):
//   - the state source: the ps1 scans Get-WkActiveSessionJsonl with no model family, inside a runspace capped at 20 s
//     (a scan over the cap gives a non-compliant timeout state, which warns); the twin takes ctx.complianceState, which
//     the runner builds from guards/pre/on-load/compliance.js over the payload transcript_path. The cap is not ported.
//   - the parallel-reads call after the warn (host lines 204-206) names Invoke-WkOnLoadParallelReads, which no file
//     defines (the module defines Invoke-WkOnLoadMandatoryReadsParallel), so it never runs; not ported.
//   - a state that is not an object (a bare string, number or array) is silent here; the ps1 would read its .compliant
//     as $null and warn. Neither state source returns one.
//   - an object reason is spliced as String(); PowerShell would print its own type text.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'onload-warn';

// enforce.ps1 line 145, stderr. $($state.reason) sits between the prefix and the suffix; the suffix starts with the period.
const STDERR_PREFIX = '[on-load] mandatory reflex reads stale/missing: ';
const STDERR_SUFFIX = '.\n  Wire your reflexes (the 3 pillars + routing): wkappbot skill read on-load ; wkappbot skill read foundation-is-roots-charge-not-a-chore ; your model reflection (wkappbot skill search <model> reflection) ; wkappbot skill read hippocampus-living-memory ; wkappbot skill read proto-to-live-wiring';

// claude-post.ps1 line 199, nudge context. $($_olState.reason) sits between the prefix and the suffix.
const CONTEXT_PREFIX = '[on-load] mandatory reflex reads stale/missing: ';
const CONTEXT_SUFFIX = '.\n  Wire your reflexes: wkappbot skill read on-load ; wkappbot skill read suggest-workflow ; wkappbot skill read ask-suggest-priority-batching';

// PowerShell string interpolation of one value: $null -> '', $true -> 'True', an array -> items joined by $OFS (' ').
function psText(v, nested) {
  wkLap('onload-warn: psText');
  if (v === undefined || v === null) return '';
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (Array.isArray(v)) return nested ? 'System.Object[]' : v.map((x) => psText(x, true)).join(' ');
  return String(v);
}

// "$($state.reason)" in enforce.ps1 line 145 and claude-post.ps1 line 199.
function reasonText(state) {
  wkLap('onload-warn: reasonText');
  return psText(state.reason, false);
}

function stderrText(reason) {
  wkLap('onload-warn: stderrText');
  return STDERR_PREFIX + reason + STDERR_SUFFIX;
}

function contextText(reason) {
  wkLap('onload-warn: contextText');
  return CONTEXT_PREFIX + reason + CONTEXT_SUFFIX;
}

// host line 193 (env gate, SELFTEST is '1' means silent) and host line 195 (Test-Path on the enforce module).
function gatesOpen(ctx) {
  wkLap('onload-warn: gatesOpen');
  const env = ctx.env || {};
  if (env.wkharness_SELFTEST === '1') return false;
  if (typeof ctx.fileExists !== 'function' || !ctx.enforcePath) return false;
  return ctx.fileExists(ctx.enforcePath) === true;
}

// Calls the injected state source. A throw or a missing source allows silently (fail-open).
function readState(payload, ctx) {
  wkLap('onload-warn: readState');
  if (typeof ctx.complianceState !== 'function') return null;
  try {
    return ctx.complianceState(payload);
  } catch (_) {
    return { compliant: true, reason: 'guard error (fail-open)' };
  }
}

// ps1 tests "-and -not $state.compliant": a falsy compliant field warns, a truthy one stays silent.
function warnOf(state) {
  wkLap('onload-warn: warnOf');
  if (!state || typeof state !== 'object') return null;
  if (state.compliant) return null;
  const reason = reasonText(state);
  return { stderr: stderrText(reason), context: contextText(reason) };
}

function check(payload, ctx) {
  wkLap('onload-warn: check');
  const out = { context: [], stderr: [] };
  const c = ctx || {};
  try {
    if (!gatesOpen(c)) return out;
    const w = warnOf(readState(payload, c));
    if (w) {
      out.stderr.push(w.stderr);
      out.context.push(w.context);
    }
  } catch (_) { /* fail-open: any unexpected error is silent, as the ps1 try/catch at host line 203 */ }
  return out;
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 91,
  check,
  _internals: {
    psText, reasonText, stderrText, contextText, gatesOpen, readState, warnOf,
    STDERR_PREFIX, STDERR_SUFFIX, CONTEXT_PREFIX, CONTEXT_SUFFIX,
  },
};
