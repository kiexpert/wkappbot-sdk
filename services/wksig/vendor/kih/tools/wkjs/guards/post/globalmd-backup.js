'use strict';
// .tmp/post-ports/globalmd-backup.js -- PROTO (not wired). JS twin of the PostToolUse global-md auto-backup in
// tools/wkharness-claude-post.ps1 lines 791-800 (host call at 797), with the logic of
// tools/wkharness-post-globalmd-backup/Invoke-WkGlobalMdAutobackup.ps1 lines 6-50.
// Event: post. The module is pure: every read and every write goes through ctx. It contains no filesystem
// import, no process spawn and no direct write. ctx.writeAtomic(path, bytes) MUST do the temp-file-then-move
// itself (ps1 lines 46-48: write "<snapshot>.tmp.<pid>", then move over the snapshot).
// Gate mirrored from the ps1 host line 791: skipped when env wkharness_SELFTEST is '1'.
// Fail-open: a throw inside the backup drops only that backup; check() never throws.
// Result: {context: [], actions: [], backups: [{snapshot, bytes}]}. The write is already done through ctx.writeAtomic, so the
//   record is NOT an action: post-runner hands every action to post-actions.run(), which refused the old {snapshot, bytes}
//   action as an unknown kind (audit 1214).
// Input reader (audit 1214): the edited path is Get-wkharnessInputValue -Name file_path in full: the input object is
//   tool_input, else input, else arguments; then the top-level payload; then the aliases AbsolutePath, TargetFile, path,
//   absolute_path, file_path, each tried in the input object and then at the top level; keys match case-insensitively;
//   [string] of an array joins with spaces.
// Home join (audit 1214): Join-Path $env:USERPROFILE '.claude/CLAUDE.md' adds no second separator after a home that ends in one,
//   so trailing separators of ctx.home are dropped before the join.
// KNOWN DIFFERENCE (ps1 defect, kept): the ps1 reads only $env:USERPROFILE. Off Windows it is unset, Join-Path throws and the
//   host try/catch swallows it, so the ps1 never backs up there; this twin uses ctx.home (the runner gives USERPROFILE, else
//   HOME), which is the intended behaviour.
// KNOWN DIFFERENCE (exotic): -ieq compares with the culture's case rules; this twin lower-cases (same for ASCII paths).
// order: placeholder 89. ROOT sets the real slot against the post-hook order table before wiring.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const TAG = 'globalmd-backup';

// ps1 lines 17-19: the three watched sources under the user's home, and the snapshot each one maps to.
const GLOBAL_MAP = [
  { rel: '/.claude/CLAUDE.md', snapshot: 'global-CLAUDE.md' },
  { rel: '/.codex/AGENTS.md', snapshot: 'global-AGENTS.md' },
  { rel: '/.gemini/GEMINI.md', snapshot: 'global-GEMINI.md' },
];

// Input-value fallback order of Get-wkharnessInputValue -Name file_path (tools/wkharness-common-utils.ps1 lines 104-131):
// input object file_path, then top-level file_path, then each alternate name in the input object and then at the top level.
const INPUT_ALT_NAMES = ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path'];

