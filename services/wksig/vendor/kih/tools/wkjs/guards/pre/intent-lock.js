'use strict';
// tools/wkjs/guards/pre/intent-lock.js -- the PreToolUse intent lock, JavaScript port of the ps1 pre path:
// tools/wkharness-claude-stop/Test-WkOwnerKeywordSearch.ps1 (Get-WkIntentLockReason, the entry; Get-WkIntentTags) ->
// Get-WkIntentLockV2.ps1 (Get-WkIntentLockV2Reason, the gatherer call and the decision) -> Get-WkReflexLockState.ps1
// (the state). The pure decision is ./intent-lock/core.js, the state is ./intent-lock/gather.js. The refusal names
// the lock as "[intent-lock]" and says what to search, read or tag, exactly as the ps1 text does.
// Fail direction: no state, no transcript, an unknown tool class or a throw ALLOWS (returns "allow").
// Parity (ctx.parity, the corpus): the state is ctx.caseState and tags come from caseState.tags; the env gates
// (WK_INTENT_LOCK, wkappbot on PATH, WK_INTENT_SECTOR_EXEMPT) are live-only, as the ps1 oracle does not run them.
// INTERIM-REPORT NUDGE (intent-nudge.js): a live main-session turn with owner messages queued mid-turn gets ONE
// 'context' line per queue size (verdict context rides as PreToolUse additionalContext, contract.js runGuards).
// QUEUED-MESSAGE INTERIM GATE (queued-interim-gate.js, owner 2026-11-15 item 8): runs before the lock; while an owner
// message is queued with no assistant text reply since, every call but the knowledge set is refused (kill switch
// WK_QUEUED_GATE=0, breaker after 3 refusals in 10 minutes). Any error in it allows.
const os = require('os');
const path = require('path');
const fs = require('fs');
const crypto = require('crypto');
const { wkLap } = require('../../contract');
const core = require('./intent-lock/core');
const skillAccess = require('./intent-lock/skill-access');
const gather = require('./intent-lock/gather');
const readArm = require('./intent-lock/read-arm');
const { knowledgeOp } = require('../common/knowledge-op');
// Owner 2026-11-12 (item J): the intent lock arms only after the on-load lock passes (seam; logic in ./intent-lock/onload-gate.js).
const { onLoadRefuses } = require('./intent-lock/onload-gate');
const { nudgeOnce } = require('./intent-lock/intent-nudge');
const queuedGate = require('./intent-lock/queued-interim-gate');
// The live state of the last reasonFor() call in this process (each hook call is a new process); the nudge reads it.
let liveState = null;

// The skill stores the tags are read from, the JS twin of Get-WkSkillStoreRoots plus the sibling roots the ps1 entry adds.
// <repo>/skills stays first; a repo with no skills/ folder (aiportal-demo, 2026-11-09) falls back to the harness checkout
// that holds this guard, WKAPPBOT_KIH_ROOT, ~/.wk-harness and the live HQ, so its tag cover is never stuck at 0.
function skillRootsFor(repoRoot, env, home) {
  wkLap('intent-lock: skillRootsFor');
  const fs = require('fs');
  const e = env || process.env;
  const h = home || require('os').homedir();
  const harness = path.resolve(__dirname, '..', '..', '..', '..');
  const hq = [];
  if (e.WKAPPBOT_HQ) hq.push(path.join(e.WKAPPBOT_HQ, 'skills'));
  hq.push(path.join(h, '.local', 'share', 'wkappbot', 'wkappbot.hq', 'skills'), path.join('/opt', 'wkappbot', 'wkappbot.hq', 'skills'));
  const cands = [repoRoot ? path.join(String(repoRoot), 'skills') : '', path.join(harness, 'skills'),
    e.WKAPPBOT_KIH_ROOT ? path.join(e.WKAPPBOT_KIH_ROOT, 'skills') : '', path.join(h, '.wk-harness', 'skills')].concat(require('../common/skill-roots').resolverRoots({ cwdRepo: repoRoot, env: e, home: h }).filter((r) => r.kind !== 'hq-cache').map((r) => r.dir), hq);
  const out = [];
  for (const c of cands) {
    if (!c || out.includes(c)) continue;
    try { if (fs.statSync(c).isDirectory()) out.push(c); } catch (_) { /* absent store */ }
  }
  return out;
}

