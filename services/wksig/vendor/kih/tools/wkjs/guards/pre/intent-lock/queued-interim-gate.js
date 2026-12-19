'use strict';
const { wkLap } = require('../../../contract');
// queued-interim-gate.js -- TIME LADDER gate module (owner 2026-12-06 order 8).
// Owner ask (item 8, 2026-11-15, corrected 2026-12-06): while a queued owner message exists and no assistant TEXT reply has landed since it
// arrived, track the wait time:
//   - Under 180 seconds: refuse most tool calls EXCEPT: wkappbot skill read/search, Write/Edit of .tmp/draft*.md, stop-lint, MCP send_message.
//   - At 180 seconds or more: refuse EVERY tool call EXCEPT: Bash wk-stop-lint.ps1, Write/Edit of .tmp/draft*.md, bare git status.
// The gate clears when an assistant text reply lands after the queued message.
// Pure decide() plus one transcript reader. Fail direction: bad input or an unreadable transcript ALLOWS.
// Main session only: a sector (agentId set) has no owner to report to, so it is never gated here.
// Kill switch: WK_QUEUED_GATE=0 turns the gate off (decide allows).
// Breaker: after 3 refusals within 10 minutes for one session the 4th call is allowed. The count is a small json file
// under os.tmpdir() (or input.breakerDir) keyed by session id; a reply that clears the gate removes it.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { isShellModeInput } = require('./harness-notice');
// Owner 2026-11-27: the shared whole-command predicate; it was called below but never imported, so the
// ReferenceError made the gate fail open on every skill command.
const { knowledgeOp } = require('../../common/knowledge-op');

const ALLOW = '';
// Owner 2026-12-06 TIME LADDER: under 180s, skill reads/searches and draft writes pass; at 180s+ only strict exemptions.
const KNOWLEDGE_RX = /^\s*wkappbot(?:\.exe)?\s+skill\s+(?:read|search)\b/i;
const STOP_LINT_RX = /wk-stop-lint\.ps1\b/i;
// Owner 2026-11-27 (own draft path): any .tmp file whose name holds "draft" and ends in .md or .txt, at any depth under .tmp.
const DRAFT_RX = /(?:^|[\\/])\.tmp[\\/](?:[^\\/]+[\\/])*[^\\/]*draft[^\\/]*\.(?:txt|md)$/i;
// Owner 2026-12-06: at 180s+, only specific tools pass; MCP send_message is REMOVED from the under-180s exemption.
const EXEMPT_TOOLS_SHORT = /^(?:mcp__claude-code-remote__send_message)$/;
const WRITE_TOOLS = /^(?:Write|Edit|MultiEdit)$/;
const SHELL_TOOLS = /^(?:Bash|PowerShell)$/;
const GIT_STATUS_RX = /^\s*git\s+status\s*$/i;
// Owner 2026-12-07 (spokesman relay): the Stop hook demands a commit, a push and a healed skill before a turn may end, so those classes pass the gate
// at both tiers or the two deadlock each other. One whole command only: quoted text is stripped, then no chain, pipe, redirect or substitution may remain.
const GIT_LAND_RX = /^\s*git(?:\s+-C\s+\S+)?\s+(?:add|commit|push)\b/i;
const WKPUSH_RX = /^\s*(?:bash\s+)?(?:\S*[\\/])?wkpush\.sh\b/i;
function plainOneCommand(command) {
  wkLap('queued-interim-gate: plainOneCommand');
  const bare = String(command).replace(/'[^']*'|"(?:[^"\\]|\\.)*"/g, '""');
  return !/[;&|`<>\n\r$]/.test(bare);
}
function landing(command) {
  wkLap('queued-interim-gate: landing');
  return (GIT_LAND_RX.test(command) || WKPUSH_RX.test(command)) && plainOneCommand(command);
}
// Owner 2026-12-06: the Stop hook demands a like before a turn may end, so a like stays open past 180 s or the gate deadlocks.
const LIKE_RX = /^\s*wkappbot(?:\.exe)?\s+skill\s+edit\s+[\w.-]+\s+--like\b/i;
const TAIL_BYTES = 2 * 1024 * 1024;
const NOTIFY_TOOLS = /^(?:ReadNotifications|ToolSearch)$/;  // seat 1209: ToolSearch only loads a deferred tool's schema; refusing it kept seat 1210 from even loading ReadNotifications
const BREAKER_LIMIT = 3;
const BREAKER_WINDOW_MS = 10 * 60 * 1000;
const TIME_LADDER_MS = 180 * 1000;  // 180 seconds

function refusalText(n, secondsWaited) {
  wkLap('queued-interim-gate: refusalText');
  const mins = Math.round(secondsWaited / 60);
  const minStr = mins < 1 ? 'less than a minute' : mins === 1 ? '1 minute' : mins + ' minutes';
  return '[queued-interim-gate] queued owner message unanswered for ' + minStr + ': end this turn now with a 2-line Korean interim reply (done, next).';
}

function active(pendingSince, lastAssistantTextTs) {
  wkLap('queued-interim-gate: active');
  const p = Date.parse(String(pendingSince || ''));
  if (Number.isNaN(p)) return false;
  if (!lastAssistantTextTs) return true;
  const a = Date.parse(String(lastAssistantTextTs));
  return Number.isNaN(a) ? true : a < p;
}

// Owner 2026-12-06: time ladder applies here - under 180s, more exemptions; at 180s+, only strict ones.
function exempt(toolName, timeElapsedMs) {
  wkLap('queued-interim-gate: exempt');
  if (timeElapsedMs >= TIME_LADDER_MS) {
    // At 180s+: only Bash wk-stop-lint, Write/Edit of draft files, and git status pass through.
    // All other tool names are refused at this tier.
    return false;  // exemptions are checked separately for 180s+ tier
  } else {
    // Under 180s: existing exemptions (skill read/search, draft writes, stop-lint)
    if (EXEMPT_TOOLS_SHORT.test(toolName)) return true;
    return false;  // further checks happen at call site
  }
}

function exemptShellUnder180(command) {
  wkLap('queued-interim-gate: exemptShellUnder180');
  return knowledgeOp('Bash', command) || STOP_LINT_RX.test(command) || landing(command);
}

function exemptShell180Plus(command) {
  wkLap('queued-interim-gate: exemptShell180Plus');
  // At 180s+: only wk-stop-lint.ps1 and git status pass
  return STOP_LINT_RX.test(command) || GIT_STATUS_RX.test(command) || (LIKE_RX.test(command) && !/[;&|`$<>]/.test(command)) || knowledgeOp('Bash', command) || landing(command);
}

