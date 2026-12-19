'use strict';
// tools/wkjs/guards/pre/intent-lock/gather.js -- the STATE of the intent lock (port of Get-WkReflexLockState.ps1).
// Two producers feed ONE derivation, deriveState(), which is the 1:1 port of the gatherer's post-parse logic:
//   parity: the corpus injects the raw rows (ctx.caseState: owners, queries, reads, compactTs, lastStopTs,
//           lastAcceptedTs, tags), so the decision is compared on the same state the ps1 oracle is fed;
//   live:   stateFromTranscript() reads ctx.input.transcript_path itself. The ps1 reads wkhippo reflex rows; the rows here
//           are the same facts taken from the transcript: a Bash tool_use of skill search / skill read, a user text row,
//           the compaction summary row, a queued prompt. The 2000-char owner cap, the 4000-char search cap and the relay
//           prefixes the lock drops are the ones Get-WkReflexLockState relies on.
// Row shapes: injected/transcript rows are lowercase {ts, text | query | id}; derived rows follow the ps1 keys {Ts, Text,
// Query, Id}, which is what core.js reads.
// QUEUED ROWS (owner 2026-11-17, spokesman 1117): an owner message queued and not yet delivered never opens a demand, and a
// queued line that a passing search already covered is not demanded again when it re-arrives as a real user turn.
// Test: gather.queued.selftest.js (r1 r2 r3 RED on the old code, g1a g1b g2 GREEN on both).
// REFUSAL COUNT (intent-diet, 2026-11-17): each refusal of the lock is a tool_result row in the transcript; RepeatCount is how
// many of them came after the newest owner message. core.js prints a repeat as ONE line.
// FILE CACHE (s1123d, 2026-11-24, sub-1s mandate): stateFromTranscript resumes the parser from a file cache
// (transcript-cache.js) when the transcript only grew since the last call, and parses only the new bytes. The parser state
// is resumable: rowsFromTranscriptResume(text, sinceMs, state) keeps every field the one-pass parse keeps, and
// rowsFromTranscript(text, sinceMs) is the unchanged one-shot form. Any cache error runs the full read, so the verdict is the
// same whether the cache was hit, resumed or rebuilt. Tests: perf.selftest.js (speed), cache-parity.selftest.js (verdicts).
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../../contract');
const core = require('./core');
const readArm = require('./read-arm');
const { isHarnessNotice, isNonOwnerUserRow, stripShellModeLines } = require('./harness-notice');
const tcache = require('./transcript-cache'); const { isAgentCmdChild } = require('./agent-child');

