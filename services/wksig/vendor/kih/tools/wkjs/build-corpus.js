#!/usr/bin/env node
'use strict';
// tools/wkjs/build-corpus.js -- builds the parity corpus tools/wkjs/corpus/<tag>.jsonl FROM the reflex history
// (history/**/*.jsonl, the original Claude Code transcript lines every seat pushes to main).
//   node tools/wkjs/build-corpus.js [--history DIR] [--out DIR] [--tag TAG ...] [--max N] [--near K] [--list]
//                                   [--pool N --tools Bash,Edit,Write]
// Each REFUSED tool call (a tool_result is_error whose text is a PreToolUse hook refusal "[tag] ...") becomes a case
// expecting deny under that tag; the allowed calls of the SAME tool within K calls of it in the same transcript become
// cases expecting allow. Cases are deduplicated by tool name + input. Synthetic rows a guard author appends by hand
// (field "synthetic": true) and every row's "expect" refreshed by parity.js --refresh-expect are KEPT across rebuilds.
// --list prints the per-tag refusal counts only (the measured frequency the port order follows).
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { wkLap } = require('./contract');

const REFUSAL_RE = /^(?:PreToolUse:\w+ hook error: (?:\[[^\]]*\]: |\.\.\. )?)?\[([A-Za-z0-9:_-]+)\]/;

function parseArgs(argv) {
  wkLap('build-corpus: parseArgs');
  const repo = path.resolve(__dirname, '..', '..');
  const a = { history: path.join(repo, 'history'), out: path.join(__dirname, 'corpus'), tags: [], max: 400, near: 3, list: false, pool: 0, tools: ['Bash', 'Edit', 'Write'] };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--history') a.history = path.resolve(argv[++i]);
    else if (k === '--out') a.out = path.resolve(argv[++i]);
    else if (k === '--tag') a.tags.push(argv[++i]);
    else if (k === '--max') a.max = Number(argv[++i]) || a.max;
    else if (k === '--near') a.near = Number(argv[++i]) || a.near;
    else if (k === '--list') a.list = true;
    else if (k === '--pool') a.pool = Number(argv[++i]) || 0;
    else if (k === '--tools') a.tools = String(argv[++i] || '').split(',').filter(Boolean);
  }
  return a;
}

function walk(dir, out = []) {
  wkLap('build-corpus: walk');
  let ents = [];
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch { return out; }
  for (const e of ents) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, out);
    else if (e.name.endsWith('.jsonl') && e.name !== 'timeline.jsonl') out.push(p);
  }
  return out;
}

function resultText(b) {
  wkLap('build-corpus: resultText');
  if (typeof b.content === 'string') return b.content;
  if (Array.isArray(b.content)) return b.content.map((x) => (x && x.text) || '').join('');
  return '';
}

// The primary tag of a refusal, with the heart-v2 sub-module when it names one ("[heart-v2] block by 'knowledge'").
function refusalTag(text) {
  wkLap('build-corpus: refusalTag');
  const m = String(text || '').match(REFUSAL_RE);
  if (!m) return null;
  let tag = m[1].toLowerCase();
  if (tag === 'harness:warn' || tag === 'command' || tag === 'wkjs') return null;
  if (tag.startsWith('emergency9:')) tag = 'emergency9';
  const sub = String(text).match(/\[heart-v2\] block(?:ed)? by '([a-z0-9-]+)'/);
  return { tag, sub: sub ? sub[1] : '' };
}

function caseKey(tool, input) {
  wkLap('build-corpus: caseKey');
  return crypto.createHash('sha1').update(tool + '\0' + JSON.stringify(input || {})).digest('hex').slice(0, 12);
}

// Every tool call of one transcript in order: {tool, input, cwd, sid, agent, ts, refusal:{tag,sub}|null, line}.
function callsOf(file, repo) {
  wkLap('build-corpus: callsOf');
  const calls = [];
  const byId = new Map();
  let lines;
  try { lines = fs.readFileSync(file, 'utf8').split('\n'); } catch { return calls; }
  for (let i = 0; i < lines.length; i++) {
    const ln = lines[i];
    if (!ln || ln.indexOf('"tool_') === -1) continue;
    let j;
    try { j = JSON.parse(ln); } catch { continue; }
    const c = j && j.message && j.message.content;
    if (!Array.isArray(c)) continue;
    for (const b of c) {
      if (!b || typeof b !== 'object') continue;
      if (b.type === 'tool_use' && b.id) {
        const call = { tool: String(b.name || ''), input: b.input || {}, cwd: String(j.cwd || ''), sid: String(j.sessionId || ''), agent: String(j.agentId || ''), ts: String(j.timestamp || ''), refusal: null, done: false, src: path.relative(repo, file).split(path.sep).join('/') + '#L' + (i + 1) };
        byId.set(b.id, call);
        calls.push(call);
      } else if (b.type === 'tool_result' && b.tool_use_id && byId.has(b.tool_use_id)) {
        const call = byId.get(b.tool_use_id);
        if (call.done) continue;
        call.done = true;
        if (b.is_error) { call.refusal = refusalTag(resultText(b)); call.error = !call.refusal; }
      }
    }
  }
  return calls.filter((x) => x.done);
}