// Breaker state: one json file per session, holding the timestamps (ms) of recent refusals.
function breakerFile(sid, dir) {
  wkLap('queued-interim-gate: breakerFile');
  const s = String(sid || '').replace(/[^a-zA-Z0-9-]/g, '').slice(0, 64);
  if (!s) return '';
  return path.join(dir || os.tmpdir(), 'wk-queued-gate-breaker-' + s + '.json');
}

function breakerRead(file) {
  wkLap('queued-interim-gate: breakerRead');
  try {
    const o = JSON.parse(fs.readFileSync(file, 'utf8'));
    return Array.isArray(o.refusals) ? o.refusals.map(Number).filter((n) => n > 0) : [];
  } catch (_) {
    return [];
  }
}

function breakerWrite(file, refusals) {
  wkLap('queued-interim-gate: breakerWrite');
  try { fs.writeFileSync(file, JSON.stringify({ refusals: refusals })); } catch (_) { /* unwritable: fail open below */ }
}

function breakerClear(file) {
  wkLap('queued-interim-gate: breakerClear');
  try { fs.unlinkSync(file); } catch (_) { /* already gone */ }
}

// Returns '' when the breaker lets this call through (3 refusals already inside the window), else the refusal text.
function refuseWithBreaker(text, input) {
  wkLap('queued-interim-gate: refuseWithBreaker');
  const bf = breakerFile(input.sessionId, input.breakerDir);
  if (!bf) return text;
  const now = Number(input.nowMs) || Date.now();
  const recent = breakerRead(bf).filter((t) => now - t < BREAKER_WINDOW_MS);
  if (recent.length >= BREAKER_LIMIT) { breakerWrite(bf, recent); return ALLOW; }
  recent.push(now);
  breakerWrite(bf, recent);
  return text;
}

