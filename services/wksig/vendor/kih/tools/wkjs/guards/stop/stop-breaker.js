// wkappbot skill read harness-stop-guard  # Usage: the Stop heartbeat and citation-refusal breaker, JS twin of wkharness-claude-stop.ps1 (breaker block, heartbeat block)
// wkappbot skill read proto-to-live-wiring  # Impl: module plus one seam; ROOT wires canonical tools/wkjs/guards/stop/
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: stop-breaker.selftest.js run from a scratch layout
// stop-breaker: two Stop duties with pure functions over an injected directory and clock.
// heartbeat() appends one JSON row to <cwd>/.tmp/hook-blocks.jsonl on every Stop block.
// breaker() counts citation refusals per session, or per SubagentStop agent, inside a 45 minute window.
// Session allows its 6th refusal in a row; an agent allows its 4th. A pass clears the count.
// Every error fails open. Zero npm dependencies. Node 18+ CommonJS.
'use strict';

let wkLap = function () {};
for (const p of ['../../contract', '../../tools/wkjs/contract']) {
  try { const c = require(p); if (c && typeof c.wkLap === 'function') { wkLap = c.wkLap; break; } } catch (_) {}
}
const fs = require('fs');
const path = require('path');

const SESSION_MAX = 6;
const AGENT_MAX = 4;
const WINDOW_MINUTES = 45;
const LOOP_FROM = 3;
const MSG_CUT = 200;

// Math.Round as PowerShell does it by default: a exact half goes to the even neighbour.
function roundHalfEven(x) {
  wkLap('stop-breaker: roundHalfEven');
  const f = Math.floor(x);
  const d = x - f;
  if (d > 0.5) return f + 1;
  if (d < 0.5) return f;
  return f % 2 === 0 ? f : f + 1;
}

// One heartbeat row, appended to <cwd>/.tmp/hook-blocks.jsonl. Returns the row, or null on any error.
function heartbeat(opts) {
  wkLap('stop-breaker: heartbeat');
  try {
    const o = opts || {};
    const cwd = String(o.cwd || '');
    const now = o.now == null ? Date.now() : o.now;
    const row = {
      ts: new Date(now).toISOString(),
      guard: 'harness-stop-guard',
      module: '',
      tool: 'Stop',
      cmd: '',
      model: '',
      cwd: cwd,
      callstack: '',
      msg: String(o.reason == null ? '' : o.reason).slice(0, MSG_CUT),
    };
    fs.appendFileSync(path.join(cwd, '.tmp', 'hook-blocks.jsonl'), JSON.stringify(row) + '\n', 'utf8');
    return row;
  } catch (_) {
    return null;
  }
}

// True when the Stop caller is a SubagentStop with an agent id (a sector).
function isAgentCaller(opts) {
  wkLap('stop-breaker: isAgentCaller');
  const o = opts || {};
  return o.hookEvent === 'SubagentStop' && !!o.agentId;
}

// Count key: agent-<id> for a sector, else the session id. Keeps the two counts apart.
function breakerKey(opts) {
  wkLap('stop-breaker: breakerKey');
  const o = opts || {};
  if (isAgentCaller(o)) return 'agent-' + String(o.agentId);
  return String(o.sessionId || '');
}

// Prior state {count, first} in ms, or null when the file is missing, corrupt or has no valid stamp.
function readState(file) {
  wkLap('stop-breaker: readState');
  try {
    const b = JSON.parse(fs.readFileSync(file, 'utf8'));
    const count = Number(b && b.count);
    const first = Date.parse(String(b && b.firstUtc));
    if (Number.isInteger(count) && count >= 1 && Number.isFinite(first)) return { count: count, first: first };
  } catch (_) {}
  return null;
}

// The loop nudge, byte for byte as Get-WkStopLoopNudge emits it. Below the threshold the reason passes unchanged.
function loopNudge(count, minutes, reason, lintPath) {
  wkLap('stop-breaker: loopNudge');
  const base = String(reason == null ? '' : reason);
  if (count < LOOP_FROM) return base;
  const head = "[stop-loop-breaker] This is citation refusal " + count + " in " + roundHalfEven(minutes) + " minutes. Resending a reworded report is the loop. Stop and do this once: (1) write the draft to .tmp/draft.md and run pwsh -NoProfile -File " + lintPath + " -DraftFile .tmp/draft.md -SessionId YOUR_SESSION_UUID (the printed path is this machine's, so it works on Windows, Linux and macOS and from every repo), it lists every paragraph failure at once; (2) per paragraph pick the quote sentence FIRST from the skill you used this turn and write that sentence itself in quotation marks inside a paragraph that stays in the owner's language (Korean haeyo-che for the owner; never switch the whole report to English); (3) one different core skill per paragraph and no other skill id in prose; (4) after a refusal take a NEW quote from a different step because the refused one is burned. -> wkappbot skill read sonnet-reflection --keep THE SONNET REPERTOIRE THAT RUINED THE REFLEX BODY";
  return head + "\n\n" + base;
}

// One citation refusal, or a pass. Returns { action: pass|block|allow, count, reason, log? }.
// block: the refusal stands (reason may carry the loop nudge). allow: the max is reached, the stop goes through.
function breaker(opts) {
  wkLap('stop-breaker: breaker');
  const o = opts || {};
  const agent = isAgentCaller(o);
  const max = agent ? AGENT_MAX : SESSION_MAX;
  const now = o.now == null ? Date.now() : o.now;
  const reason = String(o.reason == null ? '' : o.reason);
  const sid = String(o.sessionId || '');
  const file = path.join(String(o.dir || ''), 'wkstop-citebreaker-' + breakerKey(o) + '.json');
  if (o.pass) {
    try { fs.rmSync(file, { force: true }); } catch (_) {}
    return { action: 'pass', count: 0, reason: reason };
  }
  let count = 1;
  let first = now;
  const prev = readState(file);
  if (prev && (now - prev.first) / 60000 <= WINDOW_MINUTES) { count = prev.count + 1; first = prev.first; }
  if (count >= max) {
    try { fs.rmSync(file, { force: true }); } catch (_) {}
    return { action: 'allow', count: count, reason: reason, log: '[stop-breaker] allowed after ' + count + ' citation refusals session=' + sid };
  }
  try { fs.writeFileSync(file, JSON.stringify({ count: count, firstUtc: new Date(first).toISOString() }), 'utf8'); } catch (_) {}
  if (agent) return { action: 'block', count: count, reason: reason };
  const out = { action: 'block', count: count, reason: loopNudge(count, (now - first) / 60000, reason, o.lintPath || path.join(__dirname, 'wk-stop-lint.ps1')) };
  if (count === LOOP_FROM) out.log = '[stop-loop] 3 citation refusals in a row session=' + sid;
  return out;
}

// Stop-hook check entry. The breaker needs the refused reason, which the JS chain does not hand to a Stop guard yet,
// so this entry is inert: it always returns null (allow). Without it the hub skips the module, since it filters on typeof check.
function check(ctx) {
  wkLap('stop-breaker: check');
  return null;
}

module.exports = { name: 'stop-breaker', event: 'stop', tag: 'stop-breaker', order: 95, check, heartbeat, breaker, loopNudge, breakerKey, roundHalfEven, SESSION_MAX, AGENT_MAX, WINDOW_MINUTES };
