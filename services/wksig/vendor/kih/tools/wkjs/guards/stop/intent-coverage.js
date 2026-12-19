'use strict';
// wkappbot skill read intent-lock  # Usage: the Stop coverage verdict this module ports (owner order 2026-11-13: PowerShell/Python to JS)
// wkappbot skill read proto-to-live-wiring  # Impl: one module, ps1/py stays as the fallback until parity is proven on every leg
// wkappbot skill read harness-stop-guard  # Task: intent-coverage.selftest.js and intent-coverage-parity.js against stop_intent_coverage.py
// tools/wkjs/guards/stop/intent-coverage.js -- JS twin of tools/wkharness-claude-stop/stop_intent_coverage.py (verdict_both and its helpers).
// The final reply must carry at least 77 percent of the intent tokens that passed the intent lock (E2: last-3-prompt window AND since the last
// accepted stop). A token is one chain of an unrefused `wkappbot skill search` line, original=corrected=synonym=english; a keyword (the chain's
// first slot) is covered when any slot AFTER the first (corrected, strengthened, english) of any of its chains appears in the reply prose (hyphens
// also read as spaces). The raw original never covers on its own (owner 2026-11-14). Evidence lines (starting with "wkappbot ") never count.
// Fail-open: a throw returns {pass:true,error}. Zero dependencies.
// Differences from the python twin are listed in DIVERGENCE below and proven by intent-coverage-parity.js, never assumed.
const fs = require('fs');
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) { /* standalone */ }

const NEED = 0.77;
// Korean spacing key (proto ko-spacing.js, inlined: a promotion file never loads a proto). Spacing and hyphens never change a match.
function normKo(s) {
  wkLap('intent-coverage: normKo');
  return String(s === null || s === undefined ? '' : s).toLowerCase().replace(/[\s\-_]+/g, '');
}
function koIn(slot, text) {
  wkLap('intent-coverage: koIn');
  const k = normKo(slot); return k.length > 0 && normKo(text).includes(k);
}
const SEARCH_RE = /^\s*wkappbot(?:-core)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+search\s+([^\n;&|<>]+)/;
const REFUSED_MARK = '[intent-lock]';
const STOP_FEEDBACK = 'Stop hook feedback';
// python str.splitlines() boundaries, built from char codes so no raw line separator ever sits in the source
const LINE_SPLIT = new RegExp('\\r\\n|[\\n\\r\\v\\f\\x1c\\x1d\\x1e\\x85' + String.fromCharCode(0x2028, 0x2029) + ']');
const RELAY_PREFIXES = ['<cross-session-message', '<task-notification', '[SYSTEM NOTIFICATION', '[MESSAGE FROM NON-USER SOURCE',
  'Another Claude session sent a message', '<agent-message', '[Subagent hand-back]', '<system-reminder', 'Stop hook feedback:', 'Stop hook blocking error',
  'This session is being continued', "This session's worker process was restarted"];
// (2026-11-16 seat 1116: a compaction summary may open with one self-closing preamble tag)
const COMPACT_RX = /^(?:<[a-z][a-z-]{0,60}\/>[^<]{0,400}?)?This session is being continued from a previous conversation/;
const STOP_WORDS = new Set(['the', 'a', 'an', 'and', 'or', 'its', 'it', 'of', 'to', 'in', 'on', 'for', 'with', 'how', 'you',
  'your', 'is', 'are', 'be', 'this', 'that', 'by', 'as', 'at']);
const DUMP_MIN = 5;
const CRAM_MAX = 2;

