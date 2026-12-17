'use strict';
// wkappbot skill read harness-stop-guard  # Usage: the named-skill debt this module raises at PreToolUse (the Stop side is debt-at-stop.js)
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the verdict text is the ps1 twin's, byte for byte
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: named-skill-debt.selftest.js and selftest-studylock.mjs sl8
// tools/wkjs/guards/pre/named-skill-debt.js -- PreToolUse twin of the forced-like debt (owner 2026-11-13: "when a refusal exposes skill ids,
// does the forced like fire?"). A hook refusal that prints "-> wkappbot skill read ID" blocks the NEXT real tool call until ID was read after
// the refusal AND liked. The PC ps1 path does this in tools/wkharness-common-forcedlike/Get-WkNamedSkillDebtNote.ps1; the JS port had it only at Stop
// (guards/stop/debt-at-stop.js), so an npm user could keep working after a refusal. This module reuses that exact predicate, so the Stop and the
// PreToolUse verdicts can never disagree. Exempt: read-only tools, an Agent dispatch, a sector (agent_id), and any `wkappbot skill ...` or
// `wkappbot file read` command (the road that pays the debt must stay open). WK_NAMED_SKILL_DEBT=0 turns it off. Fail open on every error.
const { wkLap } = require('../../contract');

const FREE_TOOLS = ['Read', 'Glob', 'Grep', 'LS', 'ToolSearch', 'TodoWrite', 'WebSearch', 'WebFetch', 'Task', 'Agent', 'NotebookRead'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const KNOWLEDGE_RE = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?|wkhippo)\s+(?:skill|file\s+read|reflex|recall)\b/i;

// A knowledge command is one plain command: strip the quoted parts, then no chain, pipe, redirect or substitution may remain.
function isKnowledgeCmd(cmd) {
  wkLap('named-skill-debt: isKnowledgeCmd');
  const c = String(cmd || '');
  if (!KNOWLEDGE_RE.test(c)) return false;
  // a stderr redirect (2>&1, 2>/dev/null) is fine for a knowledge command, as in the knowledge-op guard
  const bare = c.replace(/"(?:[^"\\]|\\.)*"|'[^']*'/g, '""').replace(/\s\d?>&\d\b/g, ' ').replace(/\s2>\s*\S+/g, ' ');
  return !/[;&|<>`\n]|\$\(/.test(bare);
}

function debtNote(ctx) {
  wkLap('named-skill-debt: debtNote');
  const dbt = require('../stop/debt-at-stop.js');
  const input = ctx.input || {};
  return String(dbt.namedSkillDebtNote(input.transcript_path, undefined, { input, sid: ctx.sid, hippoRows: () => null }) || '').trim();
}

module.exports = {
  name: 'named-skill-debt',
  event: 'pre',
  tag: 'named-skill-debt',
  order: 10,
  check(ctx) {
    wkLap('named-skill-debt: check');
    try {
      if (process.env.WK_NAMED_SKILL_DEBT === '0') return { verdict: 'allow' };
      const input = ctx.input || {};
      if (input.agent_id) return { verdict: 'allow' };
      const tool = String(ctx.toolName || '');
      if (FREE_TOOLS.includes(tool)) return { verdict: 'allow' };
      if (SHELL_TOOLS.includes(tool) && (isKnowledgeCmd((ctx.toolInput || {}).command) || /^\s*cd\s+[^\s;&|<>`]+\s*$/.test(String((ctx.toolInput || {}).command || '')))) return { verdict: 'allow' }; // a bare cd moves the seat into the repo, the only place a like lands (seat 1202)
      if (!input.transcript_path) return { verdict: 'allow' };
      const note = debtNote(ctx);
      return note ? { verdict: 'deny', text: note } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  isKnowledgeCmd,
};
