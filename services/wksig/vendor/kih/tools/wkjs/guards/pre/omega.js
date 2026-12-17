'use strict';
// omega.js -- JS proto of Test-WkOmegaSourceEditBlock (PreToolUse omega guard, spec: handover/port-specs/port-spec-omega.md).
// Target path for ROOT: tools/wkjs/guards/pre/omega.js (ROOT copies this proto there and wires the registry row).
// Scope: this guard only. The NATIVE-AGENT 7MB gate (spec section 7, wkharness.ps1:802-806) is a SEPARATE guard, not ported here.
// Decision order, first match wins, every error path ALLOWS (spec D5/A11):
//   seam: subagent caller -> allow (wkharness.ps1:797); no write targets -> allow (wkharness.ps1:797)
//   per target:
//     P0   blank target -> allow                                   (module:56)
//     P0b  '?:UNRESOLVED' sentinel -> allow                        (module:63)
//     P1   native-write / CLI-write check: NOT PORTED. The seam hard-codes IsSourceEdit=$true, so the ps1 never reaches it (spec T3).
//     P2   transcript size < threshold (includes -1 = unresolved) -> allow   (module:80-82)
//     C0   canonical harness path -> allow                         (module:104)
//     C1   proto-newer: a <stem>-wired-proto<ext> or <leaf> in an ancestor .tmp (depth 3), newer than the target -> allow (module:114-137)
//     C2   path ends .md, or matches .tmp/*.txt|json|log -> allow  (module:142-144)
//     C2b  system temp prefix -> allow                             (module:150-152)
//     C3   target does not exist: under .tmp -> allow, else DENY reason A (module:157-164)
//     C4   existing target -> DENY reason B (module:170-197)
//
// Injected ctx fields. Each one stands for a spec UNKNOWN that this proto does not port; ROOT supplies them from the live path:
//   ctx.isSubagent           agent_id present (wkharness.ps1:623).
//   ctx.filePath             single target (wkharness.ps1:565). Used when ctx.writeTargets is absent.
//   ctx.writeTargets         U1/U2: Get-WkWriteTargets output (Bash/PowerShell target resolution, wkharness-write-target.ps1:395-421).
//                            Array of paths; may hold the '?:UNRESOLVED' sentinel.
//   ctx.transcriptSizeBytes  $script:_wkPerfSz (wkharness.ps1:553). Missing or non-numeric -> -1 -> allow.
//   ctx.omegaThresholdBytes  optional. Default 5242880 (module:38).
//   ctx.lockMatch            U3: stands in for Get-WkClaudeMdMatchedSkills (wkharness-common-skilllock.ps1:39-89), NOT ported.
//                            fn(target, repoRoot) -> array of matched skill ids. Absent -> no lock.
//   ctx.repoRoot             U5: repo root that the ps1 derives from $PSScriptRoot. Passed only to ctx.lockMatch.
// toolName is not read: the seam always passes IsSourceEdit=$true, so the tool name does not change the verdict (spec T3).
// order: the spec states none; ROOT assigns the registry order.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../contract');

const MB = 1048576; // PowerShell 1MB
const DEFAULT_THRESHOLD = 5242880; // module:38, 5 MiB
// C0 module:104 -- literal segment "wkappbot-kih/tools/" required (spec section 1, C0 note)
const HARNESS_RE = /(^|\/)(wkappbot-kih\/tools\/(wkharness[^/]*|wkjs)(\/|$)|\.githooks([-.][\w.-]*)?(\/|$))/i;
const MD_RE = /\.md$/i; // C2 module:142
const TMP_SCRATCH_RE = /(^|\/)\.tmp\/.*\.(?:txt|json|log)$/i; // C2 module:142
const IN_TMP_RE = /(^|\/)\.tmp\//i; // C3 module:160

function norm(p) {
  wkLap('omega: norm');
  return String(p).replace(/\\/g, '/');
}

// C2b module:150-152: '/tmp/', '/var/tmp/' and the temp dir (GetTempPath analogue) with backslashes turned to slashes.
function sysTempPrefixes() {
  wkLap('omega: sysTempPrefixes');
  const t = os.tmpdir().replace(/\\/g, '/');
  return ['/tmp/', '/var/tmp/', t.endsWith('/') ? t : t + '/'];
}

function isSysTemp(target) {
  wkLap('omega: isSysTemp');
  const low = String(target).toLowerCase();
  return sysTempPrefixes().some((p) => low.startsWith(p.toLowerCase()));
}

// Test-Path + LastWriteTimeUtc analogue. null = does not exist.
function mtimeOf(p) {
  wkLap('omega: mtimeOf');
  try {
    return fs.statSync(p).mtimeMs;
  } catch (_) {
    return null;
  }
}

// Every ancestor of the target, each with its .tmp child (module:127), up to the filesystem root.
function ancestorTmpDirs(target) {
  wkLap('omega: ancestorTmpDirs');
  const out = [];
  let dir = path.dirname(path.resolve(String(target)));
  for (;;) {
    out.push(path.join(dir, '.tmp'));
    const parent = path.dirname(dir);
    if (!parent || parent === dir) break;
    dir = parent;
  }
  return out;
}

