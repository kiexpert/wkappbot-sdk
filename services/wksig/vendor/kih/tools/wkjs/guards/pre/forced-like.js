'use strict';
// wkappbot skill read forced-like-gate  # Usage: a source edit requires a paid LIKE on every study-lock skill of the edited file
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the PC twin is tools/wkharness-common-forcedlike/Get-WkForcedLikeDebtNote.ps1
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: forced-like.selftest.js, then one live refuse-like-clear round trip
// tools/wkjs/guards/pre/forced-like.js -- JS arm of the FORCED-LIKE gate (owner 2026-11-23: the forced like was missing, so only the guards
// the model picked worked). A MISSING LEDGER MEANS NOTHING PAID: the first source edit of a seat is refused until the session has liked every
// study-lock skill of the edited file. Paid likes are read from two places and merged: the plain-id ledger the ps1 recorder writes
// (.tmp/forced-like-<sid>.txt, one skill id per line) and the transcript's own `wkappbot skill edit ID ... --like` commands, so a seat with no
// ps1 post hook still pays. A compaction summary clears the likes before it. .md targets and any non-write tool are never gated; ids that no
// skill store holds are not demanded (as study-lock does). WK_FORCED_LIKE=0 turns it off. Fail open on every error.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../contract');
const rules = require('./study-lock/rules');

const WRITE_TOOLS = ['Edit', 'Write', 'Update', 'MultiEdit', 'NotebookEdit', 'write_to_file', 'replace_file_content', 'multi_replace_file_content'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const LIKE_RE = /wkappbot(?:-core(?:\.exe)?)?\s+skill\s+edit\s+([A-Za-z0-9_.-]+)\b[^\n]*?--like\b/i;
const COMPACT_RE = /"isCompactSummary"\s*:\s*true|"compactMetadata"|"type"\s*:\s*"summary"/;
const NOTE_CAP = 700;
const TAIL_BYTES = 8000000;

// Text of the refusal, the same wording as Get-WkForcedLikeNoteText in the ps1 twin. Cut to 260 chars.
function buildNote(unpaid) {
  wkLap('forced-like: buildNote');
  const ids = (Array.isArray(unpaid) ? unpaid : []).map((s) => String(s || '')).filter(Boolean);
  if (ids.length === 0) return '';
  // The remedy comes FIRST so the cut never removes it (measured live 2026-11-25: seven ids pushed it past 260 chars and the refusal ended at "Like").
  const note = 'FORCED-LIKE DEBT: like one sentence of each unpaid named skill with wkappbot skill edit ID --like "<verbatim fragment>" --why "<six new words>". Unpaid this session: ' + ids.join(', ') + '.';
  return note.length > NOTE_CAP ? note.substring(0, NOTE_CAP) : note;
}

// Plain ids, one per line, as the ps1 recorder writes them. Missing file = empty set. A line that is not an id = corrupt -> null.
function ledgerIds(file) {
  wkLap('forced-like: ledgerIds');
  const out = new Set();
  let text = '';
  try { text = fs.readFileSync(file, 'utf8'); } catch { return out; }
  for (const line of text.split('\n')) {
    const t = line.trim();
    if (!t) continue;
    if (!/^[A-Za-z0-9._-]+$/.test(t)) return null;
    out.add(t.toLowerCase());
  }
  return out;
}

// Ids liked by a shell command in the transcript tail; a compaction summary clears everything before it.
function transcriptLikes(transcriptPath) {
  wkLap('forced-like: transcriptLikes');
  const liked = new Set();
  let text = '';
  try {
    const size = fs.statSync(transcriptPath).size;
    const take = Math.min(size, TAIL_BYTES);
    const fd = fs.openSync(transcriptPath, 'r');
    try {
      const buf = Buffer.alloc(take);
      fs.readSync(fd, buf, 0, take, size - take);
      text = buf.toString('utf8');
    } finally { fs.closeSync(fd); }
  } catch { return null; }
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    if (COMPACT_RE.test(line)) { liked.clear(); continue; }
    if (!line.includes('"tool_use"') || !line.includes('--like')) continue;
    let j = null;
    try { j = JSON.parse(line); } catch { continue; }
    const content = j && j.message && Array.isArray(j.message.content) ? j.message.content : [];
    for (const b of content) {
      if (!b || b.type !== 'tool_use' || !SHELL_TOOLS.includes(b.name)) continue;
      const cmd = b.input && typeof b.input.command === 'string' ? b.input.command : '';
      const m = LIKE_RE.exec(cmd);
      if (m) liked.add(m[1].toLowerCase());
    }
  }
  return liked;
}

