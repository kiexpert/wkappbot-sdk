'use strict';
// busy-fleet-readonly (seat 1125): a read-only query is knowledge, never typing, in every spelling a study needs:
// a bare wkhippo query, a python call of a wkhippo*.py tool, a read-only git command, each optionally piped
// through read-only text filters. busy-fleet.js calls isReadOnlyQuery(cmd) once; the verdict is true or false.
// Verified by .tmp/s1125/unjust/out/readonly-query.selftest.js RESULT 18/18 (RED: the old bare-query rule allows 2 of 7).
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const HEAD = /^\s*(?:(?:[\w./\\-]*[\\/])?wkhippo(?:\.cmd)?\s+(?:reflex|trace|recall|foresee|recent|index|studied)\b|python3?\s+(?:[\w./\\-]*[\\/])?wkhippo[\w-]*\.py\b|git(?:\s+-C\s+\S+)?\s+(?:log|show|diff|status|rev-parse|ls-files|cat-file|check-ignore|ls-remote)\b)/;
const FILTER = /^\s*(?:grep|egrep|cut|head|tail|sort|uniq|wc|tr)\b/;

function isReadOnlyQuery(cmd) {
  wkLap('busy-fleet-readonly: isReadOnlyQuery');
  // quoted text is data: replace it first, so a pipe or a dollar sign inside quotes never counts
  const flat = String(cmd || '').replace(/\s2>\s*(?:\/dev\/null|&1)(?=\s|$)/g, '').replace(/"[^"]*"|'[^']*'/g, '""');
  if (/(?:&&|\|\||;|>|<|`|\$\()/.test(flat)) return false;
  if (/\s--output\b/.test(flat)) return false;
  const segs = flat.split('|');
  if (!HEAD.test(segs[0])) return false;
  return segs.slice(1).every((s) => FILTER.test(s) && !(/^\s*sort\b/.test(s) && /\s(?:-[A-Za-z]*o|--output)/.test(s)));
}

module.exports = { isReadOnlyQuery };