// Get-WkIntentLockV2Reason: the window, the tags and the decision for one tool call.
function v2Reason(rs, o) {
  wkLap('intent-lock: v2Reason');
  core.setSectorMode(o.plain);
  if (!rs || rs.Owners.length === 0) return '';
  const lastAcc = String(o.lastAcceptedTs || '');
  const st = core.getIntentPendingState(rs.Owners, rs.QueryRows, lastAcc);
  const all = rs.Owners.slice().sort(gather.byTs).map((x) => String(x.Text));
  // Read arm (owner 2026-11-19): after a passing search only reads of the skills it PRINTED in its top seven count (read-arm.js).
  const top7 = readArm.printedTopFor(rs.QueryRows, String(st.LastPassQuery));
  let tags3 = o.tagsFor(readArm.countedReads(rs.CompactReads, top7));
  tags3 = tags3.concat(readArm.outsideTags(rs.CompactReads, top7, o.tagsFor, String(st.LastPassQuery)));
  let exist = [];
  const em = /\bskill\s+edit\s+([a-z0-9][a-z0-9-]*)/is.exec(String(o.command || ''));
  if (em) exist = o.tagsFor([em[1]]);
  const cm = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+search\s+(.+)$/is.exec(String(o.command || ''));
  const curQ = cm ? cm[1] : '';
  const win = rs.AfterQueries.filter((q) => String(q).toLowerCase() !== curQ.toLowerCase());
  const lastPass = String(st.LastPassQuery);
  if (o.plain && lastPass) tags3 = tags3.concat(core.getV2Tokens(lastPass));
  return core.getIntentLockV3Decision({
    toolName: o.toolName,
    command: o.command,
    filePath: o.filePath,
    pendingTexts: st.PendingTexts,
    pendingQueries: st.PendingQueries,
    allOwnerTexts: all,
    allQueries: rs.Queries,
    lastPassQuery: lastPass,
    tags: tags3,
    editExistingTags: exist,
    compacted: rs.CompactFound,
    windowQueries: win,
    lastFailReason: st.LastFailReason,
    readTop7: top7 || [],
    repeatCount: rs.RepeatCount,
    cwd: o.cwd,
    repoRoot: o.repoRoot,
  }) || '';
}