function skillDirs(repoRoot) {
  wkLap('forced-like: skillDirs');
  return require('../common/skill-roots').storeDirs({ cwdRepo: String(repoRoot || '') });
}

function skillExists(dirs, id) {
  wkLap('forced-like: skillExists');
  if (dirs.length === 0) return true;
  return dirs.some((d) => fs.existsSync(path.join(d, id + '.skill.json')));
}

// The unpaid study-lock skill ids for this write call, or [] when the gate does not apply.
function unpaidFor(ctx) {
  wkLap('forced-like: unpaidFor');
  const tool = String(ctx.toolName || '');
  const target = String(ctx.filePath || '');
  if (!WRITE_TOOLS.includes(tool) || !target || /\.md$/i.test(target)) return [];
  const input = ctx.input || {};
  const tp = String(input.transcript_path || '');
  if (!tp) return [];
  const agg = rules.aggregate({
    target,
    repoRoot: ctx.repoRoot,
    scores: new Map(),
    includeGlobal: true,
    globalClaudeMd: path.join(os.homedir(), '.claude', 'CLAUDE.md'),
  });
  if (!(rules.isSourcePath(target) || agg.hasExplicit) || agg.allRequired.length === 0) return [];
  const sid = String(ctx.sid || path.basename(tp).replace(/\.jsonl$/i, ''));
  const ledgerDir = path.join(String(ctx.repoRoot || process.cwd()), '.tmp');
  const fromLedger = ledgerIds(path.join(ledgerDir, 'forced-like-' + sid + '.txt'));
  if (fromLedger === null) return [];
  const fromTranscript = transcriptLikes(tp);
  if (fromTranscript === null) return [];
  // A sector presses its likes in its OWN transcript (PARENT/subagents/agent-<agent_id>.jsonl, the path write-freeze resolves),
  // while transcript_path names the parent: seat 1129 measured a haiku sector like three skills and stay refused for them.
  let fromSector = [];
  const agentId = String(input.agent_id || '');
  if (agentId && /^[A-Za-z0-9_-]+$/.test(agentId) && !/[\\/]subagents[\\/]agent-[^\\/]+\.jsonl$/i.test(tp)) {
    const sectorLikes = transcriptLikes(path.join(tp.replace(/\.jsonl$/i, ''), 'subagents', 'agent-' + agentId + '.jsonl'));
    if (sectorLikes) fromSector = [...sectorLikes];
  }
  const paid = new Set([...fromLedger, ...fromTranscript, ...fromSector]);
  const dirs = skillDirs(ctx.repoRoot);
  const seen = new Set();
  const unpaid = [];
  for (const raw of agg.allRequired) {
    const id = String(raw || '').trim();
    const low = id.toLowerCase();
    if (!id || seen.has(low)) continue;
    seen.add(low);
    if (!paid.has(low) && skillExists(dirs, id)) unpaid.push(id);
  }
  return unpaid;
}

module.exports = {
  name: 'forced-like',
  event: 'pre',
  tag: 'forced-like',
  order: 26,
  skillDirs,
  check(ctx) {
    wkLap('forced-like: check');
    try {
      if (process.env.WK_FORCED_LIKE === '0') return { verdict: 'allow' };
      const note = buildNote(unpaidFor(ctx));
      return note ? { verdict: 'deny', text: '[forced-like] ' + note } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  buildNote,
  ledgerIds,
  transcriptLikes,
  unpaidFor,
};
