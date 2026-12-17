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

function lap(l) { try { C.wkLap('judge: ' + l); } catch (_) {} }

// recorded rows -> Claude-shape transcript lines (the shape every transcript-reading guard already parses)
function toClaudeLines(rows, sid) {
  lap('toClaudeLines');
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
  lap('writeTranscript');
  const d = dir || fs.mkdtempSync(path.join(os.tmpdir(), 'wkjudge-'));
  const file = path.join(d, sid + '.jsonl');
  fs.writeFileSync(file, toClaudeLines(rows, sid).join('\n') + '\n');
  return file;
}

function guardsFor(event) {
  lap('guardsFor');
  return HUB.loadGuards(HUB.loadRegistry(process.env.WKJS_REGISTRY), event, process.env.WKJS_REGISTRY ? path.dirname(process.env.WKJS_REGISTRY) : WKJS).guards;
}

function payload(call, transcript, sid, cwd) {
  return { session_id: sid, transcript_path: transcript, cwd, hook_event_name: 'PreToolUse', tool_name: call.tool, tool_input: call.input || {} };
}

async function judgeCall(a) {
  lap('judgeCall');
  try {
    const sid = a.sid || require('crypto').randomUUID();
    const cwd = a.cwd || a.repoRoot || process.cwd();
    const file = writeTranscript(a.rows, sid, a.dir);
    const r = await C.runGuards('pre', payload(a.call, file, sid, cwd), guardsFor('pre'), { authoritative: true, countOnlyJs: true, repoRoot: a.repoRoot, timeoutMs: a.timeoutMs });
    return { rc: r.rc, stderr: r.stderr, denial: r.denial || null, verdicts: r.verdicts, transcript: file };
  } catch (e) { return { rc: 0, stderr: '', denial: null, verdicts: [], error: String((e && e.message) || e) }; }
}

// the turn end: the same stop guards the Claude Stop hook runs, over the recorded rows (the last assistant text row is the reply being judged)
async function judgeStop(a) {
  lap('judgeStop');
  try {
    const sid = a.sid || require('crypto').randomUUID();
    const cwd = a.cwd || a.repoRoot || process.cwd();
    const rows = (a.rows || []).concat(a.reply ? [{ role: 'assistant', text: a.reply }] : []);
    const file = writeTranscript(rows, sid, a.dir);
    const input = { session_id: sid, transcript_path: file, cwd, hook_event_name: 'Stop', stop_hook_active: false, last_assistant_message: String(a.reply || '') };
    const r = await C.runGuards('stop', input, guardsFor('stop'), { authoritative: true, countOnlyJs: true, repoRoot: a.repoRoot, timeoutMs: a.timeoutMs });
    return { rc: r.rc, stderr: r.stderr, denial: r.denial || null, verdicts: r.verdicts, transcript: file };
  } catch (e) { return { rc: 0, stderr: '', denial: null, verdicts: [], error: String((e && e.message) || e) }; }
}

function refusalRow(tool, text) { return { role: 'tool_result', id: 'sanction', text: 'PreToolUse:' + tool + ' hook error: ' + text }; }