// Python repr of a JSON value (python str() of a dict or list), so the 800-char refusal window and the text joins see the same characters.
function pyRepr(v) {
  wkLap('intent-coverage: pyRepr');
  if (v === null || v === undefined) return 'None';
  if (v === true) return 'True';
  if (v === false) return 'False';
  if (typeof v === 'number') return Number.isInteger(v) ? String(v) : String(v);
  if (typeof v === 'string') {
    const q = (v.includes("'") && !v.includes('"')) ? '"' : "'";
    let s = '';
    for (const ch of v) {
      if (ch === '\\') s += '\\\\';
      else if (ch === q) s += '\\' + q;
      else if (ch === '\n') s += '\\n';
      else if (ch === '\r') s += '\\r';
      else if (ch === '\t') s += '\\t';
      else s += ch;
    }
    return q + s + q;
  }
  if (Array.isArray(v)) return '[' + v.map(pyRepr).join(', ') + ']';
  return '{' + Object.keys(v).map((k) => pyRepr(k) + ': ' + pyRepr(v[k])).join(', ') + '}';
}
function pyStr(v) {
  wkLap('intent-coverage: pyStr');
  return typeof v === 'string' ? v : pyRepr(v);
}
function truthy(v) {
  wkLap('intent-coverage: truthy');
  if (v === null || v === undefined || v === false || v === 0 || v === '') return false;
  if (Array.isArray(v)) return v.length > 0;
  if (typeof v === 'object') return Object.keys(v).length > 0;
  return true;
}
function isObj(v) {
  wkLap('intent-coverage: isObj');
  return v !== null && typeof v === 'object' && !Array.isArray(v);
}

function textOf(content) {
  wkLap('intent-coverage: textOf');
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content.map((c) => {
      if (!isObj(c)) return '';
      const t = truthy(c.text) ? c.text : (truthy(c.content) ? c.content : '');
      return pyStr(t);
    }).join(' ');
  }
  return '';
}

function msgContent(e) {
  wkLap('intent-coverage: msgContent');
  const m = isObj(e) && truthy(e.message) ? e.message : {};
  return isObj(m) ? m.content : undefined;
}

function isRelayRow(row) {
  wkLap('intent-coverage: isRelayRow');
  let txt;
  if (isObj(row)) {
    if (isObj(row.origin) && row.origin.kind === 'peer') return true;
    txt = textOf(msgContent(row));
  } else {
    txt = String(truthy(row) ? row : '');
  }
  const t = txt.trimStart();
  // (2026-11-16 seat 1116: a compaction summary may open with one self-closing preamble tag)
  return RELAY_PREFIXES.some((p) => t.startsWith(p)) || COMPACT_RX.test(t);
}

function hasToolResult(c) {
  wkLap('intent-coverage: hasToolResult');
  return Array.isArray(c) && c.some((b) => isObj(b) && b.type === 'tool_result');
}