// Owner 2026-12-06 TIME LADDER: compute seconds waited and decide exemption based on tier.
// input: { toolName, command, filePath, agentId, pendingSince, lastAssistantTextTs, pendingCount, sessionId, breakerDir, nowMs }
// returns '' (allow) or the refusal text.
function decide(input) {
  wkLap('queued-interim-gate: decide');
  try {
    if (String(process.env.WK_QUEUED_GATE || '') === '0') return ALLOW;
    if (!input || typeof input !== 'object') return ALLOW;
    if (String(input.agentId || '') !== '') return ALLOW;

    const toolName = String(input.toolName || '');
    const command = String(input.command || '');
    const filePath = input.filePath;
    const now = Number(input.nowMs) || Date.now();
    const pendingTime = Date.parse(String(input.pendingSince || ''));
    const timeElapsedMs = Number.isNaN(pendingTime) ? 0 : now - pendingTime;

    if (!input.pendingSince || input.pendingCount === 0 || !active(input.pendingSince, input.lastAssistantTextTs)) {
      const bf = breakerFile(input.sessionId, input.breakerDir);
      if (bf) breakerClear(bf);
      return ALLOW;
    }

    // Owner 2026-12-07: ReadNotifications is how a queued notification is cleared, so it always passes, at every tier.
    if (NOTIFY_TOOLS.test(toolName)) return ALLOW;
    // Check tool/command against time-ladder exemptions
    if (timeElapsedMs >= TIME_LADDER_MS) {
      // At 180s+: strict exemptions only
      if (SHELL_TOOLS.test(toolName)) {
        if (exemptShell180Plus(command)) return ALLOW;
      } else if (WRITE_TOOLS.test(toolName)) {
        if (DRAFT_RX.test(String(filePath || ''))) return ALLOW;
      }
      // All other calls are refused at 180s+
      const secondsWaited = Math.round(timeElapsedMs / 1000);
      return refusalText(Number(input.pendingCount) || 1, secondsWaited);  // no breaker past 180 s (owner 2026-12-06)
    } else {
      // Under 180s: original exemptions
      if (exempt(toolName, timeElapsedMs)) return ALLOW;
      if (SHELL_TOOLS.test(toolName)) {
        if (exemptShellUnder180(command)) return ALLOW;
      } else if (WRITE_TOOLS.test(toolName)) {
        if (DRAFT_RX.test(String(filePath || ''))) return ALLOW;
      }
      // Refuse with original text under 180s
      return refuseWithBreaker(refusalText(Number(input.pendingCount) || 1, Math.round(timeElapsedMs / 1000)), input);
    }
  } catch (_) {
    return ALLOW;
  }
}

function textOf(content) {
  wkLap('queued-interim-gate: textOf');
  if (typeof content === 'string') return content;
  if (!Array.isArray(content)) return '';
  return content.filter((x) => x && x.type === 'text' && typeof x.text === 'string').map((x) => x.text).join(' ');
}

function isNotificationText(t) {
  wkLap('queued-interim-gate: isNotificationText');
  // Owner 2026-12-07: a queued cross-session notification or system task event is not an owner message.
  return /\[SYSTEM NOTIFICATION|NOT USER INPUT|<task-notification|<system-reminder|queued-remote-notifications|task-type>/i.test(String(t));
}

function keyOf(t) {
  wkLap('queued-interim-gate: keyOf');
  return String(t).replace(/\s+/g, ' ').trim().slice(0, 1000);
}

// Reads the newest TAIL_BYTES of a transcript. Returns { pendingSince, pendingCount, lastAssistantTextTs }.
// pendingSince = ts of the oldest enqueued owner message that no user row has delivered yet.
function transcriptFacts(jsonlPath) {
  wkLap('queued-interim-gate: transcriptFacts');
  const none = { pendingSince: '', pendingCount: 0, lastAssistantTextTs: '' };
  let fd = null;
  try {
    if (!jsonlPath || !fs.existsSync(jsonlPath)) return none;
    fd = fs.openSync(jsonlPath, 'r');
    const size = fs.fstatSync(fd).size;
    const start = Math.max(0, size - TAIL_BYTES);
    const buf = Buffer.alloc(size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    const lines = buf.toString('utf8').split('\n');
    if (start > 0) lines.shift();
    const pending = [];
    let lastAsst = '';
    for (const ln of lines) {
      if (!ln.trim()) continue;
      if (ln.indexOf('"queue-operation"') === -1 && ln.indexOf('"user"') === -1 && ln.indexOf('"assistant"') === -1) continue;
      let o = null;
      try { o = JSON.parse(ln); } catch (_) { continue; }
      if (!o || typeof o !== 'object') continue;
      const ts = String(o.timestamp || '');
      if (o.type === 'queue-operation' && o.operation === 'enqueue' && typeof o.content === 'string') {
        const t = keyOf(o.content);
        if (t && !t.startsWith('<') && !isNotificationText(t) && !isShellModeInput(t)) pending.push({ key: t, ts });  // a queued !cmd is a shell command, not an owner message
      } else if (o.type === 'user' && o.message) {
        const k = keyOf(textOf(o.message.content));
        const i = pending.findIndex((p) => p.key === k);
        if (i !== -1) pending.splice(i, 1);
        else if (k) { for (let j = pending.length - 1; j >= 0; j--) if (k.indexOf(pending[j].key) !== -1) pending.splice(j, 1); }  // a batch delivered as one multi-line row delivers each of its queued lines (seat 1127)
      } else if (o.type === 'assistant' && o.message && textOf(o.message.content).trim() !== '') {
        lastAsst = ts;
      }
    }
    if (pending.length === 0) return Object.assign({}, none, { lastAssistantTextTs: lastAsst });
    const oldest = pending.reduce((a, b) => (Date.parse(b.ts) < Date.parse(a.ts) ? b : a));
    return { pendingSince: oldest.ts, pendingCount: pending.length, lastAssistantTextTs: lastAsst };
  } catch (_) {
    return none;
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) { /* closed */ } }
  }
}

module.exports = { decide, transcriptFacts, refusalText, active, exempt, isNotificationText };