// every recorded tool call from `offset` is judged with the rows BEFORE it as its transcript; a refusal is a violation.
async function reviewBatch(a) {
  lap('reviewBatch');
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
  lap('gate');
  a = { ...a, sid: a.sid || require('crypto').randomUUID() }; // one seat, one session id across the current-call and the batch judgements
  const first = await judgeCall(a);
  if (first.rc === 2) return { allowed: false, phase: 'current-call', denial: first.denial && first.denial.guard, text: first.stderr, rows: a.rows, nextOffset: Number(a.offset) || 0, violations: [] };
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
  lap('skillCheckpoint');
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

// The AppBot app call order (addendum 4): the precheck on EVERY tool call the app receives.
//   precheck({ caller, fetchRows, call, store, repoRoot, cwd })  -> { allowed, phase, text, nextOffset, violations, first, composite }
//   fetchRows({ caller, cursor }) -> { rows, cursor } | rows[]   the caller's newest transcript rows (a11y read of the chat app, or the client's REST API)
//   call: { tool, input } | { tool, input, skillId } (a skill read is the checkpoint: the debt is served before the skill text)
// (1) prefetch the caller's newest rows; (2) append them to that seat's COMPOSITE transcript (one per caller, offset kept in the store);
// (5) no composite yet = the caller's first call: it enters the on-load lock procedure (the same guards the Claude hook runs at session start);
// (3) otherwise batch-review every row since the offset: a violation is sanctioned at once as forced-like debt (phase post-hoc), the offset advances;
// (4) only with none, the current call is judged exactly as the Claude PreToolUse hook judges it (phase pre-hook, or on-load when an on-load guard decides).
// phase: on-load | post-hoc | pre-hook | clean. An allowed call is appended to the composite as a recorded row; a refused one is not (it never ran).
const DEBT_GUARDS = ['named-skill-debt', 'forced-like'];
const ONLOAD_GUARDS = ['on-load', 'forced-study'];

function compositeFiles(store, caller) {
  const d = path.join(store || path.join(os.tmpdir(), 'wkjudge-composite'), String(caller || 'caller').replace(/[^A-Za-z0-9._-]/g, '_'));
  return { dir: d, rows: path.join(d, 'composite.jsonl'), state: path.join(d, 'state.json') };
}

function readComposite(f) {
  try {
    const rows = fs.readFileSync(f.rows, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
    const state = JSON.parse(fs.readFileSync(f.state, 'utf8'));
    return { rows, state };
  } catch (_) { return null; }
}

function writeComposite(f, rows, state) {
  fs.mkdirSync(f.dir, { recursive: true });
  fs.writeFileSync(f.rows, rows.map((r) => JSON.stringify(r)).join('\n') + (rows.length ? '\n' : ''));
  fs.writeFileSync(f.state, JSON.stringify(state));
}

function phaseOf(denialGuard) {
  if (ONLOAD_GUARDS.indexOf(denialGuard) >= 0) return 'on-load';
  if (DEBT_GUARDS.indexOf(denialGuard) >= 0) return 'post-hoc';
  return 'pre-hook';
}

function callRow(call) { return { role: 'assistant', tool: call.tool, input: call.input || {}, id: call.id || require('crypto').randomUUID() }; }

async function precheck(a) {
  lap('precheck');
  try {
    const f = compositeFiles(a.store, a.caller);
    const prior = readComposite(f);
    const first = !prior;
    const cursor = prior ? prior.state.cursor : undefined;
    const fetched = typeof a.fetchRows === 'function' ? await a.fetchRows({ caller: a.caller, cursor }) : [];
    const newRows = Array.isArray(fetched) ? fetched : (fetched && Array.isArray(fetched.rows) ? fetched.rows : []);
    const newCursor = fetched && !Array.isArray(fetched) && fetched.cursor !== undefined ? fetched.cursor : cursor;
    let rows = (prior ? prior.rows : []).concat(newRows);
    const offset = prior ? Number(prior.state.offset) || 0 : 0;
    const sid = prior && prior.state.sid ? prior.state.sid : require('crypto').randomUUID();
    const base = { rows, offset, sid, repoRoot: a.repoRoot, cwd: a.cwd, dir: path.join(f.dir, 'tx') };
    const save = (r, o) => writeComposite(f, r, { offset: o, cursor: newCursor, sid });
    const call = a.call || { tool: 'Bash', input: { command: 'true' } };
    if (first) {
      // (5) first call: the on-load lock procedure; the rows are NOT batch-reviewed yet (offset 0 keeps them for the next call)
      fs.mkdirSync(base.dir, { recursive: true });
      // an empty transcript is fail-open for the on-load compliance scan, so a caller with no rows yet gets an opening marker row
      if (rows.length === 0) rows = [{ role: 'assistant', text: '[composite transcript opened]' }];
      const j = await judgeCall({ ...base, rows, call });
      const refused = j.rc === 2;
      if (!refused) rows = rows.concat(callRow(call));
      save(rows, 0);
      return { allowed: !refused, phase: refused ? 'on-load' : 'clean', text: j.stderr, violations: [], nextOffset: 0, first: true, composite: f.dir };
    }
    fs.mkdirSync(base.dir, { recursive: true });
    if (call.skillId) {
      const r = await skillCheckpoint({ ...base, skillId: call.skillId });
      save(r.rows, r.nextOffset);
      return { allowed: r.allowed, phase: r.allowed ? 'clean' : 'post-hoc', text: r.text, violations: r.violations, nextOffset: r.nextOffset, first: false, composite: f.dir };
    }
    const rev = await reviewBatch(base);
    rows = rows.concat(rev.sanctionRows);
    const j = await judgeCall({ ...base, rows, call });
    if (j.rc === 2) {
      save(rows, rows.length);
      const phase = rev.violations.length ? 'post-hoc' : phaseOf(j.denial && j.denial.guard);
      return { allowed: false, phase, text: j.stderr, violations: rev.violations, nextOffset: rows.length, first: false, composite: f.dir };
    }
    rows = rows.concat(callRow(call));
    save(rows, rows.length);
    return { allowed: true, phase: 'clean', text: '', violations: rev.violations, nextOffset: rows.length, first: false, composite: f.dir };
  } catch (e) { return { allowed: true, phase: 'clean', text: '', violations: [], nextOffset: 0, error: String((e && e.message) || e) }; }
}

module.exports = { toClaudeLines, writeTranscript, judgeCall, judgeStop, reviewBatch, gate, skillCheckpoint, precheck, refusalRow };
