'use strict';
// tools/wkjs/guards/pre/on-load/transcript.js -- what the ps1 derives from the session JSONL, Claude branch only.
// Mirrors Get-WkOnLoadComplianceState (wkharness-common-onload-compliance.ps1 L40-352): the CLAUDE.md flags are read from
// the RAW text, the skill-read markers from each entry's message content (tool_use command or prompt, else a text block),
// and an entry only counts when it carries a timestamp (the ps1 `$ts` gate). Codex (payload) and Gemini/Agy shapes are not
// ported; a transcript that names no Claude model is handled as the ps1 handles an empty family.
// Parity: ctx.caseState.transcriptLines (the same lines the oracle writes to the file it passes as -JsonlPath).
// Live: the file at ctx.input.transcript_path. Any read failure returns '' and the caller fails open.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');

// One-process memo: a hook is one node process, and the on-load arms call transcriptText and parseLines several
// times over the same 22 MB file. The file is re-read only when its path, size or mtime changes; the parse is reused
// for the identical text string. Callers only iterate the result, so sharing one array is safe.
const memo = { path: '', size: -1, mtimeMs: -1, text: null, parsedFrom: null, parsed: null };

function transcriptText(ctx) {
  wkLap('transcript: transcriptText');
  if (ctx.parity) {
    const cs = ctx.caseState || {};
    return Array.isArray(cs.transcriptLines) ? cs.transcriptLines.join('\n') : '';
  }
  const p = String((ctx.input && ctx.input.transcript_path) || '');
  if (!p) return '';
  let st = null;
  try { st = fs.statSync(p); } catch { return ''; }
  if (memo.text !== null && memo.path === p && memo.size === st.size && memo.mtimeMs === st.mtimeMs) return memo.text;
  let text = '';
  try { text = fs.readFileSync(p, 'utf8'); } catch { return ''; }
  Object.assign(memo, { path: p, size: st.size, mtimeMs: st.mtimeMs, text, parsedFrom: null, parsed: null });
  return text;
}

function parseLines(text) {
  wkLap('transcript: parseLines');
  const src = String(text || '');
  if (memo.parsed && memo.parsedFrom === src) return memo.parsed;
  const out = [];
  for (const ln of src.split(/\r?\n/)) {
    if (!ln.trim()) continue;
    try {
      const e = JSON.parse(ln);
      if (e && typeof e === 'object') out.push(e);
    } catch {}
  }
  if (memo.text === src) { memo.parsedFrom = src; memo.parsed = out; }
  return out;
}

