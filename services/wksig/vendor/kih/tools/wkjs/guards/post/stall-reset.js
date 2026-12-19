'use strict';
// PROTO (not wired) - JS twin of the Knowledge Reward block of tools/wkharness-claude-post.ps1 lines 468-597
// (census row 18 in .tmp/1209a/post-duties.md). Event: post.
// After a skill edit or add whose write landed with a score at or above 75, the module resets the stall window
// that the pre-side guard reads: tools/wkjs/guards/pre/stall-guard.js, ledger key stall.json
// (fields sessionId, firstToolAt, lastToolAt).
// LIVE PS1 STATE: Invoke-WkStallKnowledgeReset (tools/wkharness-guards-stall-tailcache.ps1:84) returns Reset=false
// before any work, by owner directive 2026-09-08 (a skill edit no longer resets the window). So the default here
// is knowledgeResetEnabled=false. Set knowledgeResetEnabled=true to run the ported reset (cap of 3 consecutive resets).
// Fail-open: any throw returns allow with no notice and no reset.

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');

let wkLap = function () {};
try {
  const c = require(path.join(__dirname, '..', '..', '..', 'tools', 'wkjs', 'contract'));
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'stall-reset';
const SHELL_TOOLS = ['Bash', 'PowerShell'];
const SKILL_CMD_RX = /(?:^|[\s;&|])wkappbot(?:\.exe)?\s+skill\s+(edit|add|contribute)\s+([A-Za-z0-9][A-Za-z0-9._-]*)/i;
const WINDOW_SEC = 180;          // ps1 Test-WkSkillWriteLanded -WindowSeconds default
const THRESHOLD = 75;            // ps1 wkharness-claude-post.ps1:535 $_stallThreshold
const CATCH_SCORE = 44;          // ps1 wkharness-claude-post.ps1:534 catch value (fail-closed canary)
const RESET_CAP = 3;             // ps1 wkharness-guards-stall-tailcache.ps1 knowledgeResetCount cap
const CACHE_NAME = 'wkappbot-skill-fingerprint-cache.json';

// The .skill.json of a skill id: ctx.skillFile(id) when injected, else skills/<app>/<id>.skill.json under ctx.repoRoot,
// wkappbot-workflow first (same order as core-skill-budget.js stepsOf). Returns a path or null.
function skillFileOf(ctx, id) {
  wkLap('stall-reset: skillFileOf');
  if (typeof ctx.skillFile === 'function') return ctx.skillFile(id) || null;
  const base = path.join(String(ctx.repoRoot || process.cwd()), 'skills');
  let apps;
  try {
    apps = fs.readdirSync(base).sort((a, b) => (b === 'wkappbot-workflow') - (a === 'wkappbot-workflow'));
  } catch (_) { return null; }
  let best = null;
  let bestM = -1;
  const consider = (f) => {
    try { const m = fs.statSync(f).mtimeMs; if (m > bestM) { best = f; bestM = m; } } catch (_) { /* not there */ }
  };
  for (const app of apps) {
    const f = path.join(base, app, id + '.skill.json');
    if (fs.existsSync(f)) { consider(f); break; }
  }
  // The CLI writes the live HQ the sh wrapper's CORE order finds (a cloud seat: $HOME/.local/share/wkappbot/wkappbot.hq), which can be
  // newer than the repo copy; judging only the repo copy raised WRITE-DID-NOT-LAND after every edit (spokesman 1211). Newest copy wins.
  const home = process.env.HOME || process.env.USERPROFILE || '';
  const hqs = [process.env.WKAPPBOT_HQ, home && path.join(home, '.local', 'share', 'wkappbot', 'wkappbot.hq'), '/opt/wkappbot/wkappbot.hq'].filter(Boolean);
  for (const hq of hqs) {
    let happs = [];
    try { happs = fs.readdirSync(path.join(hq, 'skills')); } catch (_) { continue; }
    for (const app of happs) consider(path.join(hq, 'skills', app, id + '.skill.json'));
  }
  return best;
}

function fingerprint(file) {
  wkLap('stall-reset: fingerprint');
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

function readCache(p) {
  wkLap('stall-reset: readCache');
  try {
    const j = JSON.parse(fs.readFileSync(p, 'utf8'));
    return j && typeof j === 'object' ? j : {};
  } catch (_) { return {}; }
}

function writeCache(p, cache) {
  wkLap('stall-reset: writeCache');
  try { fs.writeFileSync(p, JSON.stringify(cache)); } catch (_) { /* fail-open: cache is advisory */ }
}

// Port of Test-WkSkillWriteLanded. Returns { landed, mtimeFresh }.
// mtime outside the window -> not landed. Fresh mtime with a fingerprint equal to the cached baseline -> not landed
// (duplicate or version-only edit). First sighting or changed content -> landed, cache updated.
// Any unresolvable or error path -> landed (fail-safe, as the ps1 returns $true there).
function writeLanded(ctx, id, nowMs) {
  wkLap('stall-reset: writeLanded');
  try {
    const file = skillFileOf(ctx, id);
    if (!file) return { landed: true, mtimeFresh: false };
    const mtimeFresh = fs.statSync(file).mtimeMs >= nowMs - WINDOW_SEC * 1000;
    if (!mtimeFresh) return { landed: false, mtimeFresh: false };
    const fp = fingerprint(file);
    if (!fp) return { landed: true, mtimeFresh: true };
    const cachePath = ctx.cachePath || path.join(os.tmpdir(), CACHE_NAME);
    const cache = readCache(cachePath);
    if (cache[id] && cache[id] === fp) return { landed: false, mtimeFresh: true };
    cache[id] = fp;
    writeCache(cachePath, cache);
    return { landed: true, mtimeFresh: true };
  } catch (_) {
    return { landed: true, mtimeFresh: false };
  }
}

// Base score of the skill. The ps1 uses Get-WkSkillBaseScore (not ported here); ctx.skillScore(id) is the seam.
// No scorer injected, or a throw, or a non-number -> CATCH_SCORE (44), so no reward is paid.
function skillScore(ctx, id) {
  wkLap('stall-reset: skillScore');
  try {
    if (typeof ctx.skillScore !== 'function') return CATCH_SCORE;
    const s = Number(ctx.skillScore(id));
    return Number.isFinite(s) ? Math.trunc(s) : CATCH_SCORE;
  } catch (_) {
    return CATCH_SCORE;
  }
}

// Port of Invoke-WkStallKnowledgeReset. Gate first: reset is off unless ctx.knowledgeResetEnabled === true.
// Then subagent, threshold, an open window for this session, and the cap. The reset writes a fresh window:
// sessionId, firstToolAt = lastToolAt = now (the same fields the ps1 legacy path and stall-guard.js use).
function resetStall(ctx, sid, id, score, nowMs) {
  wkLap('stall-reset: resetStall');
  const r = { reset: false, capped: false, reason: '', score, skillId: id, threshold: THRESHOLD };
  if (ctx.knowledgeResetEnabled !== true) {
    r.reason = 'knowledge-op stall reset REMOVED by owner directive 2026-09-08 -- delegate or wait for a user turn';
    return r;
  }
  if (ctx.isSubagent === true) {
    r.reason = 'subagent skill edit: stall-bounded cap does not apply to delegates';
    return r;
  }
  if (score < THRESHOLD) {
    r.reason = 'score ' + score + ' below threshold ' + THRESHOLD;
    return r;
  }
  const ledger = ctx.ledger(sid);
  const state = ledger.readJson('stall.json', null);
  if (!state || state.sessionId !== sid || !state.lastToolAt) {
    r.reason = 'no open stall window to reset';
    return r;
  }
  const count = Number.isFinite(Number(state.knowledgeResetCount)) ? Number(state.knowledgeResetCount) : 0;
  if (count >= RESET_CAP) {
    r.capped = true;
    r.reason = 'knowledge-op reset capped at ' + RESET_CAP + ' -- must delegate or wait for user turn before stall resets again';
    return r;
  }
  const nowIso = new Date(nowMs).toISOString();
  ledger.write('stall.json', { sessionId: sid, firstToolAt: nowIso, lastToolAt: nowIso, knowledgeResetCount: count + 1 });
  r.reset = true;
  r.reason = 'stall window reset';
  return r;
}

function check(ctx) {
  wkLap('stall-reset: check');
  try {
    if (!ctx || !SHELL_TOOLS.includes(String(ctx.toolName || ''))) return { verdict: 'allow' };
    const command = String((ctx.toolInput && ctx.toolInput.command) || ctx.command || '');
    const m = SKILL_CMD_RX.exec(command);
    if (!m) return { verdict: 'allow' };
    const id = m[2];
    const sid = String(ctx.sid || (ctx.input || {}).session_id || '');
    const nowMs = Date.now();
    const w = writeLanded(ctx, id, nowMs);
    const score = skillScore(ctx, id);
    let notice;
    if (w.landed && score >= THRESHOLD) {
      const r = resetStall(ctx, sid, id, score, nowMs);
      if (r.reset) {
        notice = '[knowledge-reward] skill ' + id + ' scored ' + score + '/100 (>=' + THRESHOLD + ') -- REWARD: stall-guard solo clock reset! Future-useful knowledge banked. Keep working.';
      } else if (r.capped) {
        notice = '[knowledge-reward] skill ' + id + ' scored ' + score + '/100 (>=' + THRESHOLD + ') -- knowledge banked, but stall-guard cap already reached this window (3 consecutive resets) -- delegate or wait for a user turn before the clock resets again.';
      } else {
        notice = '[knowledge-reward] skill ' + id + ' scored ' + score + '/100 (>=' + THRESHOLD + ') -- knowledge banked. (' + r.reason + '.) Keep working.';
      }
    } else if (!w.landed && w.mtimeFresh) {
      notice = '[knowledge-NO-CONTENT-DELTA] skill ' + id + ' -- the file WAS rewritten but its content is byte-identical, so nothing was learned and NO reward is owed.';
    } else if (!w.landed) {
      notice = '[knowledge-WRITE-DID-NOT-LAND] skill ' + id + ' -- the edit command returned but the .skill.json on disk was NOT modified, so NOTHING was written and NO reward is owed. Do NOT report this edit as recorded -- re-run it, then confirm with a direct grep of the skill file.';
    } else {
      notice = '[knowledge-score] skill ' + id + ' = ' + score + '/100 (below ' + THRESHOLD + ') -- needs +' + (THRESHOLD - score) +' more to earn a stall-guard reset. Improve: cross-links, structure, runnable commands, incident-sequence.'; // the ps1 notice carries this tail (tools/wkharness-claude-post.ps1 line 591)
    }
    return { verdict: 'context', text: notice };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 60,
  check,
  _internals: { SKILL_CMD_RX, writeLanded, skillScore, resetStall, fingerprint, THRESHOLD, CATCH_SCORE, RESET_CAP },
};
