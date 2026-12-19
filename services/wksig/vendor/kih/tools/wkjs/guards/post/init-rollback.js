'use strict';
// PROTO (not wired) - JS twin of the post-hook ROLLBACK pair in the claude post hook.
// Matched ps1 lines (tools/wkharness-claude-post.ps1):
//   line 10:     $_postinitPath = ... 'wkharness-common-postinitrollback.ps1'   (dot-sourced on line 11)
//   lines 39-40: INIT ROLLBACK GUARD comment -- a failed module load is found by PRESENCE (Get-Command), not by a trap
//   line 43:     $_initGuardPath = ... 'wkharness-common-initguard' 'Invoke-WkInitRollbackGuard.ps1'
//   lines 45-50: if Invoke-WkInitRollbackGuard exists: no Write-WkPostHookErrorRecord -> -Reason 'wkharness-common-posthookerrorrecord';
//                else no Get-WkPostHookCommandText -> -Reason 'wkharness-common-postinitrollback'
//   lines 53-61: trap { ... Invoke-WkPostHookSelfProtect -CommandText (Get-WkPostHookCommandText -InputObject $j)
//                        -WorkingDirectory $cwdForLog -Reason 'posthook initialization error' ... exit 0 }
// Functions mirrored: tools/wkharness-common-initguard/Invoke-WkInitRollbackGuard.ps1 (initRollback),
// tools/wkharness-common-postinitrollback.ps1 (tier1 = Invoke-WkPostInitRollback, tier2 = Invoke-WkPostHarnessSourceRollback,
// selfProtect = Invoke-WkPostHookSelfProtect).
//
// WHAT IT WRITES: only `git checkout HEAD -- FILE` on tracked, modified files. The init guard copies each file first to
// <file dir>/.bak/<leaf>.bak-<yyyyMMdd-HHmmss.fff>.txt and skips the revert when that copy fails. Tier 1 and tier 2 do NOT copy
// first (the ps1 has no backup step there). Kept as in the ps1, not fixed, and reported. Never git reset, never a file outside
// git's tracked set, never an untracked file.
// WHAT READS IT: the next dot-source of the restored harness module (the state the rollback exists to repair), and
// wkareyouready.cmd, which the ps1 tier 1 and tier 2 run after a revert. That re-check is NOT ported (it needs cmd.exe); check()
// returns readyCheck: true so the hub can run it.
//
// CONTRACT: check(ctx) -> { verdict: 'allow', text }. ctx.initFailure (a reason string) is set by the hub when a sibling module
// failed to load; ctx.hookError (an error string) is set when the post hook caught an error. Neither set = no-op. Fail-open.
// Differences from the ps1 (listed, not hidden):
//   D1 the init guard counts a file as reverted only when git checkout exits 0; the ps1 counts it whatever the exit code.
//   D2 a JS hub cannot run a dot-source failure as a PowerShell non-terminating error, so the init trigger is ctx.initFailure, not Get-Command.
//   D3 the ps1 backup timestamp uses local time with Get-Date; this uses the local Date fields. Same format.
// Not ported: the wkareyouready.cmd re-check (see WHAT READS IT).

const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark: this proto sits outside tools/wkjs until ROOT wires it */ }

const TAG = 'init-rollback';
const INIT_FILTER_RE = /^(tools\/wkharness|\.githooks\/)/i; // ps1 init guard: $f -match '^(tools/wkharness|\.githooks/)' (-match is case-insensitive)
const TIER2_RE = /^(tools\/wkharness[\w.-]*\.ps1|\.githooks\/.+)$/i; // ps1 tier 2 pattern, (?i)
const TOKEN_RE = /(?:"([^"]+)"|'([^']+)'|([^\s"'`]+))/g; // ps1 tier 1 token regex, quote doubling undone
const EXT_RE = /\.(ps1|psm1|cs|json|py|sh|bash|cmd|ts|tsx|js|jsx|go|rs|java|rb|php)$/i; // ps1 tier 1 extension list

// Runs git against one repo folder. Returns { code, out }; never throws.
function git(root, args) {
  wkLap('init-rollback: git');
  try {
    const out = execFileSync('git', ['-C', root].concat(args), { encoding: 'utf8', timeout: 10000, stdio: ['ignore', 'pipe', 'ignore'] });
    return { code: 0, out: String(out) };
  } catch (e) {
    return { code: typeof e.status === 'number' ? e.status : 1, out: e.stdout ? String(e.stdout) : '' };
  }
}