function escapeRx(s) {
  wkLap('transcript: escapeRx');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// The ps1 Claude branch: the LAST tool_use command (or prompt) wins; a text block is taken only while no command is set.
function complianceCmd(entry) {
  wkLap('transcript: complianceCmd');
  let cmd = '';
  const content = entry && entry.message && entry.message.content;
  if (!Array.isArray(content)) return cmd;
  for (const b of content) {
    if (!b || typeof b !== 'object') continue;
    if (b.type === 'tool_use') {
      if (b.input && b.input.command) cmd = String(b.input.command);
      else if (b.input && b.input.prompt) cmd = String(b.input.prompt);
    } else if (b.type === 'text' && !cmd) {
      cmd = String(b.text || '');
    }
  }
  return cmd;
}

// The subagent check (Get-WkOnLoadAgentState): the LAST tool_use command or text block of each line.
function agentStateCmd(entry) {
  wkLap('transcript: agentStateCmd');
  let cmd = '';
  const content = entry && entry.message && entry.message.content;
  if (!Array.isArray(content)) return cmd;
  for (const b of content) {
    if (!b || typeof b !== 'object') continue;
    if (b.type === 'tool_use' && b.input && b.input.command) cmd = String(b.input.command);
    else if (b.type === 'text') cmd = String(b.text || '');
  }
  return cmd;
}

const RX = {
  onLoad: /wkappbot.*?\bskill\s+read\s+on-load\b/i,
  hippo: /wkappbot.*?\bskill\s+read\s+hippocampus-living-memory\b/i,
  proto: /wkappbot.*?\bskill\s+read\s+proto-to-live-wiring\b/i,
  brief: /wkappbot.*?\bskill\s+read\s+agent-brief-standard-template\b/i,
  foundation: /wkappbot.*?\bskill\s+read\s+foundation-is-roots-charge-not-a-chore\b/i,
  opus: /wkappbot.*?\bskill\s+read\s+(?:\S*opus\S*reflection|\S*reflection\S*opus)\b/i,
  sonnet: /wkappbot.*?\bskill\s+read\s+(?:\S*sonnet\S*reflection|\S*reflection\S*sonnet)\b/i,
  haiku: /wkappbot.*?\bskill\s+read\s+(?:\S*haiku\S*reflection|\S*reflection\S*haiku)\b/i,
  agentOnLoad: /wkappbot(?:-core(?:\.exe)?)?\s+skill\s+read\s+agent-on-load/i,
};

// Scan the Claude entries once. pending: the forced-study ids still owed. Returns the facts the verdict is built from.
function scanClaude(raw, pending, repoRoot) {
  wkLap('transcript: scanClaude');
  const f = {
    compaction: null, family: '', onLoad: false, hippo: false, proto: false, brief: false, foundation: false,
    refl: { opus: false, sonnet: false, haiku: false }, satisfied: new Set(),
    mdGlobal: false, mdLocal: false, isDelegate: false,
  };
  const leaf = path.basename(String(repoRoot || ''));
  f.mdGlobal = /[\\/]\.claude[\\/]{1,2}CLAUDE\.md/i.test(raw);
  f.mdLocal = !!leaf && new RegExp(escapeRx(leaf) + '[\\\\/]{1,2}CLAUDE\\.md', 'i').test(raw);
  if (!f.mdLocal) f.mdLocal = /(?:cat|type|Get-Content|file\s+read)\s+(?:\.\/)?CLAUDE\.md/i.test(raw);
  f.isDelegate = !!process.env.WKHARNESS_AGENT_MODEL || RX.agentOnLoad.test(raw);

  for (const e of parseLines(raw)) {
    if (!(e.timestamp && !e.payload)) continue;
    const ts = e.timestamp;
    if (e.isCompactSummary === true || e.compactMetadata || e.type === 'summary') f.compaction = ts;
    const model = e.message && e.message.model ? String(e.message.model) : '';
    if (model) {
      if (/opus/i.test(model)) f.family = 'opus';
      else if (/sonnet/i.test(model)) f.family = 'sonnet';
      else if (/haiku/i.test(model)) f.family = 'haiku';
      else if (/codex|gpt/i.test(model)) f.family = 'codex';
      else if (/gemini|flash/i.test(model)) f.family = 'gemini';
    }
    const cmd = complianceCmd(e);
    if (!cmd) continue;
    for (const pid of pending) {
      if (f.satisfied.has(pid)) continue;
      const rx = new RegExp('wkappbot(?:-core(?:\\.exe)?)?\\s+skill\\s+read\\s+' + escapeRx(pid) + '\\b', 'i');
      if (rx.test(cmd)) f.satisfied.add(pid);
    }
    if (RX.onLoad.test(cmd)) f.onLoad = true;
    if (RX.hippo.test(cmd)) f.hippo = true;
    if (RX.proto.test(cmd)) f.proto = true;
    if (RX.brief.test(cmd)) f.brief = true;
    if (RX.foundation.test(cmd)) f.foundation = true;
    if (RX.opus.test(cmd)) f.refl.opus = true;
    if (RX.sonnet.test(cmd)) f.refl.sonnet = true;
    if (RX.haiku.test(cmd)) f.refl.haiku = true;
  }
  return f;
}

module.exports = { transcriptText, parseLines, complianceCmd, agentStateCmd, scanClaude, escapeRx, RX };
