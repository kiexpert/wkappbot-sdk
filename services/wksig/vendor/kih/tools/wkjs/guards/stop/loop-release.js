'use strict';
// loop-release.js -- per-refusal state of the Stop tantrum breaker (owner 2026-12-03). Extracted from skill-ref.js citeBreaker so the host keeps its line count.
// A refusal is keyed on sha1(refusal text) and sha1(reply): the same refusal counted per text (counts 1-2 show it whole, 3-4 one line, 5 releases),
// and a reply byte-identical to the previous refused one releases at once. Every release appends one row to .tmp/sonnet-root-escalation.md.
// FAIL OPEN: any throw returns null/false, never a new refusal.
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const MAX_SAME = 5;

function sha1(s) {
  wkLap('loop-release: sha1');
  return crypto.createHash('sha1').update(String(s === undefined || s === null ? '' : s), 'utf8').digest('hex');
}

// advance(prev, reason, reply): prev = the parsed breaker file ({} when none). Returns the counts for THIS refusal.
function advance(prev, reason, reply) {
  wkLap('loop-release: advance');
  try {
    const p = prev || {};
    const by = p.by && typeof p.by === 'object' ? Object.assign({}, p.by) : {};
    const rSha = sha1(reason);
    const pSha = reply === undefined || reply === null || reply === '' ? '' : sha1(reply);
    by[rSha] = (Number(by[rSha]) || 0) + 1;
    const n = by[rSha];
    let why = '';
    if (pSha !== '' && pSha === p.lastReply) why = 'the reply is byte-identical to the previous refused one';
    else if (n >= MAX_SAME) why = 'the same refusal came back ' + n + ' times';
    return { n: n, rSha: rSha, pSha: pSha, release: why !== '', why: why, by: by, lastReply: pSha };
  } catch (_) {
    return null;
  }
}

// escalate(root, key, why, adv, reason): append one dated row to <root>/.tmp/sonnet-root-escalation.md. Returns the file path or ''.
function escalate(root, key, why, adv, reason) {
  wkLap('loop-release: escalate');
  try {
    const file = path.join(root || process.cwd(), '.tmp', 'sonnet-root-escalation.md');
    fs.mkdirSync(path.dirname(file), { recursive: true });
    const first = String(reason === undefined || reason === null ? '' : reason).split(/\r?\n/)[0].slice(0, 160);
    const a = adv || {};
    const row = '- ' + new Date().toISOString().slice(0, 10) + ' [stop-loop-release] ' + key + ': stop released because ' + why +
      ' (refusal sha1 ' + String(a.rSha || '').slice(0, 12) + ', reply sha1 ' + String(a.pSha || '').slice(0, 12) + ', count ' + (a.n || '?') + '). Refusal: ' + first + '\n';
    fs.appendFileSync(file, row);
    return file;
  } catch (_) {
    return '';
  }
}

module.exports = { advance, escalate, sha1, MAX_SAME };