// Get-ChildItem -Recurse -Depth 3 -File -Filter <name>: mtimes of every exact-name match.
function collectNamed(dir, names, depth, out) {
  wkLap('omega: collectNamed');
  let ents;
  try {
    ents = fs.readdirSync(dir, { withFileTypes: true });
  } catch (_) {
    return out;
  }
  for (const e of ents) {
    const full = path.join(dir, e.name);
    if (e.isFile() && names.has(e.name)) {
      const m = mtimeOf(full);
      if (m !== null) out.push(m);
    } else if (e.isDirectory() && depth < 3) {
      collectNamed(full, names, depth + 1, out);
    }
  }
  return out;
}

// C1 module:114-137. A missing target has time -Infinity, so any matching proto passes.
// D9 (kept): the proto's content is never read; a name match alone counts.
function protoNewer(target) {
  wkLap('omega: protoNewer');
  const leaf = path.basename(String(target));
  const pp = path.parse(leaf);
  const names = new Set([pp.name + '-wired-proto' + pp.ext, leaf]);
  const tm = mtimeOf(target);
  const targetTime = tm === null ? -Infinity : tm;
  for (const tmp of ancestorTmpDirs(target)) {
    const found = collectNamed(tmp, names, 0, []);
    if (found.some((m) => m > targetTime)) return true;
  }
  return false;
}

// C4 lock clause. Computed, then never read: D2 (kept as in the live ps1, module:190 `if ($false)`).
// Any exception -> unlocked (fail open, module:186-188).
function lockSkillCount(target, ctx) {
  wkLap('omega: lockSkillCount');
  try {
    if (typeof ctx.lockMatch !== 'function') return 0; // U3 not ported: no lock
    const ids = ctx.lockMatch(target, ctx.repoRoot);
    return Array.isArray(ids) ? ids.length : 0;
  } catch (_) {
    return 0;
  }
}

// [math]::Round(x, 1) under MidpointRounding.ToEven (D7). Exact .x5 ties go to the even tenth.
function roundHalfEven1(x) {
  wkLap('omega: roundHalfEven1');
  const m = x * 10;
  const f = Math.floor(m);
  let r;
  if (Math.abs(m - f - 0.5) < 1e-9) r = f % 2 === 0 ? f : f + 1;
  else r = Math.round(m);
  return r / 10;
}

// Interpolated as a plain PowerShell double (6.0 prints "6"), so String() and not toFixed().
function mbText(bytes) {
  wkLap('omega: mbText');
  return String(roundHalfEven1(Number(bytes) / MB));
}

// Reason A, module:162 (NEW FILE). Verbatim text, placeholders filled.
function reasonNew(ctx, target, threshold) {
  wkLap('omega: reasonNew');
  return 'Session transcript (' + mbText(ctx.transcriptSizeBytes) + ' MB) has reached omega tier (' + mbText(threshold) +
    ' MB threshold). Creating a NEW file outside .tmp is delegated at this scale, because creation is the same harm as an edit and is gated the same way. Dispatch via Agent.cmd --model haiku for file creation. Target file: ' + target;
}

// Reason B, module:195 (LOCKED SOURCE). Verbatim text, placeholders filled.
function reasonLocked(ctx, target, threshold) {
  wkLap('omega: reasonLocked');
  return 'Session transcript (' + mbText(ctx.transcriptSizeBytes) + ' MB) has reached omega tier (' + mbText(threshold) +
    ' MB threshold), and this file carries a study lock. Locked source changes are delegated to parallel sector agents at this scale. Delegate via Agent.cmd --model haiku --file <brief>. Target file: ' + target;
}

// One target through the decision order. Returns the block text, or null to allow.
function decideTarget(ctx, target, threshold) {
  wkLap('omega: decideTarget');
  // P0 / P0b
  if (target === undefined || target === null || String(target).trim() === '') return null;
  if (target === '?:UNRESOLVED') return null;
  // P2 (size -1 = unresolved transcript, always below threshold)
  const size = Number.isFinite(Number(ctx.transcriptSizeBytes)) ? Number(ctx.transcriptSizeBytes) : -1;
  if (size < threshold) return null;
  // C0 canonical harness
  if (HARNESS_RE.test(norm(target))) return null;
  // C1 proto-newer
  if (protoNewer(target)) return null;
  // C2 scratch
  if (MD_RE.test(String(target)) || TMP_SCRATCH_RE.test(norm(target))) return null;
  // C2b system temp
  if (isSysTemp(target)) return null;
  // C3 new file
  if (mtimeOf(target) === null) {
    if (IN_TMP_RE.test(norm(target))) return null;
    return reasonNew(ctx, target, threshold);
  }
  // C4 existing file: D2 -- the lock result is computed and discarded, the block is unconditional (module:194)
  lockSkillCount(target, ctx);
  return reasonLocked(ctx, target, threshold);
}

function check(ctx) {
  wkLap('omega: check');
  try {
    if (ctx.isSubagent) return { verdict: 'allow' }; // seam wkharness.ps1:797
    const targets = Array.isArray(ctx.writeTargets) ? ctx.writeTargets : [ctx.filePath];
    if (targets.length === 0) return { verdict: 'allow' };
    const threshold = ctx.omegaThresholdBytes == null ? DEFAULT_THRESHOLD : Number(ctx.omegaThresholdBytes);
    for (const t of targets) {
      const text = decideTarget(ctx, t, threshold);
      if (text) return { verdict: 'deny', text };
    }
    return { verdict: 'allow' };
  } catch (e) {
    return { verdict: 'allow' }; // D5 / A11: any throw allows
  }
}

module.exports = {
  name: 'omega',
  event: 'pre',
  tag: 'omega',
  order: null,
  check,
};
