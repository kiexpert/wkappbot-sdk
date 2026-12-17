'use strict';
// tools/wkjs/guards/post/token-waste-like.js -- token-waste forced-like debt (owner 2026-11-19, relayed 13:20Z).
// When one assistant tool call's new tokens (input + cache_creation + output) reach the EXISTING detector constant
// HEAVY in bin/wkhippo-lib/wkhippo_reflex_tokens.py, the post hook raises ONE forced-like debt on SKILL_ID.
// Paid by a `wkappbot skill edit SKILL_ID --like ... --why ...` whose --why names the tool or a waste word,
// or by any `wkappbot skill edit <id> --find ... --replace ...` (a heal). Heavy arm only: no byte rule,
// no refusal-count rule, a blocked call alone raises nothing. Every function fails open (no throw).

const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract.js');

const SKILL_ID = 'skill-readability-optimization-and-healing';
const WASTE_WORDS = ['waste', 'token', 'tokens', 'heavy'];

function escapeRe(s) {
  wkLap('token-waste-like: escapeRe');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function num(v) {
  wkLap('token-waste-like: num');
  if (v === null || v === undefined || v === '') return 0;
  const n = Number(v);
  return Number.isFinite(n) ? n : 0;
}

function heavyConst(repoRoot) {
  wkLap('token-waste-like: heavyConst');
  try {
    if (typeof repoRoot !== 'string' || repoRoot === '') return null;
    const file = path.join(repoRoot, 'bin', 'wkhippo-lib', 'wkhippo_reflex_tokens.py');
    const text = fs.readFileSync(file, 'utf8');
    const m = /^HEAVY\s*=\s*(\d+)/m.exec(text);
    return m ? parseInt(m[1], 10) : null;
  } catch (_) {
    return null;
  }
}

function newTokens(entry) {
  wkLap('token-waste-like: newTokens');
  try {
    if (!entry || typeof entry !== 'object' || entry.type !== 'assistant') return null;
    const msg = entry.message;
    if (!msg || typeof msg !== 'object') return null;
    const content = Array.isArray(msg.content) ? msg.content : [];
    if (!content.some((b) => b && b.type === 'tool_use')) return null;
    const u = msg.usage && typeof msg.usage === 'object' ? msg.usage : {};
    return num(u.input_tokens) + num(u.cache_creation_input_tokens) + num(u.output_tokens);
  } catch (_) {
    return null;
  }
}

function debtFor(entry, opts) {
  wkLap('token-waste-like: debtFor');
  try {
    const o = opts || {};
    const heavy = o.heavy;
    if (typeof heavy !== 'number' || !Number.isFinite(heavy)) return null;
    const n = newTokens(entry);
    if (n === null || n < heavy) return null;
    const msg = entry.message;
    const id = msg.id === undefined || msg.id === null ? '' : String(msg.id);
    if (id !== '' && o.seen instanceof Set) {
      if (o.seen.has(id)) return null;
      o.seen.add(id);
    }
    const names = msg.content.filter((b) => b && b.type === 'tool_use').map((b) => String(b.name || ''));
    return { skill: SKILL_ID, tool: names.join('+'), newTokens: n, id };
  } catch (_) {
    return null;
  }
}

function extractWhy(cmd) {
  wkLap('token-waste-like: extractWhy');
  let m = /--why\s+"([^"]*)"/.exec(cmd);
  if (m) return m[1];
  m = /--why\s+'([^']*)'/.exec(cmd);
  if (m) return m[1];
  m = /--why\s+(\S+)/.exec(cmd);
  return m ? m[1] : '';
}

