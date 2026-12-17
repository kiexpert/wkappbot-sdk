'use strict';
// tools/wkjs/guards/stop/reflex-light.js -- the ONE light Stop check a user (npm) install runs.
// Owner order 2026-11-19 (seat 1119): skill-ref.js returned null on a user install, so the Reflex-reinforce paragraph was never
// enforced on npm installs. The fleet citation gates need the kih skill store, which a customer seat does not have, so only the
// SHAPE is judged here: the LAST paragraph of the reply starts "Reflex-reinforce:" and names ONE concrete token (a file path, a
// 7+ hex commit hash or a number). A reply that fails is refused ONCE with a one-line remedy; a marker under <root>/.tmp keyed by
// sha1(session id + reply) lets the SAME reply pass on its next stop, so the check can never loop. Any error allows (fail open).
// Mirror: tools/wkharness-lite.sh rr_check / rr_deny / rr_key (bash 3.2 safe). Selftest: reflex-light.selftest.js.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const LABEL_RX = /^[\s*_>#-]*Reflex-reinforce:/;
const TOKEN_RXS = [
  /(?:[A-Za-z0-9_.~-]+[\/\\])+[A-Za-z0-9_.-]+/,
  /\b[A-Za-z0-9_-]+\.(?:js|mjs|cjs|ts|sh|ps1|py|md|json|txt|cmd|yml|yaml)\b/i,
  /\b\d+(?:\.\d+)*\b/,
];
const HASH_RX = /\b[0-9a-f]{7,40}\b/gi;
const REMEDY = '[reflex-reinforce] End the reply with a LAST paragraph that starts "Reflex-reinforce:" (one sentence: the reflex this turn strengthened) and names one concrete token in it: a file path, a 7+ hex commit hash or a number. This reply is refused once; the same reply passes on the next stop.';

// The last non-empty paragraph of a reply (paragraphs are separated by a blank line).
function lastParagraph(text) {
  wkLap('reflex-light: lastParagraph');
  const t = String(text === undefined || text === null ? '' : text).replace(/\r\n/g, '\n').trim();
  if (t === '') return '';
  const ps = t.split(/\n[ \t]*\n/);
  return ps[ps.length - 1].trim();
}

// True when the text names a file path, a 7+ hex hash (with a digit, so a plain word never counts) or a number.
function hasConcreteToken(text) {
  wkLap('reflex-light: hasConcreteToken');
  const s = String(text);
  for (const rx of TOKEN_RXS) { if (rx.test(s)) return true; }
  const hs = s.match(HASH_RX) || [];
  return hs.some((h) => /\d/.test(h));
}

// The shape verdict: the last paragraph starts with the label and the rest of it names a concrete token.
function shapeOk(reply) {
  wkLap('reflex-light: shapeOk');
  const p = lastParagraph(reply);
  if (!LABEL_RX.test(p)) return false;
  return hasConcreteToken(p.replace(LABEL_RX, ''));
}

// The marker key of one reply in one session.
function replyKey(sessionId, reply) {
  wkLap('reflex-light: replyKey');
  return crypto.createHash('sha1').update(String(sessionId || '') + '\n' + String(reply)).digest('hex');
}

// check: the Stop-event entry point for a user install. Returns null (allow) or { deny: text }.
// ctx.input is the Stop payload; ctx.harnessRoot is the folder that holds tools/ (default: four levels above this file, as skill-ref.js
// isUserInstall); ctx.markerDir overrides <root>/.tmp.
function check(ctx) {
  wkLap('reflex-light: check');
  try {
    const input = ctx && ctx.input ? ctx.input : null;
    if (!input || !input.last_assistant_message) return null;
    const reply = String(input.last_assistant_message);
    if (shapeOk(reply)) return null;
    return onceFor(ctx, reply) ? null : { deny: REMEDY };
  } catch (_) {
    return null;
  }
}

// onceFor: true = this reply was already refused once (marker found) or cannot be remembered, so it PASSES now; false = the marker was
// just written, so refuse now. skill-ref.js calls it on a user install for the FULL gate (owner 2026-11-19, spokesman 1119).
function onceFor(ctx, reply) {
  wkLap('reflex-light: onceFor');
  try {
    const input = (ctx && ctx.input) || {};
    if (input.stop_hook_active === true) return true;
    const root = (ctx && ctx.harnessRoot) || path.resolve(__dirname, '..', '..', '..', '..');
    const dir = (ctx && ctx.markerDir) || path.join(root, '.tmp');
    const marker = path.join(dir, 'reflex-light-' + replyKey(input.session_id, reply) + '.seen');
    if (fs.existsSync(marker)) return true;
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(marker, '');
    return false;
  } catch (_) {
    return true;
  }
}

module.exports = { name: 'reflex-light', check, onceFor, shapeOk, lastParagraph, hasConcreteToken, replyKey, REMEDY };
