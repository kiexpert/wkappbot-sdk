'use strict';
// PROTO (not wired) - JS twin of the forced-study MARKER duty of tools/wkharness-claude-post.ps1 (call sites at lines 837
// and 1000 through Invoke-WkForcedStudyFromToolOutput). Mirrors Invoke-WkForcedStudyFromToolOutput.ps1 lines 5-23 and
// Add-WkForcedStudy.ps1 lines 8-51.
// Event: post. When a tool output names "wkappbot skill read ID" (Add-WkForcedStudy.ps1 line 12), every distinct id that
// resolves to an installed <id>.skill.json is appended to <repo>/.tmp/forced-study-<sid>.txt, one id per line (lines 16, 33-49).
// The pre reader is tools/wkjs/guards/pre/on-load/compliance.js pendingIds(), which splits that file on CRLF or LF and reads
// each line as an id (compliance.js line 21). That reader does not trim, so this twin writes bare lines with no byte-order mark.
// Seams: ctx.repoRoot (ps1 uses Get-Location), ctx.skillRoots (ps1 uses the git toplevel skills folder plus a fixed D: path
// and the HQ roots of Get-WkSkillStoreRoots, not ported; default is <repoRoot>/skills).
// Fail-open: any throw returns allow.

const fs = require('fs');
const path = require('path');
const psInput = require('./ps-input.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark: this proto sits outside tools/wkjs until ROOT wires it */ }

const TAG = 'forced-study-out';
const READ_RE = /wkappbot\s+skill\s+read\s+([A-Za-z0-9_.\-]+)/g; // Add-WkForcedStudy.ps1 line 12
const SKIP_IDS = ['forced-study', 'wkharness-guards', 'agy-sandbox', 'emergency-write-freeze',
  'harness-source-edit-requires-skill-lock', 'harness-guards', 'harness:study-lock']; // Add-WkForcedStudy.ps1 line 37
const SKILL_SUFFIX = '.skill.json'; // Add-WkForcedStudy.ps1 line 19 builds the same suffix by char code

// Invoke-WkForcedStudyFromToolOutput.ps1 line 8 and the ps1 call site line 837: the output is tool_response.output only.
function outputOf(ctx) {
  wkLap('forced-study-out: outputOf');
  // ps1: if ($j.tool_response -and $j.tool_response.output) { [string]$j.tool_response.output }. The property is found
  // ignoring case, and [string] of an array joins its items with a space.
  const r = ctx.toolResponse;
  const out = r && typeof r === 'object' ? psInput.prop(r, 'output') : undefined;
  return psInput.psTruthy(out) ? psInput.psString(out) : '';
}

// Invoke-WkForcedStudyFromToolOutput.ps1 lines 10-12: session_id, then sessionId, else empty.
function sidOf(ctx) {
  wkLap('forced-study-out: sidOf');
  const v = ctx.sid || ctx.session_id || ctx.sessionId;
  return v ? String(v) : '';
}

// Recursive search of one skills root for <wanted> (lower case). A missing root is a silent miss (ps1 line 42).
function hasSkillFile(dir, wanted) {
  wkLap('forced-study-out: hasSkillFile');
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return false; }
  for (const e of entries) {
    if (e.isFile() && e.name.toLowerCase() === wanted) return true;
  }
  for (const e of entries) {
    if (e.isDirectory() && hasSkillFile(path.join(dir, e.name), wanted)) return true;
  }
  return false;
}

// Add-WkForcedStudy.ps1 lines 11-51. Returns the number of ids written.
function collect(root, sid, msg, skillRoots) {
  wkLap('forced-study-out: collect');
  const hits = [];
  const re = new RegExp(READ_RE.source, 'g');
  let m;
  while ((m = re.exec(msg)) !== null) hits.push(m[1]);
  if (hits.length === 0) return 0; // line 13: nothing to record, and .tmp is not created
  const dir = path.join(root, '.tmp');
  if (!fs.existsSync(dir)) fs.mkdirSync(dir); // lines 14-15 create it
  const file = path.join(dir, 'forced-study-' + sid + '.txt'); // line 16
  let raw = '';
  try { raw = fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, ''); } catch (_) { raw = ''; } // line 20: a missing file is an empty set; Get-Content drops the BOM Windows PowerShell Add-Content -Encoding UTF8 writes
  const seen = new Set(raw.split(/\r?\n/).filter(Boolean).map((s) => s.toLowerCase())); // -in is case-insensitive
  const skip = new Set(SKIP_IDS);
  let written = 0;
  for (const hit of hits) {
    const id = hit.replace(/[.,;:!?]+$/, ''); // line 36: TrimEnd of sentence punctuation
    const low = id.toLowerCase();
    if (!id || seen.has(low) || skip.has(low)) continue; // line 37: dedupe and the excluded ids
    if (!skillRoots.some((r) => hasSkillFile(r, low + SKILL_SUFFIX))) continue; // lines 38-48: only installed skills
    const lead = raw && !raw.endsWith('\n') ? '\n' : ''; // a ledger without a final newline is not glued onto
    try { fs.appendFileSync(file, lead + id + '\n', 'utf8'); } catch (_) { continue; } // line 46 Add-Content -EA SilentlyContinue: a failed write skips this id only
    raw += lead + id + '\n';
    seen.add(low);
    written++;
  }
  return written;
}

// Invoke-WkForcedStudyFromToolOutput.ps1 lines 7-22 as one function. Returns allow in every case.
function check(ctx) {
  wkLap('forced-study-out: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    const msg = outputOf(ctx);
    const sid = sidOf(ctx);
    if (!msg || !sid) return { verdict: 'allow' }; // Invoke lines 8 and 13
    const root = String(ctx.repoRoot || process.cwd());
    // default: the one resolver order (repo skills, sdk, skill repos, then the HQ cache), as Get-WkSkillStoreRoots adds them
    let skillRoots;
    if (Array.isArray(ctx.skillRoots)) skillRoots = ctx.skillRoots.map(String);
    else { try { skillRoots = require('../common/skill-roots').resolverRoots({ cwdRepo: root, env: process.env }).map((r) => r.dir); } catch (_) { skillRoots = []; } if (!skillRoots.length) skillRoots = [path.join(root, 'skills')]; }
    collect(root, sid, msg, skillRoots);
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
  _internals: { outputOf, sidOf, hasSkillFile, collect, SKIP_IDS },
};
