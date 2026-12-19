'use strict';
// tools/wkjs/judge/trajectory.js -- ONE all-family entry point for an intelligence that has NO hooks (phone AppBot app, desktop
// app, duet). It owns no rule text: every verdict comes from the same guard modules the Claude PreToolUse hook runs, through the same
// hub loader (hub.loadGuards over registry.json) and the same engine (contract.runGuards, authoritative). Rows in, verdict out.
//
//   judgeCall({rows, call, sid, repoRoot, cwd})            -> {rc, stderr, denial, verdicts}   the incoming call judged exactly as a hook would
//   reviewBatch({rows, offset, sid, repoRoot, cwd})        -> {violations, nextOffset, sanctionRows}   every recorded call since offset
//   gate({rows, offset, call, sid, repoRoot, cwd})         -> {allowed, text, rows, nextOffset, violations, phase}
//
// A row is {role:'user'|'assistant', text} or {role:'assistant', tool:'Bash', input:{command}, id} or {role:'tool_result', id, text}.
// A sanction is a synthetic tool_result row "PreToolUse:<Tool> hook error: <refusal text>" -- the row the Claude harness would have recorded --
// so the shared named-skill-debt guard turns it into a forced-like debt by itself (refuse until each named skill is read and liked).
// Fail open: any internal error allows.
const fs = require('fs');
const os = require('os');
const path = require('path');

const WKJS = path.resolve(__dirname, '..');
const C = require(path.join(WKJS, 'contract.js'));
const HUB = require(path.join(WKJS, 'hub.js'));
const { wkLap } = C;

// OWNER-IO GUARDS (owner ruling 2026-12-17): a guard that only works when owner input/output messages exist has nothing to judge in a sector, which
// has no owner sentences, so it is OFF in a sector. EVERY guard that judges the call itself (study-lock, forced-like debt, emergency9 / CD-RULE, the
// source-edit lock, risk-floor, the post-hoc batch review) stays fully strict in a sector. A sector is what the HOST says (opts.sector / opts.agentId),
// never a variable the caller can set.
const OWNER_IO_GUARDS = { pre: ['intent-lock'], stop: ['stop-lint', 'intent-lock', 'skill-ref', 'first-report'] };
// caller-settable switches that make a guard stand down on its own: pinned away while the judge runs, so the verdict does not depend on the caller env
const PINNED_ENV = ['WK_INTENT_SECTOR_EXEMPT', 'WK_INTENT_LOCK', 'WKHARNESS_AGENT_MODEL', 'wkharness_AGENT_MODEL'];

function isSector(a) {
  wkLap('judge: isSector');
  return !!(a && (a.sector === true || a.agentId));
}

// runs fn with the pinned vars removed, then restores them
async function withPinnedEnv(fn) {
  wkLap('judge: withPinnedEnv');
  const saved = {};
  for (const k of PINNED_ENV) { if (k in process.env) { saved[k] = process.env[k]; delete process.env[k]; } }
  try { return await fn(); } finally { for (const k of Object.keys(saved)) process.env[k] = saved[k]; }
}


// recorded rows -> Claude-shape transcript lines (the shape every transcript-reading guard already parses)
function toClaudeLines(rows, sid) {
  wkLap('judge: toClaudeLines');
  const out = [];
  let n = 0;
  for (const r of rows || []) {
    n += 1;
    if (!r) continue;
    if (r.role === 'user') out.push({ type: 'user', sessionId: sid, message: { role: 'user', content: [{ type: 'text', text: String(r.text || '') }] } });
    else if (r.role === 'tool_result') out.push({ type: 'user', sessionId: sid, message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: r.id || 'tu' + n, content: String(r.text || '') }] } });
    else if (r.tool) out.push({ type: 'assistant', sessionId: sid, message: { role: 'assistant', content: [{ type: 'tool_use', id: r.id || 'tu' + n, name: r.tool, input: r.input || {} }] } });
    else out.push({ type: 'assistant', sessionId: sid, message: { role: 'assistant', content: [{ type: 'text', text: String(r.text || '') }] } });
  }
  // real transcripts stamp every row; transcript-scanning guards (on-load compliance) skip a row with no timestamp. A row may carry its own ts and model.
  const t0 = Date.now() - (out.length + 2) * 1000; // rows end just before now: a lock that ages by timestamp sees a live conversation
  return out.map((o, i) => { const r = (rows || []).filter(Boolean)[i] || {}; o.timestamp = r.ts || new Date(t0 + (i + 1) * 1000).toISOString(); if (o.type === 'assistant') o.message.model = r.model || 'claude-sonnet-5-5'; return JSON.stringify(o); });
}

