'use strict';
// tools/wkjs/guards/pre/on-load/orders-once.js -- the OPEN-orders block, printed in full ONCE per owner turn.
// Key = uuid of the last real user row of the session transcript (not a tool_result, not synthetic/meta). The key is kept
// in a file cache under <repoRoot>/.tmp (every hook is a new process, so a variable cache never hits). Same key again
// prints the one line "open orders: N (unchanged)". The full print is capped at the CAP newest lines plus a count, and
// platform text (worker restart notice) is never an order. Fail-open: any error prints the full block.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');

const CAP = 10;
const TAIL = 2 * 1024 * 1024;
const RX_PLATFORM = /worker process was restarted/i;

function cacheFile(repoRoot) {
  wkLap('orders-once: cacheFile');
  return path.join(String(repoRoot), '.tmp', 'orders-arm-seen.json');
}

function realUserText(e) {
  wkLap('orders-once: realUserText');
  if (!e || e.type !== 'user' || e.isSynthetic || e.isMeta) return false;
  const c = e.message && e.message.content;
  if (typeof c === 'string') return c.trim().length > 0 && !RX_PLATFORM.test(c);
  if (!Array.isArray(c)) return false;
  const t = c.filter(b => b && b.type === 'text').map(b => String(b.text || '')).join(' ').trim();
  return t.length > 0 && !RX_PLATFORM.test(t) && !/^<(system-reminder|task-notification|cross-session-message)/.test(t);
}

function lastUserKey(transcriptPath) {
  wkLap('orders-once: lastUserKey');
  try {
    const st = fs.statSync(transcriptPath);
    const fd = fs.openSync(transcriptPath, 'r');
    const start = Math.max(0, st.size - TAIL);
    const buf = Buffer.alloc(st.size - start);
    fs.readSync(fd, buf, 0, buf.length, start);
    fs.closeSync(fd);
    const lines = buf.toString('utf8').split(/\r?\n/);
    for (let i = lines.length - 1; i >= 0; i--) {
      if (!lines[i].trim()) continue;
      let e = null;
      try { e = JSON.parse(lines[i]); } catch { continue; }
      if (realUserText(e)) return String(e.uuid || e.timestamp || '');
    }
  } catch {}
  return '';
}

function readCache(file) {
  wkLap('orders-once: readCache');
  try { return JSON.parse(fs.readFileSync(file, 'utf8')) || {}; } catch { return {}; }
}

function capLines(armText) {
  wkLap('orders-once: capLines');
  const rows = String(armText || '').split('\n').filter(l => l.trim() && !RX_PLATFORM.test(l));
  const newest = rows.map((l, i) => ({ l, i, d: (l.split(' ')[2] || '') })).sort((a, b) => (a.d < b.d ? 1 : a.d > b.d ? -1 : a.i - b.i));
  return { total: rows.length, shown: newest.slice(0, CAP).map(x => x.l) };
}

// Returns the text to print, or '' when there is nothing open.
function onceText(repoRoot, sessionId, transcriptPath, armText) {
  wkLap('orders-once: onceText');
  const { total, shown } = capLines(armText);
  if (!total) return '';
  const full = '[on-load] OPEN owner orders (' + shown.length + ' newest of ' + total + ', last 3 days):\n' + shown.join('\n');
  try {
    const key = lastUserKey(String(transcriptPath || ''));
    const sid = String(sessionId || (transcriptPath ? path.basename(String(transcriptPath), '.jsonl') : ''));
    if (!key || !sid) return full;
    const file = cacheFile(repoRoot);
    const cache = readCache(file);
    if (cache[sid] === key) return 'open orders: ' + total + ' (unchanged)';
    cache[sid] = key;
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, JSON.stringify(cache));
    return full;
  } catch {
    return full;
  }
}

module.exports = { onceText, lastUserKey, capLines, realUserText, cacheFile, CAP };
