'use strict';
// wkappbot skill read skill-store-one-home-per-skill-spec  # Usage: a skill cached from a remote-only repo is never a write target
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the cache logic lives in skill-remote/remote-cache.js
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: skill-remote/remote-cache.selftest.js, the read-only refusal case
// tools/wkjs/guards/pre/skill-remote-readonly.js -- owner order 2026-11-13: a skill in a repo the session can reach but has NOT cloned is cached
// read-only (tools/wkjs/skill-remote/remote-cache.js). `wkappbot skill edit ID ...` on such an id refuses with "read-only: no push permission on
// O/R" when the push probe was false, and with a "remote-only: ... clone O/R to edit it" line when it was true (the cache is no git repo, so an
// edit there would be lost at the next sync). A local home always wins, exactly like the CLI resolver (cwd repo, sibling checkouts, SDK root).
// Only `skill edit` is judged; read and search stay open. Fail open on every error. WK_SKILL_REMOTE_GUARD=0 turns it off.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');
const rc = require('../../skill-remote/remote-cache.js');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const EDIT_RE = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?)\s+skill\s+edit\s+([A-Za-z0-9._-]+)\b/i;

function localSkillDirs(ctx, home) {
  wkLap('skill-remote-readonly: localSkillDirs');
  const out = [];
  const add = (d) => { try { if (d && fs.statSync(d).isDirectory() && !out.includes(d)) out.push(d); } catch (_) { /* absent */ } };
  const env = process.env;
  const roots = [ctx.cwd, ctx.repoRoot].filter(Boolean);
  for (const r of roots) { add(path.join(r, 'skills')); }
  for (const r of roots) {
    try {
      const parent = path.dirname(r);
      for (const n of fs.readdirSync(parent)) add(path.join(parent, n, 'skills'));
    } catch (_) { /* no parent listing */ }
  }
  if (env.WKAPPBOT_SDK_ROOT) add(path.join(env.WKAPPBOT_SDK_ROOT, 'skills'));
  for (const f of String(env.WKAPPBOT_SKILL_REPOS || '').split(/[;,:]/)) {
    const p = f.trim();
    if (!p || p.startsWith(home)) continue;
    add(path.basename(p) === 'skills' ? p : path.join(p, 'skills'));
  }
  return out;
}

module.exports = {
  name: 'skill-remote-readonly',
  event: 'pre',
  tag: 'skill-remote-readonly',
  order: 11,
  check(ctx) {
    wkLap('skill-remote-readonly: check');
    try {
      if (process.env.WK_SKILL_REMOTE_GUARD === '0') return { verdict: 'allow' };
      if (!SHELL_TOOLS.includes(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const m = EDIT_RE.exec(String((ctx.toolInput || {}).command || ''));
      if (!m) return { verdict: 'allow' };
      const home = rc.cacheHome();
      const text = rc.editVerdict(m[1], { home, localSkillDirs: localSkillDirs(ctx, home) });
      return text ? { verdict: 'deny', text: '[skill-remote] ' + text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  // OWNER DESIGN 2026-11-13 ("a like on a read-only skill only moves its line in the md, this is harness work anyway"): a --like on a READ-ONLY
  // cached skill never writes the skill file (the refusal above stops it); the harness records the like in the repo md's Liked reflexes list
  // instead -- CLAUDE.md, SPOKESMAN.md on a spokesman seat -- where an existing line moves up and a new one is added. onDeny runs only after a
  // counted refusal of THIS guard, so a shadow row and every other guard's refusal touch nothing. The note is printed after the refusal text.
  onDeny(ctx, denial) {
    wkLap('skill-remote-readonly: onDeny');
    try {
      if (!denial || denial.guard !== 'skill-remote-readonly') return '';
      const cmd = String(((ctx || {}).toolInput || {}).command || '');
      if (!/--like\b/.test(cmd)) return '';
      const lt = require('../../post/like-trace.js');
      const opts = {};
      try {
        const sl = require('../stop/stop-lint.js');
        if (sl && typeof sl.isSpokesmanSeat === 'function' && sl.isSpokesmanSeat((ctx.input || {}).transcript_path, ctx.sid, '')) opts.mdName = 'SPOKESMAN.md';
      } catch (_) { /* no spokesman probe: the repo CLAUDE.md is the default */ }
      const note = lt.engraveLike(cmd, ctx.cwd || ctx.repoRoot, 'claude', opts);
      return note ? note + ' (the skill file was not touched)' : '';
    } catch (_) {
      return '';
    }
  },
  localSkillDirs,
};
