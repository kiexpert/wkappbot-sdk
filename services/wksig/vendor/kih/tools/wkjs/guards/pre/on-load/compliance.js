'use strict';
// tools/wkjs/guards/pre/on-load/compliance.js -- the verdict of Get-WkOnLoadComplianceState (Claude branch) plus the
// forced-study pending ids the ps1 adds to its missing list (wkharness-common-onload-compliance.ps1 L189-376).
// The ps1 blocks when ANY mandatory read is missing; the post-compaction freshness check only ever credits a session, so
// the verdict is "missing list empty" in both the fresh and the compacted branch. Only the reason text differs.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');
const T = require('./transcript');

// Parity: ctx.caseState.pendingForcedStudy (the lines of the marker file). Live: <repo>/.tmp/forced-study-<sid>.txt.
function pendingIds(ctx) {
  wkLap('compliance: pendingIds');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    return (Array.isArray(cs.pendingForcedStudy) ? cs.pendingForcedStudy : []).map(String).filter(Boolean);
  }
  const sid = String(ctx.sid || '');
  if (!sid) return [];
  try {
    return fs.readFileSync(path.join(ctx.repoRoot, '.tmp', 'forced-study-' + sid + '.txt'), 'utf8').split(/\r?\n/).filter(Boolean);
  } catch {
    return [];
  }
}

// Returns { compliant, reason, missing, family }. Fail-open: no transcript, or a family this port does not carry, is compliant.
function complianceState(ctx) {
  wkLap('compliance: complianceState');
  const raw = T.transcriptText(ctx);
  if (!raw.trim()) return { compliant: true, reason: 'empty/unreadable JSONL (fail-open)', missing: [], family: '' };
  const pending = pendingIds(ctx);
  const f = T.scanClaude(raw, pending, ctx.repoRoot);
  if (f.family === 'codex' || f.family === 'gemini' || f.family === 'agy') {
    return { compliant: true, reason: 'family not ported (fail-open)', missing: [], family: f.family };
  }
  const missing = [];
  if (!f.onLoad) missing.push('on-load');
  if (!f.mdGlobal && !f.isDelegate) missing.push('global CLAUDE.md not in context -- run: cat ~/.claude/CLAUDE.md');
  if (!f.mdLocal && !f.isDelegate) missing.push('project CLAUDE.md not in context -- run: cat ./CLAUDE.md');
  if (!f.hippo) missing.push('hippocampus-living-memory');
  if (!f.proto) missing.push('proto-to-live-wiring');
  if (!f.brief) missing.push('agent-brief-standard-template');
  if (!f.foundation) missing.push('foundation-is-roots-charge-not-a-chore');
  if (f.family && !f.refl[f.family]) {
    missing.push(f.family === 'opus' ? 'opus-self-reflection' : f.family + '-reflection');
  }
  for (const pid of pending) {
    if (!f.satisfied.has(pid) && !missing.includes(pid)) missing.push(pid);
  }
  const compliant = missing.length === 0;
  const prefix = f.compaction ? 'compacted but missing reflex reads: ' : 'fresh session missing reflex reads: ';
  const reason = compliant ? 'mandatory reflex reads present' : prefix + missing.join(', ');
  return { compliant, reason, missing, family: f.family };
}

module.exports = { complianceState, pendingIds };
