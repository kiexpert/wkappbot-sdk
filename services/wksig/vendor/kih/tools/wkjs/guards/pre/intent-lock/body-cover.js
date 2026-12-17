'use strict';
// Body-phrase cover for the intent lock. A chain slot is covered when the
// desc or steps of a skill read this session hold its words in the same order.
let wkLap = function () {};
try {
  const c = require('../../../contract');
  if (c && typeof c.wkLap === 'function') wkLap = c.wkLap;
} catch (_) {}

const BODY_MARK = '\u0001body:';

function esc(s) {
  wkLap('body-cover: esc');
  return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function stepText(step) {
  wkLap('body-cover: stepText');
  if (typeof step === 'string') return step;
  if (step && typeof step === 'object' && typeof step.text === 'string') return step.text;
  return '';
}

function bodyEntriesOf(skillJson) {
  wkLap('body-cover: bodyEntriesOf');
  try {
    if (!skillJson || typeof skillJson !== 'object') return [];
    const parts = [];
    if (typeof skillJson.desc === 'string') parts.push(skillJson.desc);
    if (Array.isArray(skillJson.steps)) {
      for (const s of skillJson.steps) parts.push(stepText(s));
    }
    const text = parts.filter((p) => p && p.trim()).join(' ').toLowerCase();
    return text ? [BODY_MARK + text] : [];
  } catch (_) {
    return [];
  }
}

function splitTagsAndBodies(list) {
  wkLap('body-cover: splitTagsAndBodies');
  const tags = [];
  const bodies = [];
  if (!Array.isArray(list)) return { tags, bodies };
  for (const e of list) {
    if (typeof e === 'string' && e.startsWith(BODY_MARK)) bodies.push(e.slice(BODY_MARK.length));
    else tags.push(e);
  }
  return { tags, bodies };
}

function phraseHit(chainToken, bodies) {
  wkLap('body-cover: phraseHit');
  if (!Array.isArray(bodies) || bodies.length === 0) return false;
  for (const slot of String(chainToken).split('=')) {
    const words = slot.toLowerCase().split('-').filter((w) => w.length >= 2);
    if (words.length < 2) continue;
    const rx = new RegExp(
      words.map((w) => esc(w) + '[\\p{L}\\p{N}]{0,3}').join('[^\\p{L}\\p{N}]+'),
      'iu'
    );
    for (const b of bodies) if (rx.test(String(b))) return true;
  }
  return false;
}

module.exports = { BODY_MARK, bodyEntriesOf, splitTagsAndBodies, phraseHit };