function isPaid(debt, rows) {
  wkLap('token-waste-like: isPaid');
  try {
    if (!debt || typeof debt !== 'object') return false;
    const skill = String(debt.skill || SKILL_ID);
    if (skill === '') return false;
    const toolParts = String(debt.tool || '').split('+').filter((p) => p !== '');
    const skillRe = new RegExp('wkappbot\\s+skill\\s+edit\\s+' + escapeRe(skill) + '(?![\\w.-])', 'i');
    const anyIdRe = /wkappbot\s+skill\s+edit\s+\S+/i;
    const list = Array.isArray(rows) ? rows : [];
    for (const row of list) {
      if (!row || row.type !== 'assistant' || !row.message || !Array.isArray(row.message.content)) continue;
      for (const block of row.message.content) {
        if (!block || block.type !== 'tool_use' || block.name !== 'Bash') continue;
        const cmd = block.input && typeof block.input.command === 'string' ? block.input.command : '';
        if (cmd === '') continue;
        if (anyIdRe.test(cmd) && /--find/.test(cmd) && /--replace/.test(cmd)) return true;
        if (skillRe.test(cmd) && /--like/.test(cmd) && /--why/.test(cmd)) {
          const why = extractWhy(cmd);
          const whyLower = why.toLowerCase();
          for (const p of toolParts) {
            if (whyLower.includes(p.toLowerCase())) return true;
          }
          for (const w of WASTE_WORDS) {
            if (new RegExp('\\b' + w + '\\b', 'i').test(why)) return true;
          }
        }
      }
    }
    return false;
  } catch (_) {
    return false;
  }
}

// ---- post guard: one advice line, no ledger on disk --------------------------------------------------------------
// The token-waste line is printed once per assistant message id per session. The set lives in process memory only:
// every hook call is a new process, so across calls the line can repeat; the dedupe the spec needs is within one call.
const SEEN = new Map(); // sid -> Set(message id)
const TAIL_BYTES = 256 * 1024;

function readTailText(file) {
  wkLap('token-waste-like: readTailText');
  const fd = fs.openSync(file, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    const n = Math.min(TAIL_BYTES, size);
    const buf = Buffer.alloc(n);
    let got = 0;
    while (got < n) {
      const r = fs.readSync(fd, buf, got, n - got, size - n + got);
      if (r <= 0) break;
      got += r;
    }
    return buf.subarray(0, got).toString('utf8');
  } finally {
    fs.closeSync(fd);
  }
}

function issuingEntry(text, toolUseId) {
  wkLap('token-waste-like: issuingEntry');
  const lines = String(text || '').split('\n');
  for (let i = lines.length - 1; i >= 0; i--) {
    const s = lines[i].trim();
    if (!s || s.indexOf(toolUseId) < 0) continue; // cheap prefilter before any JSON parse
    let e = null;
    try { e = JSON.parse(s); } catch (_) { continue; }
    if (e && e.type === 'assistant' && e.message && Array.isArray(e.message.content)
      && e.message.content.some((b) => b && b.type === 'tool_use' && b.id === toolUseId)) return e;
  }
  return null;
}

function seenBefore(sid, id) {
  wkLap('token-waste-like: seenBefore');
  if (id === '') return false;
  let set = SEEN.get(sid);
  if (!set) { set = new Set(); SEEN.set(sid, set); }
  if (set.has(id)) return true;
  set.add(id);
  return false;
}

function adviceLine(entry, n, toolUseId) {
  wkLap('token-waste-like: adviceLine');
  const tool = entry.message.content.find((b) => b && b.type === 'tool_use' && b.id === toolUseId);
  const name = tool && tool.name ? String(tool.name) : 'tool';
  return `[token-waste] ${name} new=${n} -> wkappbot skill read ${SKILL_ID}`;
}

function check(ctx) {
  wkLap('token-waste-like: check');
  try {
    const input = ctx && ctx.input && typeof ctx.input === 'object' ? ctx.input : {};
    const toolUseId = typeof input.tool_use_id === 'string' ? input.tool_use_id : '';
    const tp = typeof input.transcript_path === 'string' ? input.transcript_path : '';
    if (toolUseId === '' || tp === '') return { verdict: 'allow', text: '' };
    const heavy = heavyConst(ctx.repoRoot);
    if (heavy === null) return { verdict: 'allow', text: '' };
    const entry = issuingEntry(readTailText(tp), toolUseId);
    if (!entry) return { verdict: 'allow', text: '' };
    const n = newTokens(entry);
    if (n === null || n < heavy) return { verdict: 'allow', text: '' };
    const id = entry.message.id === undefined || entry.message.id === null ? '' : String(entry.message.id);
    if (seenBefore(String(ctx.sid || ''), id)) return { verdict: 'allow', text: '' };
    return { verdict: 'context', text: adviceLine(entry, n, toolUseId) };
  } catch (_) {
    return { verdict: 'allow', text: '' };
  }
}

module.exports = {
  name: 'token-waste-like',
  event: 'post',
  tag: 'token-waste-like',
  order: 41,
  check,
  heavyConst, newTokens, debtFor, isPaid, SKILL_ID,
};