// Repo top level for a folder, forward slashes, real path. '' when the folder is not in a repo.
function repoRootOf(cwd) {
  wkLap('init-rollback: repoRootOf');
  const r = git(cwd, ['rev-parse', '--show-toplevel']);
  if (r.code !== 0 || !r.out.trim()) return '';
  let real = r.out.trim();
  try { real = fs.realpathSync.native(real); } catch (_) { /* keep git's answer */ } // native: expands Windows 8.3 short names the same way git does
  return real.replace(/\\/g, '/').replace(/\/+$/, '');
}

function pad(n, w) {
  wkLap('init-rollback: pad');
  return String(n).padStart(w === undefined ? 2 : w, '0');
}

// yyyyMMdd-HHmmss.fff in local time, the ps1 backup stamp.
function stampOf(ms) {
  wkLap('init-rollback: stampOf');
  const d = new Date(ms);
  return d.getFullYear() + pad(d.getMonth() + 1) + pad(d.getDate()) + '-' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds()) + '.' + pad(d.getMilliseconds(), 3);
}

// Invoke-WkInitRollbackGuard. Every MODIFIED tracked file under tools/wkharness* or .githooks/: copy to .bak, then checkout HEAD.
function initRollback(cwd, reason, nowMs) {
  wkLap('init-rollback: initRollback');
  const res = { Detected: true, Reverted: [], BackedUp: [], Note: '', Log: [] };
  try {
    const root = repoRootOf(cwd);
    if (!root) { res.Note = 'no git root'; return res; }
    res.Log.push('[init-guard] module load failed: ' + reason);
    const modified = git(root, ['diff', '--name-only', '--diff-filter=M']).out.split('\n').filter(Boolean);
    for (const f of modified) {
      if (!INIT_FILTER_RE.test(f)) continue;
      const full = path.join(root, f);
      const bakDir = path.join(path.dirname(full), '.bak');
      const dest = path.join(bakDir, path.basename(full) + '.bak-' + stampOf(nowMs === undefined ? Date.now() : nowMs) + '.txt');
      try {
        fs.mkdirSync(bakDir, { recursive: true });
        fs.copyFileSync(full, dest);
        res.BackedUp.push(dest);
        res.Log.push('[init-guard] backed up: ' + f + ' -> ' + dest);
      } catch (_) {
        res.Log.push('[init-guard] backup FAILED, NOT reverting: ' + f);
        continue;
      }
      const co = git(root, ['checkout', 'HEAD', '--', f]);
      if (co.code !== 0) { res.Log.push('[init-guard] checkout failed for: ' + f); continue; }
      res.Log.push('[init-guard] reverted: ' + f);
      res.Reverted.push(f);
    }
    if (res.Reverted.length === 0) {
      res.Log.push('[init-guard] nothing uncommitted to revert -- the damage is committed or outside the harness');
      res.Note = 'nothing to revert';
    }
  } catch (_) {
    res.Note = 'guard error';
  }
  return res;
}

// TIER 1 (Invoke-WkPostInitRollback): path-shaped tokens of the failing command that resolve inside the repo and are tracked.
function tier1(commandText, cwd, reason) {
  wkLap('init-rollback: tier1');
  const out = { Reverted: [], Log: [] };
  if (!commandText || !String(commandText).trim()) return out;
  try {
    const root = repoRootOf(cwd);
    if (!root) return out;
    const rels = [];
    const re = new RegExp(TOKEN_RE.source, 'g');
    let m;
    while ((m = re.exec(String(commandText))) !== null) {
      const cand = m[1] !== undefined ? m[1] : (m[2] !== undefined ? m[2] : m[3]);
      if (!cand || !EXT_RE.test(cand)) continue;
      const full = path.isAbsolute(cand) ? cand : path.join(cwd, cand);
      let st = null;
      try { st = fs.statSync(full); } catch (_) { st = null; }
      if (!st || !st.isFile()) continue;
      const resolved = fs.realpathSync.native(full);
      const rel = path.relative(root, resolved).split(path.sep).join('/');
      if (!rel || rel.startsWith('..') || path.isAbsolute(rel)) continue;
      if (git(root, ['ls-files', '--error-unmatch', '--', rel]).code !== 0) continue;
      if (!rels.includes(rel)) rels.push(rel);
    }
    for (const rel of rels) {
      if (git(root, ['checkout', 'HEAD', '--', rel]).code !== 0) continue;
      out.Log.push('[harness:postinit-rollback] restored ' + rel + ' (' + reason + ')');
      out.Reverted.push(rel);
    }
  } catch (_) { /* the ps1 swallows here too */ }
  return out;
}

