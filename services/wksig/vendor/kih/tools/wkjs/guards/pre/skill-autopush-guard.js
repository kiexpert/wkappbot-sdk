'use strict';
// wkappbot skill read skill-contribute-edit  # Usage: a skill edit auto-commits and auto-pushes the one file to the branch upstream
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the CLI's own push code is outside this repo
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: skill-autopush-guard.selftest.js, a real git repo with a real upstream
// tools/wkjs/guards/pre/skill-autopush-guard.js -- spokesman order 2026-11-13, defect (a): a skill edit auto-push from a session went straight to
// main (SDK main 54d187e, f5c2b27, 9c3eced; kih main 5db8e94 on ROOT 8's own seat) instead of the session's own branch, because the branch had been
// created from origin/main and inherited it as its upstream. The push code lives in the compiled CLI, so the harness acts one step BEFORE it: when a
// `wkappbot skill edit|add|contribute` is about to run on a branch whose upstream is main or master, the upstream is unset, and the CLI then prints
// "[SKILL:AUTO-PUSH] skipped: no upstream branch" and keeps the commit local (measured on this seat). The call itself is allowed; a one-line note says
// what was done and the road that works. A branch with any other upstream, a branch with none, and a non-skill command are never touched.
// WK_SKILL_AUTOPUSH_GUARD=0 turns it off. Fail-open on every error.
const { execFileSync } = require('child_process');
const { wkLap } = require('../../contract');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const WRITE_RE = /^\s*(?:[\w./\\-]*[\\/])?wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+(?:edit|add|contribute)\b/i;
const PROTECTED_RE = /(?:^|\/)(?:main|master)$/;

function git(cwd, args) {
  wkLap('skill-autopush-guard: git');
  return execFileSync('git', ['-C', cwd].concat(args), { encoding: 'utf8', timeout: 5000, stdio: ['ignore', 'pipe', 'ignore'] }).trim();
}

// Returns { branch, upstream } when the branch's upstream is main or master, else null.
function protectedUpstream(cwd) {
  wkLap('skill-autopush-guard: protectedUpstream');
  try {
    const branch = git(cwd, ['symbolic-ref', '--short', 'HEAD']);
    const upstream = git(cwd, ['rev-parse', '--abbrev-ref', '--symbolic-full-name', branch + '@{upstream}']);
    return PROTECTED_RE.test(upstream) ? { branch, upstream } : null;
  } catch (_) {
    return null;   // detached HEAD, no upstream, not a repo: nothing to protect
  }
}

module.exports = {
  name: 'skill-autopush-guard',
  event: 'pre',
  tag: 'skill-autopush-guard',
  order: 12,
  check(ctx) {
    wkLap('skill-autopush-guard: check');
    try {
      if (process.env.WK_SKILL_AUTOPUSH_GUARD === '0') return { verdict: 'allow' };
      if (!SHELL_TOOLS.includes(String((ctx || {}).toolName || ''))) return { verdict: 'allow' };
      const cmd = String(((ctx || {}).toolInput || {}).command || '');
      if (!WRITE_RE.test(cmd)) return { verdict: 'allow' };
      const cwd = ctx.cwd || ctx.repoRoot;
      if (!cwd) return { verdict: 'allow' };
      const p = protectedUpstream(cwd);
      if (!p) return { verdict: 'allow' };
      git(cwd, ['branch', '--unset-upstream', p.branch]);
      return { verdict: 'context', text: '[skill-autopush-guard] branch ' + p.branch + ' tracked ' + p.upstream + ', so its skill auto-push would land on main; upstream unset, the commit stays local. Push it with: git push origin ' + p.branch };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  protectedUpstream,
};
