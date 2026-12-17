'use strict';
// tools/wkjs/guards/pre/intent-lock/harness-notice.js -- a user row that is not the owner's real prompt is no owner sentence.
// Two judges, both called from gather.js rowsFromTranscript on each user row:
//   isNonOwnerUserRow(row): the ROW is not a real prompt -- isMeta true, sourceToolUseID or toolUseResult present, a content
//     array with a tool_result part, or the Skill tool's expanded skill body ("Base directory for this skill: ...").
//   isHarnessNotice(text): the TEXT is a harness notice -- the "[Your previous response had no visible output ...]" nudge, a
//     bracketed "[Stop hook feedback: ...]", a "[SYSTEM NOTIFICATION ...]", or a line starting "Stop hook feedback:".
// Shape for notices: the WHOLE text starts with "[" and ends with "]" and begins with a notice head, or the text starts with the
// line. A real owner sentence that merely CONTAINS a notice or skill-body head in its middle is not excluded.
const C = require('../../../contract');

const BRACKET_HEAD = /^\[(Your previous response had no visible output|Stop hook feedback|SYSTEM NOTIFICATION)/;
const LINE_HEAD = /^(Stop hook feedback:|\[SYSTEM NOTIFICATION - NOT USER INPUT\])/;
const SKILL_BODY_HEAD = /^Base directory for this skill:/;
// Claude Code bash mode (2026-11-26 field report): the user types "!cmd"; it queues as "!cmd" and is delivered as a
// <bash-input> row followed by <bash-stdout>/<bash-stderr> rows. A shell command is not an owner sentence. "!" must be
// followed directly by a command character, so "!!! 빨리" or "! 이것" stays owner text.
const SHELL_MODE_HEAD = /^(?:![A-Za-z0-9._\/~$-]|<bash-(?:input|stdout|stderr)>)/;

function isShellModeInput(text) {
  C.wkLap('intent-lock: isShellModeInput');
  return SHELL_MODE_HEAD.test(String(text === null || text === undefined ? '' : text).trim());
}

// A multi-line owner row (a queued batch delivered as one row) can carry a bash-mode line between his sentences:
// drop just those lines and keep the rest of his words (seat 1127: a bang-npm line was owed a search).
function stripShellModeLines(text) {
  C.wkLap('intent-lock: stripShellModeLines');
  const s = String(text === null || text === undefined ? '' : text);
  if (s.indexOf('\n') < 0) return s;
  return s.split('\n').filter((ln) => !isShellModeInput(ln)).join('\n');
}

function isHarnessNotice(text) {
  C.wkLap('intent-lock: isHarnessNotice');
  const t = String(text === null || text === undefined ? '' : text).trim();
  if (!t) return false;
  if (isShellModeInput(t)) return true;
  if (LINE_HEAD.test(t)) return true;
  return t.startsWith('[') && t.endsWith(']') && BRACKET_HEAD.test(t);
}

// The row itself, before its text is read: metadata, tool results and the Skill tool's expanded body are never the owner's words.
function isNonOwnerUserRow(row) {
  C.wkLap('intent-lock: isNonOwnerUserRow');
  if (!row || typeof row !== 'object') return false;
  if (row.isMeta === true) return true;
  if (row.sourceToolUseID || row.toolUseResult) return true;
  const content = row.message && row.message.content;
  if (Array.isArray(content) && content.some((x) => x && x.type === 'tool_result')) return true;
  const text = typeof content === 'string' ? content : (Array.isArray(content) ? content.filter((x) => x && x.type === 'text' && typeof x.text === 'string').map((x) => x.text).join('\n') : '');
  return SKILL_BODY_HEAD.test(String(text).trim());
}

module.exports = { isHarnessNotice, isNonOwnerUserRow, isShellModeInput, stripShellModeLines };