function loadExisting(file) {
  wkLap('build-corpus: loadExisting');
  const keep = [];
  const expect = new Map();
  try {
    for (const ln of fs.readFileSync(file, 'utf8').split('\n')) {
      if (!ln.trim()) continue;
      try {
        const r = JSON.parse(ln);
        if (r.synthetic) keep.push(r);
        else if (r.key && r.refreshed) expect.set(r.key, r);
      } catch {}
    }
  } catch {}
  return { keep, expect };
}

function main() {
  wkLap('build-corpus: main');
  const a = parseArgs(process.argv.slice(2));
  const repo = path.resolve(__dirname, '..', '..');
  const files = walk(a.history);
  const counts = {};
  const deny = {};
  const allow = {};
  for (const f of files) {
    const calls = callsOf(f, repo);
    for (let i = 0; i < calls.length; i++) {
      const c = calls[i];
      if (!c.refusal) continue;
      const tag = c.refusal.tag;
      counts[tag] = (counts[tag] || 0) + 1;
      (deny[tag] = deny[tag] || []).push(c);
      for (let k = Math.max(0, i - a.near); k <= Math.min(calls.length - 1, i + a.near); k++) {
        const n = calls[k];
        if (k !== i && !n.refusal && !n.error && n.tool === c.tool) (allow[tag] = allow[tag] || []).push(n);
      }
    }
  }
  const tags = Object.keys(counts).sort((x, y) => counts[y] - counts[x]);
  for (const t of a.tags) if (!tags.includes(t)) tags.push(t);
  const pooled = [];
  if (a.pool > 0) {
    const seenPool = new Set();
    for (const f of files) for (const c of callsOf(f, repo)) {
      if (c.refusal || c.error) continue;
      c.key = caseKey(c.tool, c.input);
      if (!seenPool.has(c.key)) { seenPool.add(c.key); pooled.push(c); }
    }
  }
  if (a.list) {
    for (const t of tags) process.stdout.write(`${counts[t]} ${t}\n`);
    process.stdout.write(`FILES ${files.length}\n`);
    return 0;
  }
  fs.mkdirSync(a.out, { recursive: true });
  for (const tag of tags) {
    if (a.tags.length && !a.tags.includes(tag)) continue;
    const out = path.join(a.out, tag.replace(/[^a-z0-9-]/g, '_') + '.jsonl');
    const { keep, expect } = loadExisting(out);
    const seen = new Set();
    const rows = [];
    let n = 0;
    const add = (c, exp) => {
      const key = caseKey(c.tool, c.input);
      if (seen.has(key) || rows.length >= a.max) return;
      seen.add(key);
      const prev = expect.get(key);
      rows.push({ id: `${tag}-${String(++n).padStart(4, '0')}`, key, tag, expect: prev ? prev.expect : exp, recorded: exp, ...(prev ? { refreshed: prev.refreshed } : {}), ...(c.refusal && c.refusal.sub ? { sub: c.refusal.sub } : {}), tool_name: c.tool, tool_input: c.input, cwd: c.cwd, subagent: !!c.agent, src: c.src });
    };
    for (const c of deny[tag] || []) add(c, 'deny');
    for (const c of allow[tag] || []) add(c, 'allow');
    // THE POOL: history holds few real refusals per guard (most "[tag]" hits are quotes), so a deterministic sample of
    // other recorded calls of the guard's tools joins as expect "unknown"; parity.js --refresh-expect labels each one
    // with TODAY's ps1 verdict, and an unlabelled row is never counted.
    if (a.pool > 0) {
      const pool = pooled.filter((c) => a.tools.includes(c.tool)).sort((x, y) => (x.key < y.key ? -1 : 1));
      for (const c of pool) { if (rows.length >= a.max) break; add(c, 'unknown'); }
    }
    for (const r of keep) { if (!seen.has(r.key || r.id)) { seen.add(r.key || r.id); rows.push(r); } }
    fs.writeFileSync(out, rows.map((r) => JSON.stringify(r)).join('\n') + (rows.length ? '\n' : ''));
    process.stdout.write(`CORPUS ${tag} ${rows.length} (${rows.filter((r) => r.expect === 'deny').length} deny) -> ${path.relative(repo, out)}\n`);
  }
  return 0;
}

if (require.main === module) process.exitCode = main();
module.exports = { refusalTag, callsOf, caseKey, walk };