function passedChainOwners(entries, reset) {
  wkLap('intent-coverage: passedChainOwners');
  const doReset = reset === undefined ? true : reset;
  const uses = new Map();
  let chains = [];
  let lastFinal = false;
  let relayNow = false;
  let ownerNo = 0;
  const texts = [];
  for (const e of entries) {
    if (!isObj(e)) continue;
    const t = e.type;
    const c = msgContent(e);
    if (t === 'assistant' && Array.isArray(c)) {
      let hasTool = false; let hasText = false;
      for (const b of c) {
        if (!isObj(b)) continue;
        if (b.type === 'tool_use') {
          hasTool = true;
          const inp = isObj(b.input) ? b.input : {};
          const m = SEARCH_RE.exec(pyStr(truthy(inp.command) ? inp.command : ''));
          if (m) uses.set(b.id, [m[1], relayNow, ownerNo]);
        } else if (b.type === 'text' && pyStr(truthy(b.text) ? b.text : '').trim()) {
          hasText = true;
        }
      }
      if (hasTool) lastFinal = false; else if (hasText) lastFinal = true;
    } else if (t === 'user') {
      if (hasToolResult(c)) {
        for (const b of c) {
          if (isObj(b) && b.type === 'tool_result' && uses.has(b.tool_use_id)) {
            const [q, rel, on] = uses.get(b.tool_use_id); uses.delete(b.tool_use_id);
            if (!rel && !textOf(b.content).slice(0, 800).includes(REFUSED_MARK)) {
              for (const tok of q.split(/\s+/).filter(Boolean).map((x) => x.replace(/^["']+|["']+$/g, ''))) if (tok.includes('=')) chains.push([tok, on]);
            }
          }
        }
        continue;
      }
      const txt = textOf(c).trimStart();
      if (txt.startsWith(STOP_FEEDBACK)) { lastFinal = false; continue; }
      relayNow = isRelayRow(e);
      if (!relayNow && txt) { ownerNo += 1; texts.push(txt.toLowerCase()); }
      if (doReset && lastFinal && txt) chains = [];
      lastFinal = false;
    }
  }
  const seen = new Set(); const out = [];
  for (const [ch, on] of chains) {
    if (seen.has(ch)) continue;
    seen.add(ch);
    const w = ch.split('=')[0].toLowerCase().split('-').filter(Boolean);
    let owner = on;
    for (let i = 0; i < texts.length; i++) { if (w.length && (w.every((p) => texts[i].includes(p)) || koIn(w.join(''), texts[i]))) { owner = i + 1; break; } }
    out.push([ch, owner]);
  }
  return out;
}

function passedChains(entries, reset) {
  wkLap('intent-coverage: passedChains');
  return passedChainOwners(entries, reset).map((x) => x[0]);
}

function prose(reply) {
  wkLap('intent-coverage: prose');
  return String(reply).split(LINE_SPLIT).filter((l) => !l.trim().startsWith('wkappbot ')).join('\n');
}
// Owner 2026-11-15 (item 7): a joined Korean word of 6 or more syllables starts its own chain and is never paired, so the keyword stops before it.
function longKo(piece) {
  wkLap('intent-coverage: longKo');
  return (String(piece).match(/[가-힣]/g) || []).length >= 6;
}
function keyword(ch) {
  wkLap('intent-coverage: keyword');
  const parts = ch.split('=')[0].trim().toLowerCase().split('-');
  const head = [];
  for (let i = 0; i < parts.length; i++) {
    if (longKo(parts[i])) { if (i === 0) return parts[0]; break; }
    head.push(parts[i]);
  }
  return head.join('-');
}

// The members of every tag on a printed "Tags   : a,  b=c,  d" line: split on the comma, then on '='. A tag the tag gate accepts is
// CORRECTED=ENGLISH, so both halves are members; a plain tag is one member.
function tagMembers(text) {
  wkLap('intent-coverage: tagMembers');
  const out = new Set();
  const m = /^[ \t]*Tags[ \t]*:[ \t]*(.*)$/m.exec(String(text === null || text === undefined ? '' : text));
  if (!m) return out;
  for (const t of m[1].split(',')) for (const mem of t.split('=')) { const s = mem.trim().toLowerCase(); if (s) out.add(s); }
  return out;
}

const SKILL_READ_RE = /^\s*(?:[\w./\\-]*[\\/])?wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+read\s/i;

// chain -> the tag members of every `skill read` whose result came AFTER the unrefused search that produced that chain.
// OWNER REPRO 2026-11-13 (spokesman, session 70b18069): the search passed the lock, the governing skill was tagged with exactly the two-slot
// CORRECTED=ENGLISH tags, the reads printed those tags, and the stop lint still said cov=0, because coverage looked only at the reply prose.
// The pre-hook counts the same tags toward the same chains (testV2TagCover), so the two gates disagreed on one fact. A read BEFORE the search,
// a read that prints no matching tag, and a typo ORIGINAL (the first slot, which the tag gate refuses in a tag) never cover anything.
function chainTagMap(entries) {
  wkLap('intent-coverage: chainTagMap');
  const searches = new Map(); const reads = new Map(); const chainIdx = new Map(); const readTags = [];
  let relayNow = false;
  entries.forEach((e, i) => {
    if (!isObj(e)) return;
    const c = msgContent(e);
    if (e.type === 'assistant' && Array.isArray(c)) {
      for (const b of c) {
        if (!isObj(b) || b.type !== 'tool_use') continue;
        const inp = isObj(b.input) ? b.input : {};
        const cmd = pyStr(truthy(inp.command) ? inp.command : '');
        const m = SEARCH_RE.exec(cmd);
        if (m) searches.set(b.id, [m[1], relayNow]);
        else if (SKILL_READ_RE.test(cmd)) reads.set(b.id, true);
      }
    } else if (e.type === 'user') {
      if (hasToolResult(c)) {
        for (const b of c) {
          if (!isObj(b) || b.type !== 'tool_result') continue;
          if (searches.has(b.tool_use_id)) {
            const [q, rel] = searches.get(b.tool_use_id); searches.delete(b.tool_use_id);
            if (!rel && !textOf(b.content).slice(0, 800).includes(REFUSED_MARK)) for (const tok of q.split(/\s+/).filter(Boolean).map((x) => x.replace(/^["']+|["']+$/g, ''))) if (tok.includes('=') && !chainIdx.has(tok)) chainIdx.set(tok, i);
          } else if (reads.has(b.tool_use_id)) {
            reads.delete(b.tool_use_id);
            const mem = tagMembers(textOf(b.content));
            if (mem.size) readTags.push([i, mem]);
          }
        }
        return;
      }
      if (!textOf(c).trimStart().startsWith(STOP_FEEDBACK)) relayNow = isRelayRow(e);
    }
  });
  const out = new Map();
  for (const [ch, idx] of chainIdx) {
    const u = new Set();
    for (const [ri, mem] of readTags) if (ri > idx) for (const s of mem) u.add(s);
    if (u.size) out.set(ch, u);
  }
  return out;
}

function tagCovered(chs, tagMap) {
  wkLap('intent-coverage: tagCovered');
  if (!tagMap) return false;
  return chs.some((ch) => {
    const mem = tagMap.get(ch);
    return !!mem && ch.split('=').slice(1).some((s) => s && mem.has(s.toLowerCase()));
  });
}

// Groups the chains by keyword (function words out) and returns [keyword, chains] pairs in first-seen order.
function groupByKeyword(chains) {
  wkLap('intent-coverage: groupByKeyword');
  const groups = new Map();
  for (const ch of chains) {
    const k = keyword(ch);
    if (!k || STOP_WORDS.has(k)) continue;
    if (!groups.has(k)) groups.set(k, []);
    groups.get(k).push(ch);
  }
  return groups;
}

// A keyword is covered by any slot AFTER the first (corrected, strengthened, english) of any of its chains; the raw original never counts alone.
function coverage(chains, reply, tagMap) {
  wkLap('intent-coverage: coverage');
  const body = prose(reply).toLowerCase();
  const bodySp = body.split('-').join(' ');
  const groups = groupByKeyword(chains);
  let covered = 0; const missing = [];
  for (const [, chs] of groups) {
    const slots = [];
    for (const ch of chs) for (const s of ch.split('=').slice(2)) if (s) slots.push(s.toLowerCase());
    if (slots.some((s) => body.includes(s) || bodySp.includes(s.split('-').join(' ')) || koIn(s, body)) || tagCovered(chs, tagMap)) covered += 1;
    else for (const ch of chs) missing.push(ch);
  }
  return [groups.size ? covered / groups.size : 1.0, missing];
}

// Refusal text for every uncovered keyword whose RAW original the reply copied: name the corrected and strengthened slots to write instead.
function typoHint(chains, reply) {
  wkLap('intent-coverage: typoHint');
  const body = prose(reply).toLowerCase();
  const out = [];
  for (const [k, chs] of groupByKeyword(chains)) {
    if (!body.includes(k) && !body.includes(k.split('-').join(' ')) && !koIn(k, body)) continue;
    const slots = [];
    for (const ch of chs) for (const s of ch.split('=').slice(2)) if (s) slots.push(s.toLowerCase());
    if (slots.some((s) => body.includes(s) || body.split('-').join(' ').includes(s.split('-').join(' ')) || koIn(s, body))) continue;
    const fixed = chs[0].split('=').slice(2).filter(Boolean);
    const strong = fixed.length ? fixed[0] : '';
    const eng = fixed.length > 1 ? fixed[1] : '';
    out.push('[coverage:typo] the reply copies the raw original \'' + k + '\' or its corrected slot; cite it by strengthened slot \'' + strong + '\' (slot 3) or English slot \'' + eng + '\' (slot 4) instead.');
  }
  return out.join(' ');
}

function satisfiedChains(entries) {
  wkLap('intent-coverage: satisfiedChains');
  const uses = new Map(); const chains = []; const sat = new Set(); let reply = []; let relayNow = false;
  for (const e of entries) {
    if (!isObj(e)) continue;
    const t = e.type;
    const c = msgContent(e);
    if (t === 'assistant' && Array.isArray(c)) {
      const tools = c.filter((b) => isObj(b) && b.type === 'tool_use');
      for (const b of tools) {
        const inp = isObj(b.input) ? b.input : {};
        const m = SEARCH_RE.exec(pyStr(truthy(inp.command) ? inp.command : ''));
        if (m) uses.set(b.id, [m[1], relayNow]);
      }
      if (tools.length) reply = [];
      else for (const b of c) if (isObj(b) && b.type === 'text' && pyStr(truthy(b.text) ? b.text : '').trim()) reply.push(pyStr(truthy(b.text) ? b.text : ''));
    } else if (t === 'user') {
      if (hasToolResult(c)) {
        for (const b of c) {
          if (isObj(b) && b.type === 'tool_result' && uses.has(b.tool_use_id)) {
            const [q, rel] = uses.get(b.tool_use_id); uses.delete(b.tool_use_id);
            if (!rel && !textOf(b.content).slice(0, 800).includes(REFUSED_MARK)) for (const tok of q.split(/\s+/).filter(Boolean).map((x) => x.replace(/^["']+|["']+$/g, ''))) if (tok.includes('=')) chains.push(tok);
          }
        }
        continue;
      }
      const fb = textOf(c).trimStart().startsWith(STOP_FEEDBACK);
      if (!fb) relayNow = isRelayRow(e);
      if (reply.length && !fb) {
        const pend = Array.from(new Set(chains)).filter((ch) => !sat.has(ch));
        if (pend.length) {
          const miss = new Set(coverage(pend, reply.join('\n'))[1]);
          for (const ch of pend) if (!miss.has(ch)) sat.add(ch);
        }
      }
      reply = [];
    }
  }
  return sat;
}

function ownerRowsSinceAccept(entries) {
  wkLap('intent-coverage: ownerRowsSinceAccept');
  let n = 0; let lastFinal = false;
  for (const e of entries) {
    if (!isObj(e)) continue;
    const t = e.type;
    const c = msgContent(e);
    if (t === 'assistant' && Array.isArray(c)) {
      const hasTool = c.some((b) => isObj(b) && b.type === 'tool_use');
      const hasText = c.some((b) => isObj(b) && b.type === 'text' && pyStr(truthy(b.text) ? b.text : '').trim());
      if (hasTool) lastFinal = false; else if (hasText) lastFinal = true;
    } else if (t === 'user') {
      if (hasToolResult(c)) continue;
      const txt = textOf(c).trimStart();
      if (txt.startsWith(STOP_FEEDBACK)) { lastFinal = false; continue; }
      if (lastFinal && txt) n = 0;
      if (txt && !isRelayRow(e)) n += 1;
      lastFinal = false;
    }
  }
  return n;
}

function lastNOwnerStart(entries, n) {
  wkLap('intent-coverage: lastNOwnerStart');
  const k = n === undefined ? 3 : n;
  const idxs = [];
  entries.forEach((e, i) => {
    if (!isObj(e) || e.type !== 'user') return;
    if (isRelayRow(e)) return;
    const c = msgContent(e);
    if (hasToolResult(c)) return;
    const txt = Array.isArray(c) ? textOf(c).trimStart() : (truthy(c) ? String(c) : '');
    if (txt.startsWith(STOP_FEEDBACK)) return;
    if (txt.trim()) idxs.push(i);
  });
  return idxs.length >= k ? idxs[idxs.length - k] : 0;
}

function paragraphs(reply) {
  wkLap('intent-coverage: paragraphs');
  return prose(reply).split(/\n\s*\n/).filter((p) => p.trim());
}
function carries(ch, low, lowSp) {
  wkLap('intent-coverage: carries');
  const slots = [];
  for (const s of ch.split('=').slice(2)) if (s) slots.push(s.toLowerCase());
  return slots.some((s) => s && (low.includes(s) || lowSp.includes(s.split('-').join(' ')) || koIn(s, low)));
}

function shapeReason(pairs, reply) {
  wkLap('intent-coverage: shapeReason');
  const first = new Map();
  for (const [ch, on] of pairs) {
    const k = keyword(ch);
    if (k && !STOP_WORDS.has(k)) { if (!first.has(k)) first.set(k, [on, []]); first.get(k)[1].push(ch); }
  }
  if (!first.size) return '';
  const out = [];
  paragraphs(reply).forEach((para, i0) => {
    const i = i0 + 1;
    const low = para.toLowerCase();
    const segs = [];
    for (const m of low.matchAll(/\(([^()]*)\)/g)) segs.push(m[1]);
    for (const l of low.split(LINE_SPLIT)) if (/^\s*(?:[-*]|\d+[.)])\s/.test(l)) segs.push(l);
    for (const seg of segs) {
      const segSp = seg.split('-').join(' ');
      const hit = [];
      for (const [k, v] of first) if (v[1].some((ch) => carries(ch, seg, segSp))) hit.push(k);
      if (hit.length >= DUMP_MIN) {
        out.push('[coverage:dump] paragraph ' + i + ' lists ' + hit.length + ' owner keywords in one parenthesis or list line (' + hit.slice(0, 5).join(', ') + '); write them into sentences instead.');
        break;
      }
    }
    const lowSp = low.split('-').join(' ');
    const owners = new Set();
    for (const [, v] of first) if (v[1].some((ch) => carries(ch, low, lowSp))) owners.add(v[0]);
    if (owners.size > CRAM_MAX) {
      out.push('[coverage:cram] paragraph ' + i + ' answers ' + owners.size + ' owner messages at once; give each owner message its own paragraph with its own quote. -> wkappbot skill read stop-report-paragraph-per-intent');
    }
  });
  return out.join(' ');
}

function round3(x) {
  wkLap('intent-coverage: round3');
  const y = x * 1000; const f = Math.floor(y); const d = y - f;
  const r = d === 0.5 ? (f % 2 === 0 ? f : f + 1) : Math.round(y);
  return r / 1000;
}

function verdict(entries, reply, need) {
  wkLap('intent-coverage: verdict');
  const nd = need === undefined ? NEED : need;
  const chains = passedChains(entries);
  const [cov, missing] = coverage(chains, reply);
  return { pass: cov >= nd, cov: round3(cov), need: nd, tokens: chains.length, missing: missing.slice(0, 12) };
}

function verdictBoth(entries, reply, need, opts) {
  wkLap('intent-coverage: verdictBoth');
  const nd = need === undefined ? NEED : need;
  // opts.tags === false reproduces the python twin exactly (reply prose only), which is how the parity runs and the RED case call it.
  const tagMap = (opts && opts.tags === false) ? null : chainTagMap(entries);
  const start = lastNOwnerStart(entries, 3);
  // owner 2026-11-16: session holds only chains newer than the last accepted stop (since), never a chain that stop already answered
  let since = passedChains(entries);
  let session = passedChains(entries.slice(start), false).filter((ch) => since.includes(ch));
  if (ownerRowsSinceAccept(entries) === 0 && entries.some((e) => isObj(e) && e.type === 'assistant')) { session = []; since = []; }
  const sat = satisfiedChains(entries);
  if (sat.size) { session = session.filter((ch) => !sat.has(ch)); since = since.filter((ch) => !sat.has(ch)); }
  const [cov1, miss1] = coverage(session, reply, tagMap);
  const [cov2, miss2] = coverage(since, reply, tagMap);
  const reason0 = shapeReason(passedChainOwners(entries, true), reply);
  const hint = typoHint(session.concat(since), reply);
  const reason = [reason0, hint].filter(Boolean).join(' ');
  return {
    pass: cov1 >= nd && cov2 >= nd && !reason, cov: round3(Math.min(cov1, cov2)), cov1: round3(cov1), cov2: round3(cov2), need: nd,
    missing: Array.from(new Set(miss1.concat(miss2))).slice(0, 12), missing1: miss1.slice(0, 12), missing2: miss2.slice(0, 12),
    tokens: session.length, tokens2: since.length, reason,
  };
}

function readJsonl(file) {
  wkLap('intent-coverage: readJsonl');
  const entries = [];
  for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
    if (!line.trim()) continue;
    try { entries.push(JSON.parse(line)); } catch (_) { /* skip a bad line like the python reader */ }
  }
  return entries;
}

module.exports = { NEED, pyRepr, textOf, isRelayRow, passedChains, passedChainOwners, satisfiedChains, ownerRowsSinceAccept, lastNOwnerStart, prose, coverage, typoHint, shapeReason, verdict, verdictBoth, readJsonl, tagMembers, chainTagMap };

if (require.main === module) {
  const a = process.argv.slice(2);
  let v;
  try {
    const tp = a[a.indexOf('--transcript') + 1]; const rf = a[a.indexOf('--reply-file') + 1];
    v = verdictBoth(readJsonl(tp), fs.readFileSync(rf, 'utf8'));
  } catch (e) { v = { pass: true, error: String(e && e.message || e) }; }
  console.log(JSON.stringify(v));
}
