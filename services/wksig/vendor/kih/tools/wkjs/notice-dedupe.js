'use strict';
// tools/wkjs/notice-dedupe.js -- a harness notice already printed in this session is printed in full ONCE, then as a
// one-line pointer until its text changes (owner order, spokesman item J). Each text is keyed by its sha1; the seen
// hashes live one per line in <repo>/.tmp/notice-seen-<sid>.txt, so every hook process of one session shares the state
// and two sessions never see each other. A changed text has a new hash and prints in full once more.
// FAIL OPEN: an empty sid, an empty text, or any read/write error returns the text unchanged.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { wkLap } = require('./contract');

function sha1(text) {
  wkLap('notice-dedupe: sha1');
  return crypto.createHash('sha1').update(String(text), 'utf8').digest('hex');
}

function stateFile(sid, dir) {
  wkLap('notice-dedupe: stateFile');
  const safe = String(sid).replace(/[^A-Za-z0-9_-]/g, '_');
  return path.join(dir, '.tmp', 'notice-seen-' + safe + '.txt');
}

function seenSet(file) {
  wkLap('notice-dedupe: seenSet');
  try {
    return new Set(fs.readFileSync(file, 'utf8').split('\n').map((l) => l.trim()).filter(Boolean));
  } catch {
    return new Set();
  }
}

function dedupeNotice({ sid, tag, text, dir } = {}) {
  wkLap('notice-dedupe: dedupeNotice');
  const body = text == null ? '' : String(text);
  try {
    if (!String(sid || '').trim() || !body.trim()) return body;
    const file = stateFile(sid, dir || process.cwd());
    const h = sha1(body);
    if (seenSet(file).has(h)) return '(same notice as before: ' + (tag || 'notice') + ')';
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.appendFileSync(file, h + '\n');
    return body;
  } catch {
    return body;
  }
}

module.exports = { dedupeNotice, sha1, stateFile };