const OWNER_CAP = 2000;
const QUERY_CAP = 4000;
const WINDOW_MS = 48 * 3600 * 1000;
const RELAY_RX = /^(#\s*AGENTS\.md instructions|<environment_context|<hook_prompt|<user_instructions|<permissions instructions|\[sector\]|\[stop-event\]|\[inbox\]|\[compact\]|\[telemetry-report\]|<task-notification|<cross-session-message|<other-session|\[SYSTEM NOTIFICATION|\[MESSAGE FROM NON-USER SOURCE|\[Request interrupted by user|Another Claude session sent a message|<system-reminder|<command-name>|<command-message>|<command-args>|<local-command-|Stop hook feedback|Stop hook blocking error|This session is being continued from a previous conversation|This session's worker process was restarted|<?agent-message\b|\[Subagent hand-back\]|(?:PostToolUse|PreToolUse|UserPromptSubmit|SessionStart)(?::[\w.-]+)? hook (?:success|error|additional context|blocking)|INHERIT\b)|^[\s\S]{0,400}?(Another Claude session sent a message|<agent-message\b|\[Subagent hand-back\]|<cross-session-message|<task-notification)/i;
// A compaction summary may open with one self-closing preamble tag and its sentence (2026-11-16 seat 1116).
const COMPACT_RX = /^(?:<[a-z][a-z-]{0,60}\/>[^<]{0,400}?)?This session is being continued from a previous conversation/;
const UUID_RX = /[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/;
const ROW_SEARCH_RX = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?\s+(?:--\S+\s+)*)?skill\s+search\s+(\S[\s\S]*)$/i;
const ROW_READ_RX = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?\s+(?:--\S+\s+)*)?skill\s+read\s+(?:--(?:keep|keep-file|budget|since)\s+(?:'[^']*'|"[^"]*"|\S+)\s+|--\S+\s+)*([a-z0-9][a-z0-9-]*)/i;  // flags before the id are skipped (seat 1127)
// A refusal of the lock as the hook error row carries it: the lock's own tag and its "no ... skill search yet" line.
const REFUSAL_ROW_RX = /\[intent-lock\][^"]*no (?:passing )?skill search yet/;
// The source of the last stateFromTranscript call: 'hit' (cache, nothing new), 'resume' (cache, new bytes parsed),
// 'full' (no usable cache entry), 'fallback' (the cache failed and the full read answered). Read by the selftests.
let lastCacheSource = 'none';

function cacheSource() {
  wkLap('intent-lock: cacheSource');
  return lastCacheSource;
}

function oneLine(s) {
  wkLap('intent-lock: oneLine');
  return String(s === null || s === undefined ? '' : s).replace(/\s*\r?\n\s*/g, ' ').trim();
}

// Owner rows keep their line breaks: a line break ends an owner sentence (road.js sentencesOf), so flattening it
// here made a two-line owner message print one token fewer. Other whitespace collapses as before.
function ownerLine(s) {
  wkLap('intent-lock: ownerLine');
  return String(s === null || s === undefined ? '' : s).replace(/[ \t\f\v]*\r?\n[ \t\f\v]*/g, '\n').replace(/\n{2,}/g, '\n').trim();
}

function uniq(list) {
  wkLap('intent-lock: uniq');
  const out = [];
  for (const v of list) { if (!out.includes(v)) out.push(v); }
  return out;
}

function byTs(a, b) {
  wkLap('intent-lock: byTs');
  const x = String(a.Ts);
  const y = String(b.Ts);
  return x < y ? -1 : (x > y ? 1 : 0);
}

// A harness trailer on a mid-turn owner message (system-reminder blocks, the Message sent at ... UTC. line) is never owner words:
// the lock demanded its words and then refused its own printed retry line (spokesman 1214, 2026-12-14).
const stripReminders = require('./road').stripReminders; // road.js owns the one stripper

// The text of a user row: a string, or the text parts of a content array (tool_result parts carry no owner words).
function userText(content) {
  wkLap('intent-lock: userText');
  if (typeof content === 'string') return stripReminders(content);
  if (Array.isArray(content)) {
    return stripReminders(content.filter((x) => x && x.type === 'text' && typeof x.text === 'string').map((x) => x.text).join('\n'));
  }
  return '';
}

// A queued_command attachment as owner text: the prompt (string or text parts) of a human, prompt-mode, non-meta one, else null.
function queuedCommandText(o) {
  wkLap('intent-lock: queuedCommandText');
  const a = o && o.type === 'attachment' ? o.attachment : null;
  if (!a || typeof a !== 'object' || a.type !== 'queued_command' || (a.commandMode || 'prompt') !== 'prompt') return null;
  if (a.isMeta) return null;
  const k = a.origin && typeof a.origin === 'object' ? a.origin.kind : null;
  if (k != null && !['human', 'user', 'keyboard', 'prompt'].includes(k)) return null;
  const t = userText(a.prompt);
  return t && t.trim() ? t : null;
}

function tsInWindow(ts, sinceMs) {
  wkLap('intent-lock: tsInWindow');
  const ms = Date.parse(String(ts || ''));
  return Number.isNaN(ms) || ms >= sinceMs;
}

// The key a queued prompt and its later user row share (the same normalisation dedupeQueued uses).
function ownerKey(t) {
  wkLap('gather: ownerKey');
  return String(t).replace(/\\\|/g, '|').replace(/\s+/g, ' ').trim().slice(0, 1000);
}

// The parser state of a transcript, resumable: every field the one-pass parse keeps. minTs is the oldest kept timestamp
// (Infinity when none), which decides whether a saved state is still valid for a later, later-starting window.
function freshState() {
  wkLap('intent-lock: freshState');
  return {
    owners: [],
    queries: [],
    reads: [],
    queueRows: [],
    refusals: [],
    lastRealOwnerTs: '',
    compactTs: '',
    turnOpen: false,
    midQueued: new Map(),
    searchById: new Map(),
    minTs: Infinity,
    scan: { accepted: '', candidate: '' },
  };
}

// The lock's view of a state: the rows rowsFromTranscript has always returned.
function rowsOf(st) {
  wkLap('intent-lock: rowsOf');
  return { owners: st.owners, queries: st.queries, reads: st.reads, compactTs: st.compactTs, queueRows: st.queueRows, turnFirstTs: st.lastRealOwnerTs, refusals: st.refusals };
}

// The serialisable form of a state (JSON-safe; Infinity becomes null). searchById keeps the index of its query row.
function stateToJson(st) {
  wkLap('intent-lock: stateToJson');
  const qIdx = new Map();
  st.queries.forEach((q, i) => qIdx.set(q, i));
  const searchById = [];
  for (const [id, qo] of st.searchById.entries()) { if (qIdx.has(qo)) searchById.push([id, qIdx.get(qo)]); }
  return {
    owners: st.owners,
    queries: st.queries,
    reads: st.reads,
    queueRows: st.queueRows,
    refusals: st.refusals,
    lastRealOwnerTs: st.lastRealOwnerTs,
    compactTs: st.compactTs,
    turnOpen: st.turnOpen,
    midQueued: Array.from(st.midQueued.entries()),
    searchById,
    minTs: st.minTs === Infinity ? null : st.minTs,
    scan: st.scan,
  };
}

// The inverse of stateToJson. A malformed saved form throws; the caller then runs the full read.
function stateFromJson(j) {
  wkLap('intent-lock: stateFromJson');
  if (!j || !Array.isArray(j.owners) || !Array.isArray(j.queries)) throw new Error('intent-lock: bad saved state');
  const st = freshState();
  st.owners = j.owners;
  st.queries = j.queries;
  st.reads = j.reads;
  st.queueRows = j.queueRows;
  st.refusals = j.refusals;
  st.lastRealOwnerTs = j.lastRealOwnerTs;
  st.compactTs = j.compactTs;
  st.turnOpen = !!j.turnOpen;
  st.midQueued = new Map(j.midQueued);
  st.searchById = new Map();
  for (const [id, i] of j.searchById) { if (i >= 0 && i < st.queries.length) st.searchById.set(id, st.queries[i]); }
  st.minTs = j.minTs === null ? Infinity : j.minTs;
  st.scan = j.scan;
  return st;
}

// The accepted-reply scan, one line at a time (the same state machine as core.js scanAccepted, carried across chunks).
function scanLineInto(ln, sc) {
  wkLap('intent-lock: scanLineInto');
  const m = /"type"\s*:\s*"(user|assistant)"/.exec(ln);
  if (!m) return;
  const tm = /"timestamp"\s*:\s*"([^"]+)"/.exec(ln);
  const ts = tm ? tm[1] : '';
  if (m[1] === 'assistant') {
    sc.candidate = '';
    if (/"type"\s*:\s*"text"/i.test(ln) && !/"type"\s*:\s*"tool_use"/i.test(ln)) sc.candidate = ts;
    return;
  }
  if (sc.candidate !== '' && !/"(content|text)"\s*:\s*"Stop hook feedback/.test(ln)) { sc.accepted = sc.candidate; sc.candidate = ''; }
}

// A kept line's timestamp lowers minTs (a line the window dropped never reaches this).
function noteKept(st, ts) {
  wkLap('intent-lock: noteKept');
  const ms = Date.parse(String(ts || ''));
  if (!Number.isNaN(ms) && ms < st.minTs) st.minTs = ms;
}

// Resumable form of the transcript parse: feeds the COMPLETE lines of text into state (mutated), in order, and returns
// { rows, state }. Feeding the lines in pieces gives the same state as feeding them at once.
// The transcript as the lock's rows. Owner rows: user text that is not a relay line; a queued prompt (queue-operation
// enqueue) is an owner row too, and dedupeQueued() keeps its first copy only. Compaction: the summary row, newest wins.
// TURN BOUNDARY (owner 2026-11-15): the lock covers only the FIRST contiguous run of owner messages after the last
// assistant turn boundary. A queued prompt that arrives after the assistant has worked (turnOpen) is mid-turn: it is left
// out here and waits for the next turn. midQueued keeps the enqueue timestamps of those prompts, so that their later
// delivery as a user row is kept (as queued, with the enqueue time) without starting a new turn.
// QUEUE ROWS (interim-report nudge): queueRows keeps the raw queue-operation enqueue rows and the owner user rows as
// { type, operation, ts, text }, in transcript order, so intent-nudge.js queueSize() can pair them. turnFirstTs is the
// newest real (non-queued) owner row ts, the turn's first prompt (core.js getIntentPendingState rule).
function rowsFromTranscriptResume(text, sinceMs, state) {
  wkLap('intent-lock: rowsFromTranscriptResume');
  const st = state || freshState();
  const lines = String(text || '').split('\n');
  for (const ln of lines) scanLineInto(ln, st.scan);
  const owners = st.owners;
  const queries = st.queries;
  const reads = st.reads;
  const queueRows = st.queueRows;
  const refusals = st.refusals;
  const midQueued = st.midQueued;  // key -> enqueue timestamps of mid-turn prompts still waiting for their delivery row
  const searchById = st.searchById;  // tool_use id -> its search query row, so the printed list of its tool_result can be attached
  let lastRealOwnerTs = st.lastRealOwnerTs;
  let compactTs = st.compactTs;
  let turnOpen = st.turnOpen;
  for (const ln of lines) {
    if (!ln.trim()) continue;
    if (!(ln.includes('"user"') || ln.includes('"assistant"') || ln.includes('skill') || ln.includes('queue-operation') || ln.includes('queued_command') || ln.includes('continued from'))) continue;
    let o;
    try { o = JSON.parse(ln); } catch (_) { continue; }
    if (!o || typeof o !== 'object') continue;
    const ts = String(o.timestamp || '');
    if (!tsInWindow(ts, sinceMs)) continue;
    noteKept(st, ts);
    if (o.type === 'queue-operation' && o.operation === 'enqueue' && (typeof o.content === 'string' || Array.isArray(o.content))) {
      const t = oneLine(stripShellModeLines(userText(o.content)));
      if (t && !RELAY_RX.test(t) && !isHarnessNotice(t) && !/<agent-message from=|\[Subagent hand-back\]|<cross-session-message|<task-notification>|Another Claude session sent a message/.test(t)) {
        const qk = ownerKey(t.slice(0, OWNER_CAP));
        queueRows.push({ type: 'queue-operation', operation: 'enqueue', ts, text: t.slice(0, OWNER_CAP) });
        if (turnOpen) { if (!midQueued.has(qk)) midQueued.set(qk, []); midQueued.get(qk).push(ts); }
        else owners.push({ ts, text: t.slice(0, OWNER_CAP), queued: true, enqueued: true, enqueuedTs: ts });
      }
      continue;
    }
    if (o.type === 'user' && Array.isArray(o.message && o.message.content)) attachPrintedTop(o.message.content, searchById);
    if (o.type === 'user' && /"tool_result"/.test(ln) && REFUSAL_ROW_RX.test(ln)) { refusals.push(ts); continue; }
    // A message the owner typed while a turn ran is delivered as a queued_command attachment whose prompt is a string or a list of
    // text parts (kih ROOT 1214a 2026-12-13); a human one is an owner row, a relayed one (isMeta, a peer origin, a hand-back) is not.
    const qc = queuedCommandText(o);
    if (qc !== null) { o = { type: 'user', timestamp: o.timestamp, message: { content: qc } }; }
    if (o.type === 'user' && o.message) {
      const t = ownerLine(stripShellModeLines(userText(o.message.content)));
      if (!t) continue;
      if (COMPACT_RX.test(t)) { compactTs = ts; continue; }
      if (isNonOwnerUserRow(o)) continue;  // metadata, tool results and the Skill body are not the owner's words (after the compaction test)
      if (isHarnessNotice(t)) continue;// harness-injected notice row (nudge, Stop hook feedback, SYSTEM NOTIFICATION): never an owner sentence
      if (RELAY_RX.test(t) || /<agent-message from=|\[Subagent hand-back\]|<cross-session-message|<task-notification>|Another Claude session sent a message|^\[Image: original \d+x\d+/.test(t)) continue;  // relay anywhere in the row, not only the first 400 chars (owner 2026-11-11, item E)
      const own = { ts, text: t.slice(0, OWNER_CAP) };
      const qk = ownerKey(own.text);
      queueRows.push({ type: 'user', ts, text: own.text });
      const waiting = midQueued.get(qk) || [];
      if (waiting.length > 0) { const enqTs = waiting.shift(); owners.push(Object.assign(own, { queued: true, enqueuedTs: enqTs })); }
      else { owners.push(own); turnOpen = false; lastRealOwnerTs = ts; }
      continue;
    }
    if (o.type === 'assistant') turnOpen = true;
    if (o.type === 'assistant' && o.message && Array.isArray(o.message.content)) {
      for (const it of o.message.content) {
        if (!it || it.type !== 'tool_use' || !/^(Bash|PowerShell)$/.test(String(it.name || ''))) continue;
        const cmd = oneLine(it.input && it.input.command);
        if (!cmd) continue;
        const sm = ROW_SEARCH_RX.exec(cmd);
        if (sm) {
          const qo = { ts, query: sm[1].trim().slice(0, QUERY_CAP) };
          queries.push(qo);
          if (it.id) searchById.set(String(it.id), qo);
          continue;
        }
        const rm = ROW_READ_RX.exec(cmd);
        if (rm) reads.push({ ts, id: rm[1] });
      }
    }
  }
  st.lastRealOwnerTs = lastRealOwnerTs;
  st.compactTs = compactTs;
  st.turnOpen = turnOpen;
  return { rows: rowsOf(st), state: st };
}

// The one-shot form, unchanged for every caller: the rows of a whole text.
function rowsFromTranscript(text, sinceMs) {
  wkLap('intent-lock: rowsFromTranscript');
  return rowsFromTranscriptResume(text, sinceMs, freshState()).rows;
}

// The printed top seven of a search's tool_result row go onto that search's query row (read-arm.js). A result of another
// tool, or one with no printed list, leaves the row without a top seven (fail open).
function attachPrintedTop(content, searchById) {
  wkLap('intent-lock: attachPrintedTop');
  for (const it of content) {
    if (!it || it.type !== 'tool_result') continue;
    const id = String(it.tool_use_id || '');
    const qo = searchById.get(id);
    if (!qo) continue;
    qo.top7 = readArm.topSevenOf(readArm.printedText(it.content));
    searchById.delete(id);
  }
}

// Queued prompts: an enqueue row (queued, enqueued) is DELIVERED when a later real user row with the same text arrives; that
// row is dropped once (ps1 queuedOpen) and its enqueue entry is marked delivered. A mid-turn prompt is delivered by its own
// queued row (queued, not enqueued). An enqueue row never delivered stays delivered:false.
function dedupeQueued(list) {
  wkLap('intent-lock: dedupeQueued');
  const open = new Map();
  const out = [];
  for (const o of list) {
    const qk = String(o.text).replace(/\\\|/g, '|').replace(/\s+/g, ' ').trim().slice(0, 1000);
    if (o.queued) {
      const e = { ts: o.ts, text: o.text, enqueued: !!o.enqueued, delivered: !o.enqueued, enqueuedTs: String(o.enqueuedTs || '') };
      if (!open.has(qk)) open.set(qk, []);
      open.get(qk).push(e);
      out.push(e);
    } else {
      const waiting = open.get(qk) || [];
      if (waiting.length > 0) { waiting.shift().delivered = true; continue; }
      out.push({ ts: o.ts, text: o.text, enqueued: false, delivered: true, enqueuedTs: '' });
    }
  }
  return out;
}

// A queued line a passing search already covered (a search after its enqueue time) is not owed again when it re-arrives.
function coveredBySearch(o, queries) {
  wkLap('intent-lock: coveredBySearch');
  if (!o.enqueuedTs) return false;
  const words = core.getV2OwnerWords(o.text);
  if (words.length === 0) return false;
  for (const q of queries || []) {
    if (String(q.ts) <= String(o.enqueuedTs)) continue;
    if (core.testV2SearchLine({ query: String(q.query), ownerWords: words, ownerText: String(o.text), sessionOwnerTexts: [], priorQueries: [], sessionOwnerWords: [] }).Pass) return true;
  }
  return false;
}

// Leading BOILERPLATE lines of an UNLABELED sector brief are conduct, not intent: "First calls: wkappbot skill read ...",
// "First tool calls: ...", "First Bash line: ...", or any line that names a skill read or search. They are dropped from the
// front only, so a real sentence after them is judged (spokesman 1117, npm ROOT: the lock took the first line as the goal).
// A brief that is nothing but boilerplate is returned whole, as before.
const BOILER_LEAD_RX = /^\s*(?:first (?:tool )?calls?\b|first bash\b|read(?: these)? skills?\b|skills? (?:to read|to study|first)\b|skills?\s*:|quotes?\s+(?:to\s+hono(?:u)?r\b|\())|skill read|skill search|^\s*wkappbot skill\b|\bagent-on-load\b|\b(?:haiku|sonnet|opus-self|gpt)-reflection\b/i;
function dropBoilerplateLead(tx) {
  wkLap('intent-lock: dropBoilerplateLead');
  // A boilerplate lead drops its SENTENCE, not the whole line: "First calls: wkappbot skill read a, wkappbot skill read b. Fix ..." keeps "Fix ...".
  let rest = String(tx);
  let dropped = false;
  for (;;) {
    const nl = rest.indexOf('\n');
    const line = nl === -1 ? rest : rest.slice(0, nl);
    const dot = line.indexOf('. ');
    const head = dot > 0 ? line.slice(0, dot) : line;
    if (!BOILER_LEAD_RX.test(head)) break;
    dropped = true;
    if (dot > 0) rest = rest.slice(dot + 2);
    else if (nl === -1) { rest = ''; break; }
    else rest = rest.slice(nl + 1);
  }
  if (!dropped || rest.trim() === '') return tx;
  return rest;
}

// CONDUCT SENTENCES of an unlabeled DISPATCH brief (sector S1, 2026-11-24): "Then wait 240 s ... git log", "Report the
// commit hash", "Do not delegate.", "Write only under .tmp". These tell the sector how to run; they are not what it is for.
// Judged, they locked sleep 240 and git log on the root's own dispatch. Dropped from the front, sentence by sentence; a brief
// that is ONLY conduct has no intent to judge, so the judged text is empty. A labelled Goal/Task brief never reaches this.
const CONDUCT_RX = /^\s*(?:then\s+|next\s+|and\s+)?(?:wait\b|sleep\b|poll\b|repeat\b|git\s+(?:fetch|log|pull|status|diff)\b|run\s+git\b|report\b|do\s+not\b|don't\b|write\s+only\b|print\b|you\s+are\b|first\s*:|address\b)/i;
function dropConductSentences(tx) {
  wkLap('intent-lock: dropConductSentences');
  let rest = String(tx);
  for (;;) {
    if (rest === '') return '';
    const mm = /(?<=\.)\s+|\n/.exec(rest);
    const head = mm ? rest.slice(0, mm.index) : rest;
    const boilerMid = BOILER_LEAD_RX.test(head) && mm && rest.slice(mm.index + mm[0].length).trim() !== '';
    if (!CONDUCT_RX.test(head) && !boilerMid) return rest;
    if (!mm) return '';
    rest = rest.slice(mm.index + mm[0].length);
  }
}

// The sector's intent is its task line only (ps1: the Goal sentence; the Korean labels are built from code points).
function sectorGoal(tx0) {
  wkLap('intent-lock: sectorGoal');
  let tx = String(tx0);
  tx = tx.replace(/\b(goal|task)\s*\([^)\n]{0,200}\)\s*:/i, '$1:');   // a parenthetical label is still a label (seat 1130)
  const koGoal = String.fromCharCode(0xBAA9, 0xD45C) + ':';
  const koFiles = String.fromCharCode(0xD30C, 0xC77C) + ':';
  let gi = tx.toLowerCase().indexOf('goal:');
  if (gi === -1) gi = tx.toLowerCase().indexOf('task:');
  if (gi === -1) gi = tx.indexOf(koGoal);
  if (gi > 0) tx = tx.slice(gi);
  let fi = tx.toLowerCase().indexOf('files:');
  if (fi <= 0) fi = tx.indexOf(koFiles);
  if (fi > 0) tx = tx.slice(0, fi);
  // A brief's REPORT, EXIT, CONSTRAINTS, APPROACH and SPEC lines are conduct, not intent (queue item 5, kih ROOT N 2026-11-07): the text stops at the earliest of them.
  let ci = -1;
  for (const lb of ['report:', 'exit:', 'constraints:', 'approach:', 'spec:']) { const k = tx.toLowerCase().indexOf(lb); if (k > 0 && (ci === -1 || k < ci)) ci = k; }
  if (ci > 0) tx = tx.slice(0, ci);
  const pe = tx.indexOf('.', 5);
  const labeled = tx.toLowerCase().startsWith('goal:') || tx.toLowerCase().startsWith('task:') || tx.startsWith(koGoal);
  if (labeled && pe > 0) tx = tx.slice(0, pe + 1);
  // A brief with NO label is judged on its first sentence, bounded (spokesman 2026-11-12): the whole text made the missing word set
  // move with every search, so coverage never reached 77 percent. Leading boilerplate lines go first (dropBoilerplateLead), then
  // conduct sentences (dropConductSentences); then a newline or the first full stop ends it; 220 characters at most.
  if (!labeled && gi === -1) {
    tx = dropConductSentences(dropBoilerplateLead(tx));
    // Command text in backticks and skill-read lines are conduct, never intent (proto 2026-11-26): removed before the cut.
    { const st = tx.replace(/`[^`]*`/g, ' ').replace(/wkappbot skill (?:read|search)\s+\S+/gi, ' '); if (st.replace(/first calls:?/gi, '').trim() !== '') tx = st; }
    const nl = tx.indexOf('\n');
    const se = /\.(?=\s|$)/g; se.lastIndex = 5;
    const sm = se.exec(tx);
    const cut = [nl, sm ? sm.index + 1 : -1].filter((k) => k > 0);
    if (cut.length) tx = tx.slice(0, Math.min(...cut));
    tx = tx.replace(/\s{2,}/g, ' ').trim();
    if (tx.length > 220) tx = tx.slice(0, 220);
  }
  // The label is a form word, not intent (ROOT F 2026-11-06, Get-WkReflexLockState.ps1): dropped once the cut is made.
  if (tx.toLowerCase().startsWith('goal:') || tx.toLowerCase().startsWith('task:')) tx = tx.slice(5);
  else if (tx.startsWith(koGoal)) tx = tx.slice(koGoal.length);
  return tx;
}

// A LAUNCH BRIEF is the first owner row of a root a spokesman started: a long order text (RULE TWO, owner 2026-11-12), not a sentence the owner
// typed to be searched word by word. Judged whole, its ~300 words need a 77 percent cover that no search can reach, and the lock refused every
// call of the root (kih ROOT 3, 2026-11-12: Bash refused from the first call). So the FIRST owner row, when it is long and reads as a brief,
// is judged on its first sentence, exactly as a sector's brief is (sectorGoal). Later owner rows are never bounded.
const LAUNCH_BRIEF_MIN = 500;
const LAUNCH_BRIEF_RX = /^\s*(?:you are\b|goal:|task:)|launched by|\bspokesman\b|\brule two\b/i;
function boundLaunchBrief(owners) {
  wkLap('intent-lock: boundLaunchBrief');
  const list = Array.isArray(owners) ? owners : [];
  if (!list.length) return list;
  const first = list.slice().sort(byTs)[0];
  const t = String(first.text !== undefined ? first.text : first.Text || '');
  if (t.length < LAUNCH_BRIEF_MIN || !LAUNCH_BRIEF_RX.test(t.slice(0, 600))) return list;
  const head = t.trim().slice(0, 200), goal = sectorGoal(t); return list.map((o) => { const ot = String(o.text !== undefined ? o.text : o.Text || ""); return (o === first || (ot.length >= LAUNCH_BRIEF_MIN && ot.includes(head))) ? Object.assign({}, o, { text: goal }) : o; }); // kih ROOT 1204f 2026-12-04: a second delivery of the same brief (a plain user row re-sent on resume; dedupeQueued folds only queued copies) is bounded too
}

// deriveState: the ps1 gatherer's post-parse logic. input = {owners:[{ts,text}], queries:[{ts,query}], reads:[{ts,id}],
// compactTs, lastStopTs, agentId, sectorPath}. sectorPath is the transcript path a sector is judged by (subagents folder).
// refusals: the ts of each lock refusal row; RepeatCount counts those that came after the newest owner message.
function deriveState(input) {
  wkLap('intent-lock: deriveState');
  const s = input || {};
  const agentId = String(s.agentId || '');
  const isSector = agentId !== '' || /[\\/]subagents[\\/]/i.test(String(s.sectorPath || '')) || String(process.env.wkharness_AGENT_MODEL || process.env.WKHARNESS_AGENT_MODEL || '') !== '' || /^\s*First calls: wkappbot skill read agent-on-load\b/.test(String(((s.owners || [])[0] || {}).text || '')); // seat 1202: an Agent.cmd sector (Agent.ps1 lineage var, or a brief opening with the agent-on-load first-calls line) owes only its Goal
  const owners = (s.owners || []).map((o) => ({ Ts: String(o.ts), Text: String(o.text), Queued: !!o.queued })).sort(byTs);
  // A sector carries ONE intent: the Goal of its first row (the brief). Later user rows of its transcript (re-delivered brief
  // parts, hook text) are never owner words, or the missing set moves with every search and the lock never opens (spokesman 2026-11-14).
  if (isAgentCmdChild(s)) owners.splice(0); else if (isSector && owners.length > 1) owners.splice(1); // owner 2026-12-03 (order 4): an Agent.cmd child never derives owner words from its dispatched brief (agent-child.js)
  const queryRows = (s.queries || []).map((q) => ({ Ts: String(q.ts), Query: String(q.query), Top7: Array.isArray(q.top7) ? q.top7.map(String) : [] })).sort(byTs);
  const reads = (s.reads || []).map((r) => ({ Ts: String(r.ts), Id: String(r.id) }));
  const compactTs = String(s.compactTs || '');
  const lastStopTs = String(s.lastStopTs || '');
  let newestTs = '';
  for (const o of owners) { if (o.Ts > newestTs) newestTs = o.Ts; }
  const repeatCount = (s.refusals || []).map(String).filter((t) => t > newestTs).length;
  const after = queryRows.filter((q) => q.Ts > newestTs);
  const allReads = uniq(reads.map((r) => r.Id));
  const newestReads = uniq(reads.filter((r) => r.Ts > newestTs).map((r) => r.Id));
  const compactReads = compactTs ? uniq(reads.filter((r) => r.Ts > compactTs).map((r) => r.Id)) : allReads;
  let owners3 = owners.slice(-3);
  if (lastStopTs && owners3.length > 1) {
    const nw = owners3[owners3.length - 1];
    owners3 = owners3.slice(0, -1).filter((o) => o.Ts > lastStopTs).concat([nw]);
  }
  if (isSector) owners3 = owners3.map((o) => ({ Ts: o.Ts, Text: sectorGoal(o.Text) }));
  return {
    Owners: owners3,
    NewestTs: newestTs,
    AllReads: allReads,
    NewestReads: newestReads,
    CompactReads: compactReads,
    CompactTs: compactTs,
    CompactFound: compactTs !== '',
    NewestSearched: after.length > 0,
    NewestQuery: after.length ? after[after.length - 1].Query : '',
    Queries: queryRows.map((q) => q.Query),
    AfterQueries: after.map((q) => q.Query),
    QueryRows: queryRows,
    RepeatCount: repeatCount,
  };
}

function onPath(name) {
  wkLap('intent-lock: onPath');
  const dirs = String(process.env.PATH || '').split(path.delimiter).filter((d) => d !== '');
  const names = (process.platform === 'win32') ? [name + '.exe', name + '.cmd', name] : [name];
  for (const d of dirs) {
    for (const n of names) { if (fs.existsSync(path.join(d, n))) return true; }
  }
  return false;
}

// A sector's transcript: <parent dir>/<sid>/subagents/agent-<id>.jsonl first, then a bounded search of the Claude
// projects folder for a file named with the agent id (the ps1 does a recursive search there too).
function findJsonlContaining(dir, needle, depth) {
  wkLap('intent-lock: findJsonlContaining');
  if (depth > 4) return '';
  let ents = [];
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return ''; }
  for (const e of ents) {
    if (e.isFile() && e.name.endsWith('.jsonl') && e.name.toLowerCase().includes(needle)) return path.join(dir, e.name);
  }
  for (const e of ents) {
    if (e.isDirectory()) { const hit = findJsonlContaining(path.join(dir, e.name), needle, depth + 1); if (hit) return hit; }
  }
  return '';
}

// The transcript file a call judges, or null when there is none (no session id, no sector transcript, file missing).
// NEVER THE PARENT'S WORDS (ROOT F 2026-11-06, Get-WkReflexLockState.ps1): a sector's path is its own agent transcript or nothing.
function transcriptPathFor(o) {
  wkLap('intent-lock: transcriptPathFor');
  const jp0 = String(o.jsonlPath || '');
  let sid = '';
  let m = UUID_RX.exec(String(o.sessionId || ''));
  if (m) sid = m[0];
  else { m = UUID_RX.exec(path.basename(jp0, path.extname(jp0))); if (m) sid = m[0]; }
  if (sid.length < 8) return null;
  const agentId = String(o.agentId || '');
  let jp = jp0;
  if (agentId !== '') {
    // A path the caller already resolved to this agent's own transcript is used as is; if no transcript of the sector is found
    // there is nothing honest to judge, so no state is returned rather than the parent's owner rows.
    let own = '';
    if (/[\\/]subagents[\\/]/.test(jp0) && jp0.toLowerCase().includes(agentId.toLowerCase()) && fs.existsSync(jp0)) own = jp0;
    if (!own) {
      const direct = jp0 ? path.join(path.dirname(jp0), sid, 'subagents', 'agent-' + agentId + '.jsonl') : '';
      if (direct && fs.existsSync(direct)) own = direct;
      else {
        const homeDir = process.env.USERPROFILE || process.env.HOME || os.homedir();
        const hit = findJsonlContaining(path.join(homeDir, '.claude', 'projects'), agentId.toLowerCase(), 0);
        if (hit) own = hit;
      }
    }
    if (!own) return null;
    jp = own;
  }
  if (!jp || !fs.existsSync(jp)) return null;
  return jp;
}

// The state of a transcript file, resumed from the file cache when the file only grew since the cache was saved.
// Returns { state, source }: 'hit' (saved state, file unchanged), 'resume' (saved state plus the bytes after its offset),
// 'full' (no usable entry: the whole file was parsed). A saved state is used only when the window has not moved past one of
// its kept lines (minTs >= sinceMs) and the saved prefix still matches (size and first 4 KB). A partial last line (no newline
// yet) is parsed on a copy and is never saved, so it is judged exactly as the one-shot parse judges it.
function fileRowsState(jp, sinceMs) {
  wkLap('intent-lock: fileRowsState');
  const id = tcache.identityOf(jp);
  if (!id) throw new Error('intent-lock: cannot stat transcript');
  const entry = tcache.readEntry(jp);
  let base = null;
  let startAt = 0;
  if (entry && entry.size <= id.size && sinceMs >= entry.sinceMs && entry.offset <= entry.size && tcache.headHashOf(jp, entry.size) === entry.head) {
    const cand = stateFromJson(entry.state);
    if (cand.minTs >= sinceMs) { base = cand; startAt = entry.offset; }
  }
  if (base && entry.mtimeMs === id.mtimeMs && entry.offset === id.size) return { state: base, source: 'hit' };
  const source = base ? 'resume' : 'full';
  if (!base) base = freshState();
  const chunk = tcache.readRange(jp, startAt, id.size);
  const cut = chunk.lastIndexOf('\n');
  const complete = cut === -1 ? '' : chunk.slice(0, cut + 1);
  const frag = cut === -1 ? chunk : chunk.slice(cut + 1);
  rowsFromTranscriptResume(complete, sinceMs, base);
  const snap = stateToJson(base);
  tcache.writeEntry(jp, { size: id.size, mtimeMs: id.mtimeMs, offset: startAt + Buffer.byteLength(complete, 'utf8'), sinceMs, head: tcache.headHashOf(jp, id.size), state: snap });
  if (frag.trim() === '') return { state: base, source };
  const work = stateFromJson(JSON.parse(JSON.stringify(snap)));
  rowsFromTranscriptResume(frag, sinceMs, work);
  return { state: work, source };
}

// The derived state of the lock from rows, the accepted-reply stamp and the sector identity (shared by both read paths).
function buildState(rows, lastAcc, agentId, jp0) {
  wkLap('intent-lock: buildState');
  // Owed owners: a queued line still waiting for its delivery is no demand (dropped), and a delivered queued line that a
  // passing search already covered is not owed again (dropped). Every other owner row stays exactly as before.
  const owed = dedupeQueued(rows.owners).filter((e) => e.delivered && !coveredBySearch(e, rows.queries))
    .map((e) => ({ ts: e.ts, text: e.text }));
  return {
    owners: boundLaunchBrief(owed),
    queries: rows.queries,
    reads: rows.reads,
    compactTs: rows.compactTs,
    queueRows: rows.queueRows,
    turnFirstTs: rows.turnFirstTs,
    refusals: rows.refusals,
    lastStopTs: '',
    lastAcceptedTs: lastAcc,
    agentId,
    sectorPath: jp0,
  };
}

// Live: the rows of ctx.input.transcript_path. Returns null (fail-open at the caller) when the session id or the file is
// missing. lastAcceptedTs is the newest answered assistant reply (core getV2LastAcceptedTs, the F3 rule). The file cache
// answers when it can; when it cannot, the whole file is read as before (lastCacheSource says which one answered).
function stateFromTranscript(opts) {
  wkLap('intent-lock: stateFromTranscript');
  const o = opts || {};
  const jp = transcriptPathFor(o);
  if (jp === null) return null;
  const agentId = String(o.agentId || '');
  const jp0 = String(o.jsonlPath || '');
  const sinceMs = Date.now() - WINDOW_MS;
  try {
    const got = fileRowsState(jp, sinceMs);
    lastCacheSource = got.source;
    return buildState(rowsOf(got.state), got.state.scan.accepted, agentId, jp0);
  } catch (_) {
    lastCacheSource = 'fallback';
    const text = fs.readFileSync(jp, 'utf8');
    return buildState(rowsFromTranscript(text, sinceMs), core.getV2LastAcceptedTs('', text.split('\n')), agentId, jp0);
  }
}

module.exports = { RELAY_RX, stripReminders, rowsFromTranscript, rowsFromTranscriptResume, dedupeQueued, boundLaunchBrief, sectorGoal, deriveState, stateFromTranscript, cacheSource, onPath, oneLine, userText, byTs };