// ON-LOAD READ EXEMPTION (owner emergency order 2026-11-27): a fresh sector's first reads of its briefing skills must
// pass before any search exists, or on-load can never come first. Only a Bash or PowerShell call whose trimmed command is
// `wkappbot skill read` of on-load, agent-on-load, a *reflection skill or the two root-reflex skills is allowed here.
const ONLOAD_READ_RX = /^wkappbot(?:\.exe)?\s+skill\s+read\s+(?:--\S+\s+(?:'[^']*'|"[^"]*"|\S+)\s+)*(?:on-load|agent-on-load|[a-z0-9-]*reflection|commanded-root-reflexes|spokesman-root-command-constitution)(?:\s|$)/i;
function onLoadReadAllowed(ctx) {
  wkLap('intent-lock: onLoadReadAllowed');
  try {
    const ti = (ctx && ctx.toolInput) || {};
    const cls = core.getIntentToolClass(ctx && ctx.toolName);
    if (cls !== 'Bash' && cls !== 'PowerShell') return false;
    const cmd = String(ti.command || (ctx && ctx.command) || '').trim();
    if (!knowledgeOp(ctx && ctx.toolName, cmd)) return false;
    return ONLOAD_READ_RX.test(cmd.trim());
  } catch (_) {
    return false;
  }
}

// The short line that replaces the full refusal for an owner message already refused in full.
const SHORT_LINE = "[intent-lock] still unpassed for the owner's newest message; run the RETRY LINE printed above (search, then read a top skill). -> wkappbot skill read intent-lock";

// DIET: the full refusal text for the first refusal of an owner message; SHORT_LINE for every later refusal of that SAME
// message with the SAME refusal text (a new reason prints in full again). The key is the newest owner row (ts + text) plus
// the refusal text. Any error, or no key, returns the full text (owner 2026-11-27 token diet: refusals were 46% of new tokens).
function dietText(ctx, full) {
  wkLap('intent-lock: dietText');
  try {
    if (!liveState || !ctx || !ctx.repoRoot || ctx.agentId) return full;
    const rs = gather.deriveState(liveState);
    if (!rs || !rs.Owners || rs.Owners.length === 0) return full;
    const newest = rs.Owners[rs.Owners.length - 1];
    const hash = crypto.createHash('sha1').update(String(newest.Ts) + '\n' + String(newest.Text) + '\n' + String(full)).digest('hex');
    const sid = String(ctx.sid || '').replace(/[^a-zA-Z0-9-]/g, '').slice(0, 64) || 'nosid';
    const dir = path.join(String(ctx.repoRoot), '.tmp', 'intent-lock-refusal-seen');
    const file = path.join(dir, sid + '.json');
    try {
      const seen = JSON.parse(fs.readFileSync(file, 'utf8'));
      if (seen && seen.hash === hash) return SHORT_LINE;
    } catch (_) { /* no state yet: first refusal of this run */ }
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(file, JSON.stringify({ hash: hash }));
    return full;
  } catch (_) {
    return full;
  }
}

// Get-WkIntentLockReason: '' (pass) or the refusal text.
function reasonFor(ctx) {
  wkLap('intent-lock: reasonFor');
  liveState = null; core.resetSearchNote();
  try {
    if (onLoadRefuses(ctx)) return '';
    const cls = core.getIntentToolClass(ctx.toolName);
    if (cls === '') return '';
    const input = ctx.input || {};
    const jp = ctx.parity ? '' : String(input.transcript_path || '');
    const plain = /[\\/]subagents[\\/]/i.test(jp) || ctx.agentId !== '';
    const ti = ctx.toolInput || {};
    const filePath = String(ti.file_path || ti.notebook_path || '');
    let rs;
    let lastAcc = '';
    let tagsFor;
    if (ctx.parity) {
      const cs = ctx.caseState || {};
      rs = gather.deriveState({ owners: cs.owners, queries: cs.queries, reads: cs.reads, compactTs: cs.compactTs, lastStopTs: cs.lastStopTs, agentId: ctx.agentId, sectorPath: '' });
      lastAcc = String(cs.lastAcceptedTs || '');
      tagsFor = (ids) => {
        wkLap('intent-lock: tagsFor');
        const out = [];
        for (const id of ids) { const t = cs.tags && cs.tags[id]; if (Array.isArray(t)) for (const x of t) out.push(String(x)); }
        return out;
      };
    } else {
      if (process.env.WK_INTENT_LOCK === '0') return '';
      if (!gather.onPath('wkappbot')) return '';
      if (process.env.WK_INTENT_SECTOR_EXEMPT === '1' && (ctx.agentId !== '' || /[\\/]subagents[\\/]/i.test(jp) || (process.env.wkharness_AGENT_MODEL || '') !== '')) return '';
      const st = gather.stateFromTranscript({ jsonlPath: jp, sessionId: ctx.sid, agentId: ctx.agentId });
      if (!st) return '';
      liveState = st;
      rs = gather.deriveState(st);
      lastAcc = String(st.lastAcceptedTs || '');
      const roots = skillRootsFor(ctx.repoRoot);
      tagsFor = (ids) => core.getIntentTags(ids, roots);
    }
    return v2Reason(rs, { toolName: cls, command: skillAccess.commandFor(ti, ctx.command), filePath, lastAcceptedTs: lastAcc, tagsFor, plain, cwd: ctx.cwd, repoRoot: ctx.repoRoot });
  } catch (_) {
    return '';
  }
}

// The queued-message interim gate: '' (pass) or the refusal text. Runs before reasonFor. Sectors and calls with no
// queued owner message pass here; any error passes.
function queuedRefusal(ctx) {
  wkLap('intent-lock: queuedRefusal');
  try {
    if (!ctx || ctx.agentId) return '';
    const input = ctx.input || {};
    const f = queuedGate.transcriptFacts(String(input.transcript_path || ''));
    if (!f.pendingSince) return '';
    const ti = ctx.toolInput || {};
    return queuedGate.decide({
      toolName: ctx.toolName,
      command: skillAccess.commandFor(ti, ctx.command),
      filePath: String(ti.file_path || ''),
      agentId: ctx.agentId,
      pendingSince: f.pendingSince,
      lastAssistantTextTs: f.lastAssistantTextTs,
      pendingCount: f.pendingCount,
      sessionId: ctx.sid,
    });
  } catch (_) {
    return '';
  }
}

// The interim-report nudge: '' or one line, once per queue size. Main session only (a sector has no owner to report to),
// and only when the live state carries queue rows. The memo file is keyed by session id: each hook call is a new process.
function nudgeFor(ctx) {
  wkLap('intent-lock: nudgeFor');
  try {
    if (!liveState || !ctx || ctx.agentId) return '';
    const sid = String(ctx.sid || '').replace(/[^a-zA-Z0-9-]/g, '').slice(0, 64) || 'nosid';
    const memoPath = path.join(os.tmpdir(), 'wk-intent-nudge-' + sid + '.json');
    return nudgeOnce({ rows: liveState.queueRows, turnFirstTs: liveState.turnFirstTs }, memoPath);
  } catch (_) {
    return '';
  }
}

module.exports = {
  name: 'intent-lock',
  event: 'pre',
  tag: 'intent-lock',
  order: 15,
  check(ctx) {
    wkLap('intent-lock: check');
    if (onLoadReadAllowed(ctx)) return { verdict: "allow" };
    const q = queuedRefusal(ctx);
    if (q) return { verdict: "deny", text: String(q) };
    const r = reasonFor(ctx);
    if (r) return { verdict: "deny", text: dietText(ctx, String(r)) };
    const n = nudgeFor(ctx) || core.getSearchNote();
    if (n) return { verdict: "context", text: n };
    return { verdict: "allow" };
  },
  v2Reason,
  skillRootsFor,
  reasonFor,
};
