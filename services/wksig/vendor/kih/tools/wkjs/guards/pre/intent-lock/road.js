'use strict';
// tools/wkjs/guards/pre/intent-lock/road.js -- the one-token-per-owner-sentence road and the failed-search note.
// Owner 2026-11-19 (seat 1119): a refusal must print the road that passes on the first try, built from the pending
// sentences, and a search that ran but did not pass must say which slot was refused first and why.
// PURE: text in, text out. Nothing is read here. core.js calls roadLine() in the full-mode refusals and failNote() when a
// search runs without passing. The verdict of the lock is NOT decided here. Zero npm dependencies, node >= 18.
const { wkLap } = require('../../../contract');

const KO = /[가-힣]/;
const PUNCT_RE = /(?![\uD800-\uDFFF])[\p{P}\p{S}]/gu;

// A harness trailer on a mid-turn owner message (system-reminder blocks, the Message sent at ... UTC. line) is never owner words (spokesman 1214,
// 2026-12-14). THE ONE SHARED STRIPPER: the gatherer, the order recorder, the relay guard and (as a twin pattern) the Python readers use it.
function stripReminders(text) {
  wkLap('intent-lock-road: stripReminders');
  return String(text).replace(/<system-reminder[^>]*>[\s\S]*?<\/system-reminder\s*>/gi, '').replace(/^[ \t]*Message sent at [^\n]*UTC\.?[ \t]*$/gim, '');
}

// The owner sentences of a text: split at a sentence stop followed by a space, and at every line break.
function sentencesOf(text) {
  wkLap('intent-lock-road: sentencesOf');
  const t = stripReminders(text).replace(/<pasted_content\b[^>]*>[\s\S]*?<\/pasted_content\b[^>]*>/g, ' ');
  // 2026-11-24: a stop between two Hangul syllables with no space also ends a sentence (하삼.버그); 0.3.57 or a.ps1 never splits.
  return t.split(/(?<=[.!?。])\s+|(?<=[가-힣][.!?。])(?=[가-힣])|\r?\n+/).map((s) => s.trim()).filter((s) => s !== '');
}

// The content pieces of one sentence, in order: lowercase words of 2+ letters, no stop word, no bare number.
function piecesOf(sentence, stop, minLen) {
  wkLap('intent-lock-road: piecesOf');
  const out = [];
  const min = minLen || 2;
  for (const raw of String(sentence).split(/\s+/)) {
    if (raw === '' || /[\/\\]/.test(raw) || /^-/.test(raw) || /^[a-z]+:\/\//i.test(raw)) continue;
    for (const pc of raw.split(/[-_=]+/)) {
      const v = pc.replace(PUNCT_RE, '').toLowerCase();
      if (v.length < min || !(KO.test(v) || /[a-z]/.test(v)) || /^[0-9]+$/.test(v)) continue;
      if (stop.includes(v)) continue;
      out.push(v);
    }
  }
  return out;
}

// The ready line text appended to a full-mode refusal: ONE token per whole sentence, never word pairs.
function roadLine(pendingTexts, stop, maxSentences) {
  wkLap('intent-lock-road: roadLine');
  const lim = maxSentences || 4;
  const toks = [];
  for (const t of (pendingTexts || [])) {
    for (const s of sentencesOf(t)) {
      // The token is the WHOLE sentence, function words included: the lock's wordplay check needs neighbouring pieces to be
      // neighbours in an owner message. Coverage ignores the function words, so only 2+ content words make a sentence worth a token.
      if (piecesOf(s, stop || []).length < 2) continue;
      const p = piecesOf(s, [], 1).slice(0, 16); // one-letter words (a, i) stay: the lock's neighbour check sees them in the owner text
      while (p.length > 0 && (stop || []).includes(p[p.length - 1])) p.pop();
      if (p.length < 2) continue;
      const o = s.trim().replace(/\s+/g, '-').replace(/=+/g, '-').replace(/-{2,}/g, '-').toLowerCase(); // seat 1124: an owner sentence holding '=' (a chain example) must not split into slots // 2026-11-23 (owner): slot one is the owner sentence whole, punctuation kept
      // 2026-11-22 (C19): the corrected slot is the original run through getV2Corrected (particles stripped), the exact text the
      // copyFix refusal asks for -- copying the original verbatim made the lock refuse its own ready line for a Korean word.
      let corr = o;
      try { corr = require('./core').getV2Corrected(o) || o; } catch (_) { corr = o; }
      corr = String(corr).replace(/=+/g, '-');
      toks.push(o + '=' + corr + '=<의도-강화-사슬:' + p.length + '-or-more-pieces-other-words-same-meaning>=<영어-키워드-사슬>');
      if (toks.length >= lim) break;
    }
    if (toks.length >= lim) break;
  }
  if (toks.length === 0) return '';
  return ' ROAD (owner 2026-11-19): ONE token per whole owner sentence, its words joined by hyphens, 원본-문장-사슬=교정-문장-사슬=의도-강화-사슬=영어-키워드-사슬 (ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN); the strengthened slot has at least as many pieces as the original; every sentence goes in ONE search call; never word pairs. READY LINE (replace each <...> yourself, the corrected slot fixes typos and particles): wkappbot skill search ' + toks.join(' ');
}

// The note for a search that ran but did not pass: the first refused slot and why, from the Reason of testV2SearchLine.
function failNote(reason) {
  wkLap('intent-lock-road: failNote');
  const r = String(reason || '').replace(/[\r\n]+/g, ' ').trim();
  if (r === '') return '';
  let slot = '';
  let why = '';
  const at = r.indexOf('Refused:');
  if (at >= 0) {
    const first = r.slice(at + 8).trim().split(/\);\s/)[0];
    const m = /^(\S+)\s+\((.*?)\)?\.?$/.exec(first);
    if (m) { slot = m[1]; why = m[2]; } else { slot = first.split(' ')[0]; why = first; }
  } else {
    const mm = /Missing: ([^.]*)\./.exec(r);
    if (mm) { slot = mm[1].split(' ')[0]; why = 'no slot of your search names this owner word yet (still missing: ' + mm[1].slice(0, 120) + ')'; }
    else { slot = '(whole search)'; why = r.slice(0, 200); }
  }
  return '[intent-lock] your last search ran but did NOT pass. first refused slot: ' + slot.slice(0, 120) + ' -- why: ' + why.slice(0, 220) + '. Fix that slot and search again; the lock opens once your searches cover all the pending owner words -> wkappbot skill read intent-lock';
}

// Owner review order 2026-11-19 (spokesman 1119): `wkappbot skill edit ID ... --move-to DEST` is a skill-store write like a creation, so it is
// refused while the intent lock is unpassed (core.js calls this only when owner words are pending). One-line remedy.
const MOVE_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+\S+[\s\S]*?--move-to\b/i;
function moveRefusal(command) {
  wkLap('intent-lock-road: moveRefusal');
  if (!MOVE_RX.test(String(command || ''))) return '';
  return '[intent-lock] a skill step move (--move-to) is refused while the intent lock is unpassed. Pass the lock first: one search per owner sentence, one 원본-문장-사슬=교정-문장-사슬=의도-강화-사슬=영어-키워드-사슬 (ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN) chain per keyword (intent-lock step 1) -> wkappbot skill read intent-lock';
}

module.exports = { stripReminders, sentencesOf, piecesOf, roadLine, failNote, moveRefusal };
