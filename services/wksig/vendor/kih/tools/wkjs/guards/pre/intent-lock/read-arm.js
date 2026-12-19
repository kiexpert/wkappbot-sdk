'use strict';
// tools/wkjs/guards/pre/intent-lock/read-arm.js -- the read-coverage arm: only the skills a passing search PRINTED count.
// A `wkappbot skill search` tool_result prints `[SKILL] N match(es):` then ranked `  [app] id [tier] cov=...` lines. The lock counts a
// skill read toward the chain cover only when its id is among the first seven printed ids of the passing search (owner 2026-11-19).
// Fail open: no printed list, or no passing search row that carries one, returns null and the caller keeps today's behaviour.
const { wkLap } = require('../../../contract');

const HEAD_RX = /\[SKILL\]\s+\d+\s+match(?:es)?\b/;
const LINE_RX = /^\s*\[[^\]\n]+\]\s+([a-z0-9][a-z0-9-]*)\s+\[/i;
const PRINTED_TOP = 7;

// The ids of the first seven ranked lines after the header; [] when the result holds no printed list.
function topSevenOf(text) {
  wkLap('intent-lock: readArm.topSevenOf');
  const lines = String(text || '').split(/\r?\n/);
  const head = lines.findIndex((l) => HEAD_RX.test(l));
  if (head < 0) return [];
  const out = [];
  for (let i = head + 1; i < lines.length && out.length < PRINTED_TOP; i++) {
    const m = LINE_RX.exec(lines[i]);
    if (m) out.push(m[1]);
  }
  return out;
}

// The text of a tool_result content: a plain string, or an array of text items.
function printedText(content) {
  wkLap('intent-lock: readArm.printedText');
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) return content.filter((x) => x && typeof x.text === 'string').map((x) => x.text).join('\n');
  return '';
}

// The printed top seven of the newest search row whose query is the passing query; null when no such row carries one.
function printedTopFor(queryRows, lastPass) {
  wkLap('intent-lock: readArm.printedTopFor');
  if (!lastPass) return null;
  const want = String(lastPass).toLowerCase();
  const hits = (queryRows || []).filter((q) => String(q.Query || '').toLowerCase() === want && Array.isArray(q.Top7) && q.Top7.length > 0);
  if (hits.length === 0) return null;
  return hits[hits.length - 1].Top7.slice(0, PRINTED_TOP);
}

// The reads that count toward the cover: all of them when no printed top seven is known, else only the printed ones.
function countedReads(readIds, top7) {
  wkLap('intent-lock: readArm.countedReads');
  if (!top7) return readIds;
  return readIds.filter((id) => top7.includes(id));
}

// Owner 2026-11-22 (C18): a read outside the printed top seven still counts for a tag of the CORRECTED=ENGLISH form whose ENGLISH
// side (the part after the last '=') sits inside the passing query, so the read-arm remedy "add a CORRECTED=ENGLISH tag" works.
function englishSideOf(tag) {
  wkLap('intent-lock: readArm.englishSideOf');
  const s = String(tag || '');
  const at = s.lastIndexOf('=');
  return at > 0 ? s.slice(at + 1).trim().toLowerCase() : '';
}

function outsideTags(readIds, top7, tagsFor, passQuery) {
  wkLap('intent-lock: readArm.outsideTags');
  if (!top7 || !passQuery) return [];
  const outside = (readIds || []).filter((id) => !top7.includes(id));
  if (outside.length === 0) return [];
  const q = String(passQuery).toLowerCase();
  return tagsFor(outside).filter((t) => { const en = englishSideOf(t); return en.length >= 3 && q.includes(en); });
}

module.exports = { topSevenOf, printedText, printedTopFor, countedReads, outsideTags, englishSideOf, PRINTED_TOP };
