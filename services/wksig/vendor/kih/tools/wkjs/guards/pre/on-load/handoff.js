'use strict';
// tools/wkjs/guards/pre/on-load/handoff.js -- the HANDOFF-letter gate (Test-WkHandoffLetterRead, demix L181-332) and the
// subagent light check (Get-WkOnLoadAgentState, demix L91-138). A ROOT call is refused while a HANDOFF.md exists at the repo
// root and no Read of it (or a shell read of it) appears in the session transcript. A subagent is refused only when its
// own JSONL is readable and never reads agent-on-load. Every unreadable case fails open.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');
const T = require('./transcript');
const { simpleGetContentRead } = require('./exempt');

// Parity: ctx.caseState.handoffPresent says whether the repo root holds HANDOFF.md. Live: the file itself.
function existingHandoff(ctx) {
  wkLap('handoff: existingHandoff');
  const root = String(ctx.repoRoot || '');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    return cs.handoffPresent ? path.join(root, 'HANDOFF.md') : '';
  }
  const p1 = path.join(root, 'HANDOFF.md');
  const p2 = path.join(root, '.tmp', 'handoff.md');
  if (fs.existsSync(p1)) return p1;
  if (fs.existsSync(p2)) return p2;
  return '';
}

function normSlash(p) {
  wkLap('handoff: normSlash');
  return String(p || '').replace(/\\/g, '/');
}

function endsHandoff(p) {
  wkLap('handoff: endsHandoff');
  return /HANDOFF\.md$/.test(p) || /\.tmp\/handoff\.md$/.test(p);
}

// Claude Read tool_use, then the shell read of any command/prompt string, then the codex exec shape.
function readsHandoff(raw, existing) {
  wkLap('handoff: readsHandoff');
  for (const e of T.parseLines(raw)) {
    const content = e.message && e.message.content;
    if (!Array.isArray(content)) continue;
    for (const b of content) {
      if (b && b.type === 'tool_use' && b.name === 'Read') {
        const fp = normSlash(b.input && b.input.file_path);
        if (fp === normSlash(existing) || endsHandoff(fp)) return true;
      }
    }
  }
  const strRx = /\\?"(?:command|prompt)\\?"\s*:\s*\\?"((?:[^"\\]|\\.)*?)\\?"/g;
  let m;
  while ((m = strRx.exec(raw)) !== null) {
    const text = m[1].replace(/\\n/g, '\n').replace(/\\t/g, '\t').replace(/\\"/g, '"').replace(/\\\\/g, '\\');
    const p = simpleGetContentRead(text);
    if (p && endsHandoff(normSlash(p))) return true;
  }
  const cxRx = /exec_command\(\{\s*cmd:\\?"((?:[^"\\]|\\.)*?)\\?"/g;
  const verb = /\bwkappbot\s+file\s+read\b|\bGet-Content\b|\bcat\b|\btype\b|\bSelect-String\b|\bgrep\b|\brg\b|\bhead\b|\btail\b|\bgit\b[^|;&]*?\bshow\b/i;
  while ((m = cxRx.exec(raw)) !== null) {
    if (verb.test(m[1]) && /HANDOFF\.md(?![\w-])/i.test(m[1])) return true;
  }
  return false;
}

// { block, reason, file }. block=false means no HANDOFF file, unreadable transcript, or a read found.
function handoffGate(ctx) {
  wkLap('handoff: handoffGate');
  const file = existingHandoff(ctx);
  if (!file) return { block: false, reason: 'no HANDOFF file at repo root (gate inactive)', file: '' };
  const raw = T.transcriptText(ctx);
  if (!raw.trim()) return { block: false, reason: 'JSONL empty, cannot verify HANDOFF read (fail-open)', file };
  if (readsHandoff(raw, file)) return { block: false, reason: 'HANDOFF read detected in session', file };
  return { block: true, reason: 'HANDOFF file exists at repo root but has not been read this session', file };
}

function handoffText(h) {
  wkLap('handoff: handoffText');
  return '[on-load] BLOCKED -- predecessor handoff letter not read.\n' +
    '  Read this first (skill commands and Read tool calls are exempt, so they will run):\n' +
    '    (open and read the file at: ' + h.file + ')\n' +
    '  Or use the Read tool to read it: wkappbot skill read on-load ; wkappbot skill read foundation-is-roots-charge-not-a-chore ; your model reflection ; wkappbot skill read hippocampus-living-memory ; wkappbot skill read proto-to-live-wiring\n' +
    '  Reason: ' + h.reason + '\n' +
    '  -> wkappbot skill read on-load';
}

// Parity: ctx.caseState.subagentLines (absent = the subagent JSONL does not resolve). Live: <transcript>/subagents/agent-<id>.jsonl.
function subagentRaw(ctx) {
  wkLap('handoff: subagentRaw');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    return Array.isArray(cs.subagentLines) ? cs.subagentLines.join('\n') : null;
  }
  const tp = String((ctx.input && ctx.input.transcript_path) || '');
  if (!tp || !ctx.agentId) return null;
  const file = path.join(tp.replace(/\.jsonl$/, ''), 'subagents', 'agent-' + ctx.agentId + '.jsonl');
  try { return fs.readFileSync(file, 'utf8'); } catch { return null; }
}

function agentOnLoadRead(raw) {
  wkLap('handoff: agentOnLoadRead');
  for (const e of T.parseLines(raw)) {
    if (T.RX.agentOnLoad.test(T.agentStateCmd(e))) return true;
  }
  return false;
}

// { block, text }: the SUBAGENT BLOCKED refusal, or allow when the subagent JSONL is unresolvable or names agent-on-load.
function subagentVerdict(ctx) {
  wkLap('handoff: subagentVerdict');
  const raw = subagentRaw(ctx);
  if (raw === null || !raw.trim()) return { block: false, text: '' };
  if (agentOnLoadRead(raw)) return { block: false, text: '' };
  return {
    block: true,
    text: '[on-load] SUBAGENT BLOCKED -- agent-on-load not read.\n' +
      '  Read this first (skill commands are exempt, so they will run):\n' +
      '    wkappbot skill read agent-on-load\n' +
      '  (Light check: subagents need only agent-on-load, not the full ROOT reflex set.)\n' +
      '  -> wkappbot skill read agent-on-load',
  };
}

module.exports = { handoffGate, handoffText, subagentVerdict, existingHandoff, readsHandoff };
