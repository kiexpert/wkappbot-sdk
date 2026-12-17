'use strict';
// wkappbot skill read harness-stop-guard  # Usage: a Stop that refuses forever is a defect; this ends a Codex turn after 3 refusals
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus one seam in hub.js, a missing module keeps the old behaviour
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: codex-stop-release.selftest.js both directions
// codex-stop-release.js -- the Stop loop breaker for Codex (owner order 2026-12-17: no loop, always within budget).
// MEASURED (sector aaa7fab41312f4c19, real Codex 0.178 on a fresh lite install): every Stop was refused, Codex wrote each refusal back
// into its rollout as a user record <hook_prompt ...>, the intent lock counted that record as a NEW owner sentence, and the turn never
// ended (70 "hook: Stop Blocked" in 40 s). The Claude breakers key on markers a Codex rollout never carries (stopConsecutive finds
// no "Stop hook" marker), and the hub ignored stop_hook_active.
// RULE: for a Codex Stop payload (turn_id present, transcript_path is a rollout file) with stop_hook_active true, count the
// consecutive <hook_prompt user records at the END of the rollout (a real user message ends the run); at 3 or more refusals the
// hub releases the Stop (rc 0) and names it on stderr. The verdicts of every guard stay as they were; only the repeat is bounded.
// FAIL DIRECTION: any problem returns '' (no release), exactly the old behaviour; the Claude payload shape is never released here.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const fs = require('fs');

const MAX_REFUSALS = 3;
const TAIL_BYTES = 262144;

function isCodexStop(input) {
  wkLap('codex-stop-release: isCodexStop');
  const i = input || {};
  return String(i.hook_event_name || '') === 'Stop' && typeof i.turn_id === 'string' && i.turn_id !== '' && /rollout-[^\\/]*\.jsonl$/i.test(String(i.transcript_path || ''));
}

// text of a rollout user message record, '' for every other record
function userText(line) {
  wkLap('codex-stop-release: userText');
  let o;
  try { o = JSON.parse(line); } catch (_) { return null; }
  const p = o && o.payload && typeof o.payload === 'object' ? o.payload : o;
  if (!p || p.type !== 'message' || p.role !== 'user') return null;
  const c = p.content;
  if (typeof c === 'string') return c;
  if (Array.isArray(c)) return c.map(function (x) { return x && typeof x.text === 'string' ? x.text : ''; }).join('\n');
  return '';
}

// consecutive <hook_prompt user records at the end of the rollout (bounded tail read)
function trailingRefusals(file) {
  wkLap('codex-stop-release: trailingRefusals');
  let fd = -1;
  try {
    fd = fs.openSync(file, 'r');
    const size = fs.fstatSync(fd).size;
    const start = Math.max(0, size - TAIL_BYTES);
    const buf = Buffer.alloc(size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    const lines = buf.toString('utf8').split(/\r?\n/);
    if (start > 0) lines.shift();
    let n = 0;
    for (let k = lines.length - 1; k >= 0; k--) {
      if (!lines[k].trim()) continue;
      const t = userText(lines[k]);
      if (t === null) continue;
      if (t.indexOf('<hook_prompt') >= 0) n++; else break;
    }
    return n;
  } catch (_) { return 0; } finally { try { if (fd >= 0) fs.closeSync(fd); } catch (_) {} }
}

// release(input): '' = keep the verdict, else the stderr line that names the release
function release(input, opts) {
  wkLap('codex-stop-release: release');
  try {
    const o = opts || {};
    if (process.env.WKJS_NO_CODEX_STOP_RELEASE === '1') return '';
    if (!isCodexStop(input) || input.stop_hook_active !== true) return '';
    const n = trailingRefusals(String(input.transcript_path));
    const max = typeof o.max === 'number' ? o.max : MAX_REFUSALS;
    if (n < max) return '';
    return '[codex-stop-release] this Codex turn was refused ' + n + ' times in a row by the Stop hook; the Stop is released so the turn can end (no new verdict, the guards above keep every refusal they gave)';
  } catch (_) { return ''; }
}

module.exports = { release, isCodexStop, trailingRefusals, userText, MAX_REFUSALS };
