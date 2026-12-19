'use strict';
// tools/wkjs/guards/pre/study-lock/reads.js -- the LIVE session skill-read set for study-lock: the read half of
// Get-WkSessionSkillReadIds (tools/wkharness-common-skillscore.ps1). The hook payload's transcript_path is read
// incrementally from a byte offset kept in the session ledger. A compaction summary resets the post-compaction reads,
// and the "wkappbot skill read" prose inside a summary is inherited (the ps1 does the same). Shell tool calls only;
// a segment with a pipe does not count (the ps1 rule). Returns null when no transcript is readable (fail open).
const fs = require('fs');
const { wkLap } = require('../../../contract');
const { hippoSessionReadSet } = require('./hippo-reads');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const READ_RE = /wkappbot(?:-core(?:\.exe)?)?\s+skill\s+read\s+(?:--(?:keep|keep-file|budget|since)\s+(?:'[^']*'|"[^"]*"|\S+)\s+|--\S+\s+)*([A-Za-z0-9_.][A-Za-z0-9_.-]*)\b/gi;  // flags before the id are skipped (seat 1127)
const COMPACT_RE = /"isCompactSummary"\s*:\s*true|"compactMetadata"|"type"\s*:\s*"summary"/;
const STATE_FILE = 'study-lock-reads.json';

function readIds(text) {
  wkLap('study-lock: readIds');
  const out = [];
  for (const m of String(text).matchAll(READ_RE)) out.push(m[1]);
  return out;
}

function cmdReadIds(cmd) {
  wkLap('study-lock: cmdReadIds');
  const out = [];
  for (const seg of String(cmd).split(/&&|;|\n/)) {
    if (seg.includes('|')) continue;
    for (const id of readIds(seg)) out.push(id);
  }
  return out;
}

// Folds the new transcript text into the state: summary reads are inherited, a compaction clears the post set.
function consume(st, text) {
  wkLap('study-lock: consume');
  const inherited = new Set(st.inherited);
  const post = new Set(st.post);
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    if (COMPACT_RE.test(line)) {
      for (const id of readIds(line)) inherited.add(id);
      post.clear();
      continue;
    }
    if (!line.includes('"tool_use"')) continue;
    let j = null;
    try { j = JSON.parse(line); } catch { continue; }
    const content = j && j.message && Array.isArray(j.message.content) ? j.message.content : [];
    for (const b of content) {
      if (!b || b.type !== 'tool_use' || !SHELL_TOOLS.includes(b.name)) continue;
      const cmd = b.input && typeof b.input.command === 'string' ? b.input.command : '';
      for (const id of cmdReadIds(cmd)) post.add(id);
    }
  }
  st.inherited = [...inherited];
  st.post = [...post];
  return st;
}

function readRange(file, start, end) {
  wkLap('study-lock: readRange');
  const fd = fs.openSync(file, 'r');
  try {
    const buf = Buffer.alloc(end - start);
    const n = fs.readSync(fd, buf, 0, buf.length, start);
    return buf.subarray(0, n);
  } finally {
    fs.closeSync(fd);
  }
}

// The lowercase set of skill ids read this session (post-compaction), or null when the transcript is unavailable.
function jsonlReadSet(ctx) {
  wkLap('study-lock: jsonlReadSet');
  const tp = String((ctx.input && ctx.input.transcript_path) || '');
  if (!tp) return null;
  let size = 0;
  try { size = fs.statSync(tp).size; } catch { return null; }
  const led = ctx.ledger(ctx.sid);
  let st = led.readJson(STATE_FILE, null);
  if (!st || typeof st.offset !== 'number' || st.offset > size) st = { offset: 0, inherited: [], post: [] };
  if (size > st.offset) {
    let chunk = null;
    try { chunk = readRange(tp, st.offset, size); } catch { return null; }
    const nl = chunk.lastIndexOf(10);
    if (nl >= 0) {
      st = consume(st, chunk.subarray(0, nl + 1).toString('utf8'));
      st.offset += nl + 1;
      led.write(STATE_FILE, st);
    }
  }
  return new Set([...st.inherited, ...st.post].map((x) => String(x).toLowerCase()));
}

// hippo-first, jsonl-merged (owner 2026-11-12): the wkhippo rows answer first, and the jsonl body is merged in because the
// per-session rows lag the transcript by minutes (measured: a read made at 04:49 was absent from the rows at 04:41-04:45).
// A null hippo answer returns the jsonl body alone, as before.
function sessionReadSet(ctx) {
  wkLap('study-lock: sessionReadSet');
  const hippo = hippoSessionReadSet(ctx);
  const jsonl = jsonlReadSet(ctx);
  if (hippo === null) return jsonl;
  if (jsonl === null) return hippo;
  return new Set([...hippo, ...jsonl]);
}

module.exports = { sessionReadSet, consume, cmdReadIds, readIds };