// ps1 lines 22 and 25: '/' becomes '\', trailing backslashes are trimmed, and the comparison is case-insensitive (-ieq).
function normPath(p) {
  wkLap('globalmd-backup: normPath');
  return String(p).replace(/\//g, '\\').replace(/\\+$/, '').toLowerCase();
}

// PowerShell [string] cast of a ConvertFrom-Json value: an array joins its elements with a space.
function psString(v) {
  wkLap('globalmd-backup: psString');
  if (v === null || v === undefined) return '';
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (Array.isArray(v)) return v.map((x) => (Array.isArray(x) ? 'System.Object[]' : psString(x))).join(' ');
  if (typeof v === 'object') {
    const keys = Object.keys(v);
    return keys.length ? '@{' + keys.map((k) => k + '=' + psString(v[k])).join('; ') + '}' : '';
  }
  return String(v);
}

function nonEmpty(v) {
  wkLap('globalmd-backup: nonEmpty');
  return v !== null && v !== undefined && psString(v) !== '';
}

// PSObject.Properties[name]: the key is matched case-insensitively (an exact key wins).
function ciKey(source, key) {
  wkLap('globalmd-backup: ciKey');
  if (!source || typeof source !== 'object' || Array.isArray(source)) return undefined;
  if (Object.prototype.hasOwnProperty.call(source, key)) return key;
  const low = String(key).toLowerCase();
  return Object.keys(source).find((k) => k.toLowerCase() === low);
}

// PowerShell truthiness of the input object candidates (an array is false when empty, else its one element's truthiness).
function psTruthy(v) {
  wkLap('globalmd-backup: psTruthy');
  if (Array.isArray(v)) return v.length === 0 ? false : (v.length === 1 ? psTruthy(v[0]) : true);
  return Boolean(v);
}

// Get-wkharnessInputObject: tool_input, else input, else arguments, else null.
function inputObjectOf(payload) {
  wkLap('globalmd-backup: inputObjectOf');
  for (const name of ['tool_input', 'input', 'arguments']) {
    const k = ciKey(payload, name);
    if (k !== undefined && psTruthy(payload[k])) return payload[k];
  }
  return null;
}

// One non-empty property value of one source, or undefined.
function valueOf(source, name) {
  wkLap('globalmd-backup: valueOf');
  const k = ciKey(source, name);
  return k !== undefined && nonEmpty(source[k]) ? source[k] : undefined;
}

// The edited path the host passes as -EditedPath (host line 796): [string](Get-wkharnessInputValue -Name file_path).
function editedPathOf(payload) {
  wkLap('globalmd-backup: editedPathOf');
  if (!payload || typeof payload !== 'object') return '';
  const input = inputObjectOf(payload);
  const order = [[input, 'file_path'], [payload, 'file_path']];
  for (const name of INPUT_ALT_NAMES) order.push([input, name], [payload, name]);
  for (const [src, name] of order) {
    const v = valueOf(src, name);
    if (v !== undefined) return psString(v);
  }
  return '';
}

// ps1 lines 16-30: the snapshot name for an edited path, or null when the path is not one of the three globals.
function snapshotFor(editedPath, home) {
  wkLap('globalmd-backup: snapshotFor');
  if (!editedPath || !home) return null;
  const want = normPath(editedPath);
  const base = String(home).replace(/[\\/]+$/, '');   // Join-Path adds no second separator after a trailing one
  for (const m of GLOBAL_MAP) {
    if (normPath(base + m.rel) === want) return m.snapshot;
  }
  return null;
}

// ps1 line 32: Join-Path $RepoRoot $snapshotName. The separator follows the repo root's style.
function snapshotPathFor(repoRoot, name) {
  wkLap('globalmd-backup: snapshotPathFor');
  const root = String(repoRoot).replace(/[\\/]+$/, '');
  const sep = (root.indexOf('\\') >= 0 && root.indexOf('/') < 0) ? '\\' : '/';
  return root + sep + name;
}

// ps1 lines 37-43: equal length and equal bytes means nothing to do.
function sameBytes(a, b) {
  wkLap('globalmd-backup: sameBytes');
  if (a.length !== b.length) return false;
  return Buffer.compare(a, b) === 0;
}

// One backup. Returns {snapshot, bytes} for a write performed through ctx.writeAtomic, else null.
function backupOne(payload, ctx) {
  wkLap('globalmd-backup: backupOne');
  if (!ctx.repoRoot) return null;
  const fp = editedPathOf(payload);
  if (!fp) return null;
  const snapshot = snapshotFor(fp, ctx.home);
  if (!snapshot) return null;
  const src = ctx.readBytes(fp);
  if (!src) return null;                       // ps1 line 14 (Test-Path leaf) and a missing source
  const dstPath = snapshotPathFor(ctx.repoRoot, snapshot);
  const dst = ctx.readBytes(dstPath);          // null when the snapshot does not exist yet (ps1 line 35)
  if (dst && sameBytes(src, dst)) return null; // ps1 line 43: write only when bytes differ
  ctx.writeAtomic(dstPath, src);               // a throw here propagates to check(), which drops this backup
  return { snapshot: snapshot, bytes: src.length };
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 89,
  check(payload, ctx) {
    wkLap('globalmd-backup: check');
    const out = { context: [], actions: [], backups: [] };
    const c = ctx || {};
    const env = c.env || {};
    if (env.wkharness_SELFTEST === '1') return out;
    if (!payload) return out;
    try {
      const r = backupOne(payload, c);
      if (r) out.backups.push(r);   // a report, not an action: the write already happened through ctx.writeAtomic
    } catch (_) { /* fail-open: a failed backup is silent, as the ps1 try/catch at host line 798 */ }
    return out;
  },
  _internals: { normPath, psString, nonEmpty, ciKey, psTruthy, inputObjectOf, valueOf, editedPathOf, snapshotFor, snapshotPathFor,
    sameBytes, backupOne, GLOBAL_MAP },
};