// TIER 2 (Invoke-WkPostHarnessSourceRollback): every modified tracked harness source file, by path pattern only.
function tier2(cwd, reason) {
  wkLap('init-rollback: tier2');
  const out = { Reverted: [], Log: [] };
  try {
    const root = repoRootOf(cwd);
    if (!root) return out;
    const dirty = git(root, ['diff', '--name-only']).out.split('\n').map((s) => s.trim()).filter(Boolean);
    for (const rel of dirty) {
      if (!TIER2_RE.test(rel)) continue;
      if (git(root, ['cat-file', '-e', 'HEAD:' + rel]).code !== 0) {
        out.Log.push('[harness:postinit-rollback TIER2] SKIPPED harness source ' + rel + ' (not yet committed to HEAD, ' + reason + ')');
        continue;
      }
      if (git(root, ['checkout', 'HEAD', '--', rel]).code !== 0) continue;
      out.Log.push('[harness:postinit-rollback TIER2] restored harness source ' + rel + ' (' + reason + ', command-text analysis failed)');
      out.Reverted.push(rel);
    }
  } catch (_) { /* swallowed, as in the ps1 */ }
  return out;
}

// Invoke-WkPostHookSelfProtect: tier 1 first; tier 2 only when tier 1 reverted nothing.
function selfProtect(commandText, cwd, reason) {
  wkLap('init-rollback: selfProtect');
  const t1 = tier1(commandText, cwd, reason);
  if (t1.Reverted.length > 0) return t1;
  return tier2(cwd, reason + ', TIER2 fallback');
}

// Twin of Get-WkPostHookCommandText (tools/wkharness-common-postinitrollback.ps1): the first non-blank of tool_input.command,
// input.command, command, tool_input.CommandLine on the raw hook input (keys case-insensitive, an array joins with spaces).
// A unit-test ctx with no raw input object falls back to ctx.toolInput.command.
function commandOf(ctx) {
  wkLap('init-rollback: commandOf');
  const j = ctx && ctx.input && typeof ctx.input === 'object' ? ctx.input : null;
  if (j) {
    let ps = null;
    try { ps = require('./ps-input.js'); } catch (_) { ps = null; }
    if (ps) {
      const ti = ps.prop(j, 'tool_input');
      const inp = ps.prop(j, 'input');
      for (const v of [ps.prop(ti, 'command'), ps.prop(inp, 'command'), ps.prop(j, 'command'), ps.prop(ti, 'CommandLine')]) {
        if (ps.psTruthy(v) && ps.psString(v).trim()) return ps.psString(v);
      }
      return '';
    }
  }
  const ti = ctx && ctx.toolInput;
  return ti && typeof ti.command === 'string' ? ti.command : '';
}

function check(ctx) {
  wkLap('init-rollback: check');
  try {
    if (!ctx) return { verdict: 'allow', text: '' };
    const cwd = String(ctx.cwd || ctx.repoRoot || process.cwd());
    const log = [];
    let reverted = 0;
    if (ctx.initFailure) {
      const r = initRollback(cwd, String(ctx.initFailure));
      for (const l of r.Log) log.push(l);
      reverted += r.Reverted.length;
    }
    if (ctx.hookError) {
      const r = selfProtect(commandOf(ctx), cwd, 'posthook initialization error');
      for (const l of r.Log) log.push(l);
      reverted += r.Reverted.length;
    }
    return { verdict: 'allow', text: log.join('\n'), readyCheck: reverted > 0 };
  } catch (_) {
    return { verdict: 'allow', text: '' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { git, repoRootOf, stampOf, initRollback, tier1, tier2, selfProtect, commandOf },
};
