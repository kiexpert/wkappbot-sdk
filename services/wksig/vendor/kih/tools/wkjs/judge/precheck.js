'use strict';
// tools/wkjs/judge/precheck.js -- the AppBot app call order on EVERY tool call a hookless intelligence makes (owner addenda 4 to 7), exported as trajectory.precheck.
//   precheck({ caller: { family, id, sid? }, call, hippoRoot, readers, hippo, hippoDir, device, now, repoRoot, cwd })
//     -> { allowed, phase, text, violations, nextOffset, first, branch, file, device, road, skipped }      phase: on-load | post-hoc | pre-hook | clean
// road: native-hook when the device CLI probe passes (the CLI's own hooks judge the sector, precheck steps aside) | precheck (this pipeline judges). skipped: the
// owner-IO guards left off because the caller is a sector (opts.sector), each with its reason.
// (1) PREFETCH through the wkhippo reflex logic, one branch per family (reflex-prefetch.js), only the rows new since the caller's cursor;
// (2) APPEND them to today's per-device reflex-history file (reflex-history.js: one file per device per UTC day, committed in the device's local git, read back
//     through `git show HEAD:<file>`); the caller's offset and cursor live in that same file;
// (5) a caller with no rows today (a missing day file included) is on its FIRST call: the on-load lock procedure, the same guards the Claude hook runs at session start;
// (3) otherwise batch-review every row since the caller's offset: a violation is sanctioned at once as forced-like debt (phase post-hoc) and the offset advances;
// (4) only with none, the current call is judged exactly as the Claude PreToolUse hook judges it (pre-hook; on-load when an on-load guard decides). A skill read
//     (call.skillId) is the checkpoint: the debt is served before the skill text. An allowed call is appended as a recorded row; a refused call is not (it never ran).
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../contract');
const T = require('./trajectory.js');
const H = require('./reflex-history.js');
const P = require('./reflex-prefetch.js');
const CP = require('./cli-road.js');

const DEBT_GUARDS = ['named-skill-debt', 'forced-like'];
const ONLOAD_GUARDS = ['on-load', 'forced-study'];

function phaseOf(guard) {
  wkLap('precheck: phaseOf');
  return ONLOAD_GUARDS.indexOf(guard) >= 0 ? 'on-load' : (DEBT_GUARDS.indexOf(guard) >= 0 ? 'post-hoc' : 'pre-hook');
}

// a stable uuid per caller and day: the intent lock and the on-load scan want a uuid session id, and one caller must keep one id all day
function sidFor(device, day, family, id) {
  wkLap('precheck: sidFor');
  const h = crypto.createHash('sha1').update([device, day, family, id].join('|')).digest('hex');
  return [h.slice(0, 8), h.slice(8, 12), '4' + h.slice(13, 16), '8' + h.slice(17, 20), h.slice(20, 32)].join('-');
}

function callRow(call) {
  wkLap('precheck: callRow');
  return { role: 'assistant', tool: call.tool, input: call.input || {}, id: call.id || crypto.randomUUID() };
}

async function precheck(a) {
  wkLap('precheck: precheck');
  try {
    const c = a.caller || {};
    const family = String(c.family || '').toLowerCase();
    const id = String(c.id || c.sid || 'caller');
    const road = a.road || CP.chooseRoad({ family, env: a.env, home: a.home, which: a.which }).road;
    if (road === 'native-hook') return { allowed: true, phase: 'clean', text: '', violations: [], nextOffset: 0, first: false, road, native: true, skipped: [] };
    const root = a.hippoRoot;
    const now = a.now instanceof Date ? a.now : new Date(a.now || Date.now());
    const device = a.device || H.deviceId({ repoRoot: a.repoRoot, hippoDir: a.hippoDir });
    const day = H.utcDay(now);
    const rel = H.dayRel(device, day);
    const text = H.read(root, rel);
    const view = H.callerView(H.parse(text || ''), family, id);
    const first = view.rows.length === 0;
    const pf = await P.reflexPrefetch({ family, caller: { id, sid: c.sid || id }, cursor: view.cursor, repoRoot: a.repoRoot, hippoDir: a.hippoDir, hippo: a.hippo, readers: a.readers, last: a.last });
    const ts = now.toISOString();
    let seq = view.lastSeq;
    const entry = (row) => ({ t: 'row', family, caller: id, seq: ++seq, ts, row });
    const fresh = pf.rows.map(entry);
    let rows = view.rows.map((e) => e.row).concat(pf.rows);
    const sid = sidFor(device, day, family, id);
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'wkprecheck-'));
    const base = { rows, offset: view.reviewed, sid, repoRoot: a.repoRoot, cwd: a.cwd, dir, sector: a.sector, agentId: a.agentId };
    const call = a.call || { tool: 'Bash', input: { command: 'true' } };
    const meta = { first, branch: pf.branch, file: rel, device, road };
    const persist = (extraRows, reviewed, label) => {
      const extra = extraRows.map(entry);
      H.append(root, rel, fresh.concat(extra, [{ t: 'offset', family, caller: id, reviewed, ts }, { t: 'cursor', family, caller: id, cursor: pf.cursor, ts }]), label || ('reflex rows ' + family + ' ' + id));
    };
    if (first) {
      // (5) the caller's first call today: the on-load lock procedure; its rows are NOT batch-reviewed yet (offset 0 keeps them for the next call)
      let judged = rows;
      const marker = [];
      if (judged.length === 0) { marker.push({ role: 'assistant', text: '[composite transcript opened]' }); judged = marker.slice(); }
      const j = await T.judgeCall({ ...base, rows: judged, call });
      const refused = j.rc === 2;
      persist(marker.concat(refused ? [] : [callRow(call)]), 0);
      return { ...meta, skipped: j.skipped || [], allowed: !refused, phase: refused ? 'on-load' : 'clean', text: j.stderr, violations: [], nextOffset: 0 };
    }
    if (call.skillId) {
      const r = await T.skillCheckpoint({ ...base, skillId: call.skillId });
      persist(r.rows.slice(rows.length), r.nextOffset);
      return { ...meta, skipped: [], allowed: r.allowed, phase: r.allowed ? 'clean' : 'post-hoc', text: r.text, violations: r.violations, nextOffset: r.nextOffset };
    }
    const rev = await T.reviewBatch(base);
    rows = rows.concat(rev.sanctionRows);
    const j = await T.judgeCall({ ...base, rows, call });
    if (j.rc === 2) {
      persist(rev.sanctionRows, rows.length);
      return { ...meta, skipped: j.skipped || [], allowed: false, phase: rev.violations.length ? 'post-hoc' : phaseOf(j.denial && j.denial.guard), text: j.stderr, violations: rev.violations, nextOffset: rows.length };
    }
    persist(rev.sanctionRows.concat([callRow(call)]), rows.length + 1);
    return { ...meta, skipped: j.skipped || [], allowed: true, phase: 'clean', text: '', violations: rev.violations, nextOffset: rows.length + 1 };
  } catch (e) { return { allowed: true, phase: 'clean', text: '', violations: [], nextOffset: 0, error: String((e && e.message) || e) }; }
}

module.exports = { precheck, sidFor };