function writeTranscript(rows, sid, dir) {
  wkLap('judge: writeTranscript');
  const d = dir || fs.mkdtempSync(path.join(os.tmpdir(), 'wkjudge-'));
  const file = path.join(d, sid + '.jsonl');
  fs.writeFileSync(file, toClaudeLines(rows, sid).join('\n') + '\n');
  return file;
}

function guardsFor(event, sector) {
  wkLap('judge: guardsFor');
  const all = HUB.loadGuards(HUB.loadRegistry(process.env.WKJS_REGISTRY), event, process.env.WKJS_REGISTRY ? path.dirname(process.env.WKJS_REGISTRY) : WKJS).guards;
  if (!sector) return { guards: all, skipped: [] };
  const off = OWNER_IO_GUARDS[event] || [];
  return { guards: all.filter((g) => off.indexOf(g.name) < 0), skipped: all.filter((g) => off.indexOf(g.name) >= 0).map((g) => ({ guard: g.name, reason: 'sector-exempt: needs owner input/output messages' })) };
}

function payload(call, transcript, sid, cwd) {
  wkLap('judge: payload');
  return { session_id: sid, transcript_path: transcript, cwd, hook_event_name: 'PreToolUse', tool_name: call.tool, tool_input: call.input || {} };
}

async function judgeCall(a) {
  wkLap('judge: judgeCall');
  try {
    const sid = a.sid || require('crypto').randomUUID();
    const cwd = a.cwd || a.repoRoot || process.cwd();
    const file = writeTranscript(a.rows, sid, a.dir);
    const g = guardsFor('pre', isSector(a));
    const r = await withPinnedEnv(() => C.runGuards('pre', payload(a.call, file, sid, cwd), g.guards, { authoritative: true, countOnlyJs: true, repoRoot: a.repoRoot, timeoutMs: a.timeoutMs }));
    return { rc: r.rc, stderr: r.stderr, denial: r.denial || null, verdicts: r.verdicts, transcript: file, skipped: g.skipped };
  } catch (e) { return { rc: 0, stderr: '', denial: null, verdicts: [], error: String((e && e.message) || e) }; }
}

// the turn end: the same stop guards the Claude Stop hook runs, over the recorded rows (the last assistant text row is the reply being judged)
async function judgeStop(a) {
  wkLap('judge: judgeStop');
  try {
    const sid = a.sid || require('crypto').randomUUID();
    const cwd = a.cwd || a.repoRoot || process.cwd();
    const rows = (a.rows || []).concat(a.reply ? [{ role: 'assistant', text: a.reply }] : []);
    const file = writeTranscript(rows, sid, a.dir);
    const input = { session_id: sid, transcript_path: file, cwd, hook_event_name: 'Stop', stop_hook_active: false, last_assistant_message: String(a.reply || '') };
    const g = guardsFor('stop', isSector(a));
    const r = await withPinnedEnv(() => C.runGuards('stop', input, g.guards, { authoritative: true, countOnlyJs: true, repoRoot: a.repoRoot, timeoutMs: a.timeoutMs }));
    return { rc: r.rc, stderr: r.stderr, denial: r.denial || null, verdicts: r.verdicts, transcript: file, skipped: g.skipped };
  } catch (e) { return { rc: 0, stderr: '', denial: null, verdicts: [], error: String((e && e.message) || e) }; }
}

function refusalRow(tool, text) {
  wkLap('judge: refusalRow');
  return { role: 'tool_result', id: 'sanction', text: 'PreToolUse:' + tool + ' hook error: ' + text };
}

