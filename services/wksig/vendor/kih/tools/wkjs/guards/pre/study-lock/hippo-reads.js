'use strict';
// tools/wkjs/guards/pre/study-lock/hippo-reads.js -- hippo-first skill read set for study-lock (owner 2026-11-12).
// The read set comes from wkhippo reflex rows (kind 'reflex', detail 'skill read ID'), not from the transcript jsonl,
// so a subagent's own Bash reads count even when the parent transcript does not carry them. reads.js calls
// hippoSessionReadSet first and keeps its jsonl body as the fallback for a null answer. An empty answer is a valid
// empty set, never a fallback. Anchored match: a quote of 'skill read X' inside another row's text does not count.
const { spawnSync } = require('child_process');
const { wkLap } = require('../../../contract');

const SKILL_READ_DETAIL_RE = /^skill read ([A-Za-z0-9_.-]+)(\s|$)/i;

// The raw wkhippo reflex rows of one session, or null on error, timeout or absence. '' is a valid answer.
function hippoOutput(sid, ctx) {
  wkLap('hippo-reads: hippoOutput');
  try {
    if (ctx && typeof ctx.hippoRows === 'function') return ctx.hippoRows(sid, 'all');
    if (!sid) return null;
    const r = spawnSync('wkhippo', ['reflex', String(sid), '--rows'], { encoding: 'utf8', timeout: 3000, windowsHide: true });
    if (r.error || r.status !== 0 || typeof r.stdout !== 'string') return null;
    return r.stdout;
  } catch (_) {
    return null;
  }
}

// Pure parser: ts|session|kind|family|state|detail rows; keeps kind 'reflex' rows whose detail starts 'skill read ID'.
// A 'compaction' row clears the reads before it, as the jsonl path does (post-compaction reads only; the jsonl merge
// re-adds the reads a compaction summary carries).
function hippoReadSet(text) {
  wkLap('hippo-reads: hippoReadSet');
  const out = new Set();
  for (const line of String(text).split('\n')) {
    if (line.indexOf('|') < 0) continue;
    const f = line.split('|');
    if ((f[2] || '') === 'compaction') { out.clear(); continue; }
    if ((f[2] || '') !== 'reflex') continue;
    const m = SKILL_READ_DETAIL_RE.exec(f.slice(5).join('|'));
    if (m) out.add(m[1].toLowerCase());
  }
  return out;
}

// The lowercase read set from hippo, or null when hippo gives no answer (the caller falls back to the jsonl).
function hippoSessionReadSet(ctx) {
  wkLap('hippo-reads: hippoSessionReadSet');
  const text = hippoOutput(ctx && ctx.sid, ctx);
  if (text === null) return null;
  return hippoReadSet(text);
}

module.exports = { hippoSessionReadSet, hippoReadSet, hippoOutput };
