'use strict';
// tools/wkjs/skill-pointer.js -- ONE helper every JS notice path runs its outgoing text through (spokesman 1213 ruling 2026-12-13):
// a pointer "wkappbot skill read ID" reaches a user only when skill ID exists in the installed store. An absent id is removed
// (with a leading "->", "See:" or "Run"), never replaced by an apology. Static md text is not touched. FAIL OPEN TO PRINTING
// NOTHING: any lookup error counts the skill as absent, so a pointer is dropped, never invented.
let wkLap = function () {};
try { const c = require('./contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const cache = new Map();

// skillExists(id, {cwdRepo, env}) -> true when the first resolver root holding the id is found; throws become false.
function skillExists(id, opts) {
  wkLap('skill-pointer: skillExists');
  const o = opts || {};
  const key = String(o.cwdRepo || '') + '\u0000' + String(id);
  if (cache.has(key)) return cache.get(key);
  let ok = false;
  try {
    const r = require('./guards/common/skill-roots').resolveSkillFile(id, { cwdRepo: o.cwdRepo, env: o.env || process.env });
    ok = !!r;
  } catch (_) { ok = false; }
  cache.set(key, ok);
  return ok;
}

// scrubPointers(text, {cwdRepo, env}) -> text with every pointer to an absent skill removed.
function scrubPointers(text, opts) {
  wkLap('skill-pointer: scrubPointers');
  if (typeof text !== 'string' || text.indexOf('skill') < 0) return text;
  const re = /(?:(?:->|See:|Run)[ \t]*)?wkappbot(?:\.exe|\.cmd)?\s+skill\s+read\s+([a-z0-9][a-z0-9-]*)((?:\s+--[\w-]+(?:\s+(?:'[^']*'|"[^"]*"))?)*)/g;
  try {
    return text.replace(re, (m, id) => (skillExists(id, opts) ? m : ''));
  } catch (_) { return text; }
}

// scrubJson(jsonText, opts) -> the same JSON with every string value scrubbed; a parse error returns the input unchanged.
function scrubJson(jsonText, opts) {
  wkLap('skill-pointer: scrubJson');
  if (typeof jsonText !== 'string' || !jsonText) return jsonText;
  try {
    const walk = (v) => {
      if (typeof v === 'string') return scrubPointers(v, opts);
      if (Array.isArray(v)) return v.map(walk);
      if (v && typeof v === 'object') { const o = {}; for (const k of Object.keys(v)) o[k] = walk(v[k]); return o; }
      return v;
    };
    return JSON.stringify(walk(JSON.parse(jsonText)));
  } catch (_) { return jsonText; }
}

module.exports = { skillExists, scrubPointers, scrubJson };