// every recorded tool call from `offset` is judged with the rows BEFORE it as its transcript; a refusal is a violation.
async function reviewBatch(a) {
  wkLap('judge: reviewBatch');
  a = { ...a, sid: a.sid || require('crypto').randomUUID() };
  const rows = a.rows || [];
  const violations = [];
  const sanctionRows = [];
  for (let i = Number(a.offset) || 0; i < rows.length; i++) {
    const r = rows[i];
    if (!r || !r.tool) continue;
    const j = await judgeCall({ ...a, rows: rows.slice(0, i), call: { tool: r.tool, input: r.input } });
    if (j.rc === 2 && j.denial) {
      violations.push({ index: i, tool: r.tool, guard: j.denial.guard, tag: j.denial.tag, text: j.stderr });
      sanctionRows.push(refusalRow(r.tool, j.stderr));
    }
  }
  return { violations, nextOffset: rows.length, sanctionRows };
}

// the AppBot-call gate: (1) the incoming call is judged exactly like a Claude pre hook; (2) then every row since the offset is reviewed and
// each violation sanctioned at once (a refusal row = forced-like debt through named-skill-debt); the call is then judged again with the debt.
async function gate(a) {
  wkLap('judge: gate');
  a = { ...a, sid: a.sid || require('crypto').randomUUID() }; // one seat, one session id across the current-call and the batch judgements
  const first = await judgeCall(a);
  if (first.rc === 2) return { allowed: false, phase: 'current-call', denial: first.denial && first.denial.guard, skipped: first.skipped, text: first.stderr, rows: a.rows, nextOffset: Number(a.offset) || 0, violations: [] };
  const rev = await reviewBatch(a);
  const rows = (a.rows || []).concat(rev.sanctionRows);
  if (rev.violations.length === 0) return { allowed: true, phase: 'clean', text: '', rows, nextOffset: rev.nextOffset, violations: [] };
  const again = await judgeCall({ ...a, rows });
  return { allowed: again.rc !== 2, phase: 'batch-debt', text: again.stderr, rows, nextOffset: rows.length, violations: rev.violations };
}

// the skill-read checkpoint (addendum 3): a hookless seat has no Stop event, so every AppBot skill read first batch-reviews the rows since the
// offset. A violation found there is served BEFORE the skill text as a forced-like debt (the shared named-skill-debt predicate over the
// sanctioned rows). Reading the very skill the debt names is the road that pays it, so that read passes; the like then clears the debt.
async function skillCheckpoint(a) {
  wkLap('judge: skillCheckpoint');
  a = { ...a, sid: a.sid || require('crypto').randomUUID() };
  const rev = await reviewBatch(a);
  const rows = (a.rows || []).concat(rev.sanctionRows);
  let note = '';
  try {
    const file = writeTranscript(rows, a.sid, a.dir);
    const dbt = require(path.join(WKJS, 'guards', 'stop', 'debt-at-stop.js'));
    note = String(dbt.namedSkillDebtNote(file, undefined, { input: { transcript_path: file, session_id: a.sid }, sid: a.sid, hippoRows: () => null }) || '').trim();
  } catch (_) { note = ''; }
  const named = (/skill read ([a-z0-9][a-z0-9-]*)/.exec(note) || [])[1] || '';
  const paying = !!named && String(a.skillId || '').toLowerCase() === named.toLowerCase();
  const base = { rows, nextOffset: rows.length, violations: rev.violations, named };
  if (note && !paying) return { ...base, allowed: false, phase: 'skill-debt', text: note };
  return { ...base, allowed: true, phase: note ? 'paying-debt' : 'clean', text: '' };
}

// The AppBot app call order on every call (addenda 4 to 7) lives in precheck.js; it is exported here so trajectory.js stays the ONE entry point.
// (lazy: precheck.js requires this file for judgeCall, reviewBatch and skillCheckpoint)
function precheck(a) {
  wkLap('judge: precheck');
  return require('./precheck.js').precheck(a);
}

module.exports = { OWNER_IO_GUARDS, isSector, toClaudeLines, writeTranscript, judgeCall, judgeStop, reviewBatch, gate, skillCheckpoint, precheck, refusalRow };
