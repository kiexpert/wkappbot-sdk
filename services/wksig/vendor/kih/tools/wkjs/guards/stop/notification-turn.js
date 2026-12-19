'use strict';
// tools/wkjs/guards/stop/notification-turn.js -- notification-only Stop turn detector. CommonJS, zero npm deps, ASCII only.
// A notification-only turn: the owner's newest REAL message was answered by a Stop that the harness accepted, and only
// harness rows (cross-session message, SYSTEM NOTIFICATION, Subagent hand-back, ...) arrived after that answer. The
// skill-ref and intent-coverage gates skip such a turn and accept a short plain reply.
// RULE (literal, the twin of Get-WkStopNotificationTurn in the PowerShell harness; keep both in step):
//   owner row  = "type":"user", not isMeta, content is a string or has a text block that is non-empty, does not start
//                with '<', and does not match EXCL. A row with a tool_result block is never an owner row.
//   lastOwner  = index of the newest owner row; none => false.
//   accepted   = an "assistant" row after lastOwner with a text block and no tool_use block, followed later by a
//                "user" row that is NOT a Stop hook feedback row.
//   result     = accepted exists AND (replyText given => replyText.length <= MAX_REPLY_CHARS).
// FAIL DIRECTION: any throw returns false, so the gates stay (fail closed for the skip, never a new refusal).
// Length is UTF-16 code units (JS .length, PowerShell .Length), so both twins count the same.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) { /* standalone */ }

const EXCL = /Stop hook feedback|task-notification|cross-session-message|SYSTEM NOTIFICATION|Another Claude session sent a message|Subagent hand-back|agent-message from=|Your previous response had no visible output|MESSAGE FROM NON-USER SOURCE|Request interrupted by user/i;
const MAX_REPLY_CHARS = 1200;

function blocksOf(content) {
  wkLap('notificationTurn: blocksOf');
  return Array.isArray(content) ? content : [];
}

function realText(t) {
  wkLap('notificationTurn: realText');
  return typeof t === 'string' && t.trim() !== '' && !t.trim().startsWith('<') && !EXCL.test(t.trim());
}

function isToolResultRow(row) {
  wkLap('notificationTurn: isToolResultRow');
  const c = row && row.message ? row.message.content : undefined;
  return blocksOf(c).some((b) => b && b.type === 'tool_result');
}

function isOwnerRow(row) {
  wkLap('notificationTurn: isOwnerRow');
  if (!row || row.type !== 'user' || row.isMeta === true || !row.message) return false;
  const c = row.message.content;
  if (typeof c === 'string') return realText(c);
  const blocks = blocksOf(c);
  if (blocks.some((b) => b && b.type === 'tool_result')) return false;
  return blocks.some((b) => b && b.type === 'text' && realText(b.text));
}

function isStopFeedbackRow(row) {
  wkLap('notificationTurn: isStopFeedbackRow');
  const c = row.message ? row.message.content : undefined;
  const texts = typeof c === 'string' ? [c] : blocksOf(c).map((b) => (b && typeof b.text === 'string' ? b.text : ''));
  return texts.some((t) => t.indexOf('Stop hook feedback') !== -1);
}

function isTextOnlyAssistant(row) {
  wkLap('notificationTurn: isTextOnlyAssistant');
  if (!row || row.type !== 'assistant' || !row.message) return false;
  const blocks = blocksOf(row.message.content);
  if (blocks.some((b) => b && b.type === 'tool_use')) return false;
  return blocks.some((b) => b && b.type === 'text' && typeof b.text === 'string' && b.text.trim() !== '');
}

function parseRows(tail) {
  wkLap('notificationTurn: parseRows');
  const rows = [];
  for (const ln of tail.split('\n')) {
    const s = ln.trim();
    if (s === '') continue;
    try { rows.push(JSON.parse(s)); } catch (_) { /* a cut first line of a mid-file tail is not a row */ }
  }
  return rows;
}

function notificationTurn(tail, replyText) {
  wkLap('notificationTurn');
  try {
    if (typeof tail !== 'string' || tail === '') return false;
    const rows = parseRows(tail);
    let lastOwner = -1;
    for (let i = 0; i < rows.length; i++) { if (isOwnerRow(rows[i])) lastOwner = i; }
    // No owner row in the tail (a long notification stretch pushed it past the tail window): an accepted stop in the tail still
    // answered it, since an unanswered owner message would sit AFTER that stop. lastOwner stays -1 and every row after it counts.
    let accepted = false;
    for (let i = lastOwner + 1; i < rows.length && !accepted; i++) {
      if (!isTextOnlyAssistant(rows[i])) continue;
      for (let j = i + 1; j < rows.length; j++) {
        const r = rows[j];
        if (r && r.type === 'user' && !isStopFeedbackRow(r) && !isToolResultRow(r)) { accepted = true; break; }
      }
    }
    if (!accepted) return false;
    if (replyText !== undefined && replyText !== null && String(replyText).length > MAX_REPLY_CHARS) return false;
    return true;
  } catch (_) {
    return false;
  }
}

// In-flight work (owner 2026-11-16). Literal rule, the PowerShell twin must match it:
//   dispatch  = an assistant tool_use block whose name is Agent or Task; its id is the tool_use id.
//   DONE when (a) a LATER user row carries a tool_result block with tool_use_id equal to that id whose text does NOT
//             contain 'Async agent launched' (a foreground agent returned), or
//         (b) a LATER row of ANY type (user, queue-operation, attachment, ...) contains '<tool-use-id>ID</tool-use-id>'
//             (the task-notification of a finished background agent).
//   Any other dispatch is IN FLIGHT (a background dispatch whose tool_result says 'Async agent launched' with no
//   task-notification naming its id, or a dispatch with no result yet).
//   inFlightCount = number of dispatches not DONE. Fail direction: any throw returns 0 (never a new block).
const ASYNC_LAUNCHED = 'Async agent launched';

