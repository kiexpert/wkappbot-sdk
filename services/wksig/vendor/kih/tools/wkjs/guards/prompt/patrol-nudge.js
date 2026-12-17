'use strict';
const fs = require('fs');
const { wkLap } = require('../../contract');
// tools/wkjs/guards/prompt/patrol-nudge.js -- nudge only, never a block (spokesman 1204 item 7, owner 2026-12-04: the
// spokesman did not patrol its child root for six hours). On UserPromptSubmit, when this session has created child
// sessions (a create_session tool_use in its transcript) and its newest list_sessions, get_session or list_events call is
// older than 60 minutes, print ONE line:
//   [patrol-nudge] no patrol for N min; run list_sessions children true and read each child post_turn_summary
// With no patrol call at all the clock starts at the first create_session. No create_session row: never nudges.
// Fail-open: an unreadable transcript, a parse error or any throw allows silently.

const TAG = 'patrol-nudge';
const LIMIT_MIN = 60;
const MAX_BYTES = 64 * 1024 * 1024;
const CREATE_RX = /create_session/;
const PATROL_RX = /(?:list_sessions|get_session|list_events)/;

function toolNames(row) {
  wkLap('patrol-nudge: toolNames');
  const out = [];
  const content = row && row.message && Array.isArray(row.message.content) ? row.message.content : [];
  for (const b of content) {
    if (b && b.type === 'tool_use' && typeof b.name === 'string') out.push(b.name);
  }
  return out;
}

// scan: the transcript text -> { created: bool, firstCreateMs, lastPatrolMs } (ms are 0 when absent or unparseable).
function scan(text) {
  wkLap('patrol-nudge: scan');
  const r = { created: false, firstCreateMs: 0, lastPatrolMs: 0 };
  if (!CREATE_RX.test(text)) return r;
  for (const line of text.split('\n')) {
    const isCreate = CREATE_RX.test(line);
    const isPatrol = PATROL_RX.test(line);
    if (!isCreate && !isPatrol) continue;
    let row;
    try { row = JSON.parse(line); } catch (_) { continue; }
    const ms = Date.parse(String((row && row.timestamp) || ''));
    for (const n of toolNames(row)) {
      if (/(?:^|__)create_session$/.test(n)) {
        r.created = true;
        if (Number.isFinite(ms) && (!r.firstCreateMs || ms < r.firstCreateMs)) r.firstCreateMs = ms;
      } else if (/(?:^|__)(?:list_sessions|get_session|list_events)$/.test(n)) {
        if (Number.isFinite(ms) && ms > r.lastPatrolMs) r.lastPatrolMs = ms;
      }
    }
  }
  return r;
}

// minutesSincePatrol: null when no nudge is owed, else the whole minutes since the newest patrol call (or first create).
function minutesSincePatrol(text, nowMs) {
  wkLap('patrol-nudge: minutesSincePatrol');
  const s = scan(text);
  if (!s.created) return null;
  const ref = s.lastPatrolMs || s.firstCreateMs;
  if (!ref) return null;
  const min = Math.floor((nowMs - ref) / 60000);
  return min > LIMIT_MIN ? min : null;
}

function readTranscript(p) {
  wkLap('patrol-nudge: readTranscript');
  try {
    if (!p || !fs.existsSync(p)) return '';
    if (fs.statSync(p).size > MAX_BYTES) return '';
    return fs.readFileSync(p, 'utf8');
  } catch (_) { return ''; }
}

function nudgeLine(min) {
  wkLap('patrol-nudge: nudgeLine');
  return `[${TAG}] no patrol for ${min} min; run list_sessions children true and read each child post_turn_summary`;
}

// CLI for .claude/hooks/user-prompt-submit.sh (stdout there is model context): hook JSON on stdin, the one line on stdout or nothing.
if (require.main === module) {
  try {
    const input = JSON.parse(fs.readFileSync(0, 'utf8') || '{}');
    const text = input.agent_id ? '' : readTranscript(String(input.transcript_path || ''));
    const min = text ? minutesSincePatrol(text, Date.now()) : null;
    if (min !== null) process.stdout.write(nudgeLine(min) + '\n');
  } catch (_) { /* fail-open: print nothing */ }
}

module.exports = {
  name: 'patrol-nudge',
  event: 'prompt',
  tag: TAG,
  order: 90,
  minutesSincePatrol,
  scan,
  check(ctx) {
    wkLap('patrol-nudge: check');
    try {
      const input = ctx.input || {};
      if (input.agent_id) return { verdict: 'allow' };
      const text = readTranscript(String(input.transcript_path || ''));
      if (!text) return { verdict: 'allow' };
      const nowMs = Number.isFinite(ctx.nowMs) ? ctx.nowMs : Date.now();
      const min = minutesSincePatrol(text, nowMs);
      if (min === null) return { verdict: 'allow' };
      return { verdict: 'context', text: `[${TAG}] no patrol for ${min} min; run list_sessions children true and read each child post_turn_summary` };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
};
