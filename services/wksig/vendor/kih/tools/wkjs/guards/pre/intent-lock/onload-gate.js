'use strict';
// tools/wkjs/guards/pre/intent-lock/onload-gate.js -- the intent lock arms only AFTER the on-load lock passes
// (owner 2026-11-12, item J). The on-load guard's own verdict (order 8, ../on-load.js) is reused, never a second
// matcher. While that verdict refuses, the intent lock allows and records nothing. Its ps1 twin is
// tools/wkharness-claude-stop/Test-WkOnLoadLockRefuses.ps1 (onLoadRefuses <-> Test-WkOnLoadLockRefuses).
const { wkLap } = require('../../../contract');
const onLoad = require('../on-load');

function onLoadRefuses(ctx) {
  wkLap('intent-lock: onLoadRefuses');
  try { const v = onLoad.check(ctx); return !!(v && v.verdict === 'deny'); } catch (_) { return false; }
}

module.exports = { onLoadRefuses };