function resultText(block) {
  wkLap('notificationTurn: resultText');
  const c = block ? block.content : undefined;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.map((b) => (b && typeof b.text === 'string' ? b.text : '')).join('\n');
  return '';
}

function isDispatchBlock(b) {
  wkLap('notificationTurn: isDispatchBlock');
  return !!b && b.type === 'tool_use' && typeof b.id === 'string' && (b.name === 'Agent' || b.name === 'Task' || ((b.name === 'Bash' || b.name === 'PowerShell') && !!b.input && b.input.run_in_background === true && /^\s*(?:\S*[\/])?Agent\.cmd\b/.test(String(b.input.command || '')))); // seat 1202: a background Agent.cmd is the only dispatcher past 7 MB
}

function isDispatchDone(rows, i, id) {
  wkLap('notificationTurn: isDispatchDone');
  const tagged = '<tool-use-id>' + id + '</tool-use-id>';
  for (let j = i + 1; j < rows.length; j++) {
    const r = rows[j];
    // (b) task-notification carried by a queue-operation or attachment row (any row type other than user/assistant)
    if (r && r.type !== 'user' && r.type !== 'assistant' && JSON.stringify(r).indexOf(tagged) !== -1) return true;
    if (!r || r.type !== 'user' || !r.message) continue;
    const c = r.message.content;
    if (typeof c === 'string' && c.indexOf(tagged) !== -1) return true;
    for (const b of blocksOf(c)) {
      // seat 1202: a background Bash/PowerShell dispatch answers "Command running in background" (or "moved to the background"), never "Async agent launched"; that launch result is not a completion.
      if (b && b.type === 'tool_result' && b.tool_use_id === id && resultText(b).indexOf(ASYNC_LAUNCHED) === -1 && !/running in background|moved to the background/i.test(resultText(b))) return true;
      if (b && typeof b.text === 'string' && b.text.indexOf(tagged) !== -1) return true;
    }
  }
  return false;
}

function inFlightCount(tail) {
  wkLap('notificationTurn: inFlightCount');
  try {
    if (typeof tail !== 'string' || tail === '') return 0;
    const rows = parseRows(tail);
    let n = 0;
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      if (!r || r.type !== 'assistant' || !r.message) continue;
      for (const b of blocksOf(r.message.content)) {
        if (isDispatchBlock(b) && !isDispatchDone(rows, i, b.id)) n++;
      }
    }
    return n;
  } catch (_) {
    return 0;
  }
}

// 'skip'  = notification-only turn AND work in flight AND reply <= MAX_REPLY_CHARS (the gates are skipped as today)
// 'idle'  = notification-only turn AND nothing in flight (the skill-ref seam refuses with [nothing-in-flight])
// 'owner' = everything else, and every error
// 'full'  = notification-only turn AND nothing in flight AND reply names a skill read (the skill-ref seam accepts it only
//           when completionProof(reply) holds; every ordinary gate still runs). Owner order 2026-11-16.
function notificationVerdict(tail, replyText) {
  wkLap('notificationVerdict');
  try {
    // length-agnostic notification-only test: a FULL stop report is longer than MAX_REPLY_CHARS, and the 1200-char cap only limits the short plain pass
    if (!notificationTurn(tail)) return 'owner';
    const long = replyText !== undefined && replyText !== null && String(replyText).length > MAX_REPLY_CHARS;
    if (inFlightCount(tail) >= 1) return long ? 'owner' : 'skip';
    if (replyText !== undefined && replyText !== null && /skill read [A-Za-z0-9]/.test(String(replyText))) return 'full';
    return long ? 'owner' : 'idle';
  } catch (_) {
    return 'owner';
  }
}

// Measured completion proof (owner order 2026-11-16). True when the reply carries ONE of:
//   (1) a commit/merge sha: a run of 7 to 40 chars from [0-9a-f], bounded by non-alphanumerics, with >=1 digit and >=1 letter a-f;
//   (2) a run id with its conclusion: the word run or id, then within 12 chars 5+ digits, AND one of the words
//       success, failure, green, passed, conclusion, completed, cancelled anywhere in the reply;
//   (3) a registry/version read: the text 'npm view', or the word version followed by X.Y.Z digits.
// Errors fail closed (false): a proof that cannot be read never accepts a full report.
const RX_SHA = /(?<![A-Za-z0-9])(?=[0-9a-f]{7,40}(?![A-Za-z0-9]))(?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{7,40}(?![A-Za-z0-9])/;
const RX_RUN_ID = /\b(?:run|id)\b.{0,12}?\d{5,}/i;
const RX_CONCLUSION = /success|failure|green|passed|conclusion|completed|cancelled/i;
const RX_VERSION = /\bversion\b[^0-9\n]{0,12}\d+\.\d+\.\d+/i;
function completionProof(replyText) {
  wkLap('completionProof');
  try {
    const t = String(replyText === undefined || replyText === null ? '' : replyText);
    if (RX_SHA.test(t)) return true;
    if (RX_RUN_ID.test(t) && RX_CONCLUSION.test(t)) return true;
    if (t.indexOf('npm view') !== -1 || RX_VERSION.test(t)) return true;
    return false;
  } catch (_) {
    return false;
  }
}

module.exports = { name: 'notification-turn', notificationTurn, isOwnerRow, MAX_REPLY_CHARS, inFlightCount, notificationVerdict, completionProof };
