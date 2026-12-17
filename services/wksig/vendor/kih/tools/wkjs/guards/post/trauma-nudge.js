'use strict';
// PROTO (not wired) - JS twin of the B18 trauma-queue nudge in tools/wkharness-claude-post.ps1 lines 754-771.
// Event: post. Reads <home>/.claude/trauma-reflex-opus-review-queue.jsonl (ps1 line 757, under USERPROFILE). Each line is
// parsed as JSON (ps1 lines 760-764). A line whose status is 'pending' is counted (ps1 line 763). The ps1 -eq comparison
// ignores case, so 'PENDING' counts too. When the count is above zero (ps1 line 766), the notice (ps1 line 767) is returned as text.
// The ps1 gate is the wkharness_SELFTEST env var only (line 755), and the twin reads that env var the same way.
// Differences from the ps1: the ps1 has no event check here, so it still reads the queue with no event. A null ctx in this
// twin fails open with no read, so the selftest never reads a real home folder. ctx.homeDir is the test seam; default os.homedir().
// Fail-open: any throw returns allow with no text.

const fs = require('fs');
const os = require('os');
const path = require('path');
const psInput = require('./ps-input.js');

let wkLap = function () {};
try {
  const c = require('../../contract.js');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) { /* no-op mark */ }

const TAG = 'trauma-nudge';
const QUEUE_REL = path.join('.claude', 'trauma-reflex-opus-review-queue.jsonl'); // ps1 line 757

// The home folder. ctx.homeDir is the test seam; otherwise the OS home folder.
function homeOf(ctx) {
  wkLap('trauma-nudge: homeOf');
  return String((ctx && ctx.homeDir) || os.homedir());
}

// ps1 line 757: the queue file under the home folder.
function queuePath(ctx) {
  wkLap('trauma-nudge: queuePath');
  return path.join(homeOf(ctx), QUEUE_REL);
}

// ps1 lines 760-765: count the lines whose parsed status is 'pending'. A line that does not parse counts as nothing.
function countPending(text) {
  wkLap('trauma-nudge: countPending');
  let n = 0;
  for (const line of String(text).split(/\r\n|\r|\n/)) { // ReadLines also ends a line at a lone CR
    try {
      const entry = JSON.parse(line);
      if (!entry || typeof entry !== 'object' || Array.isArray(entry)) continue;
      const v = psInput.prop(entry, 'status'); // $_trEntry.status finds the key ignoring case
      const status = v === undefined || v === null ? '' : psInput.psString(v);
      if (status.toLowerCase() === 'pending') n++;
    } catch (_) { /* ps1 ConvertFrom-Json -ErrorAction SilentlyContinue */ }
  }
  return n;
}

// [System.IO.File]::ReadLines (ps1 line 760) reads UTF-8 by default and honours a BOM: a UTF-8 BOM is dropped and a
// UTF-16 BOM switches the decoder, so a queue file written with a BOM still parses from its first line.
function readText(buf) {
  wkLap('trauma-nudge: readText');
  if (buf.length >= 3 && buf[0] === 0xef && buf[1] === 0xbb && buf[2] === 0xbf) return buf.subarray(3).toString('utf8');
  if (buf.length >= 2 && buf[0] === 0xff && buf[1] === 0xfe) return buf.subarray(2).toString('utf16le');
  if (buf.length >= 2 && buf[0] === 0xfe && buf[1] === 0xff) {
    const b = Buffer.from(buf.subarray(2));
    for (let i = 0; i + 1 < b.length; i += 2) { const t = b[i]; b[i] = b[i + 1]; b[i + 1] = t; }
    return b.toString('utf16le');
  }
  return buf.toString('utf8');
}

// ps1 line 767, byte for byte.
function noticeOf(n) {
  wkLap('trauma-nudge: noticeOf');
  return '[trauma-reflex-queue] ' + n + ' pending reflex draft(s) queued for Opus review. Spawn Opus to evaluate and publish.';
}

// ps1 lines 754-771 as one function.
function check(ctx) {
  wkLap('trauma-nudge: check');
  try {
    if (!ctx) return { verdict: 'allow' };
    if (process.env.wkharness_SELFTEST === '1') return { verdict: 'allow' }; // ps1 line 755
    const file = queuePath(ctx);
    if (!fs.existsSync(file)) return { verdict: 'allow' }; // ps1 line 758
    const n = countPending(readText(fs.readFileSync(file))); // a folder here throws and fails open, as the ps1 catch does
    if (n > 0) return { verdict: 'allow', text: noticeOf(n) };
    return { verdict: 'allow' };
  } catch (_) {
    return { verdict: 'allow' };
  }
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: null, // ROOT assigns the order when wiring
  check,
  _internals: { readText, countPending, noticeOf, queuePath, QUEUE_REL },
};
