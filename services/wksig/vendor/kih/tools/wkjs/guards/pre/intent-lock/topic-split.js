'use strict';
// wkappbot skill read intent-lock  # Usage: the intent lock this module makes drainable by topic
// wkappbot skill read proto-to-live-wiring  # Impl: one module and a few seam lines in core.js, the logic lives here
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: topic-split.selftest.js, RED before GREEN
// tools/wkjs/guards/pre/intent-lock/topic-split.js -- owner 2026-11-13: seats that find several queued owner messages built ONE monster
// search line for all of them and were refused slot by slot. Three pure helpers, no I/O:
//   oldestPendingTs / windowSince   the search window starts at the OLDEST pending owner message, not the newest, so a topic search run
//                                   before a newer owner message arrived still drains its tokens (cumulative coverage);
//   missingBySentence               the owner words of each pending sentence that no search since then has named;
//   splitRefusal                    the refusal text: split by topic, still-missing words grouped by sentence, one ready line per sentence.
// core.js is required lazily (it requires this module): by call time it is fully loaded. ASCII only, fail open (null = keep the old text).
const { wkLap } = require('../../../contract');

function core() {
  wkLap('topic-split: core');
  return require('./core');
}

function oldestPendingTs(pendingRows) {
  wkLap('topic-split: oldestPendingTs');
  let low = '';
  for (const o of pendingRows || []) {
    const t = String(o.Ts);
    if (low === '' || t < low) low = t;
  }
  return low;
}

function windowSince(sortedQueryRows, lowTs, highTs) {
  wkLap('topic-split: windowSince');
  return (sortedQueryRows || []).filter((x) => String(x.Ts) > String(lowTs) && String(x.Ts) < String(highTs)).map((x) => String(x.Query));
}

function leftPieces(queries) {
  wkLap('topic-split: leftPieces');
  const c = core();
  const out = [];
  for (const q of queries || []) {
    for (const tok of c.getV2Tokens(q)) {
      for (const p of String(tok.split('=')[0]).toLowerCase().split('-')) if (p !== '') out.push(p);
    }
  }
  return out;
}

function missingBySentence(pendingTexts, queries) {
  wkLap('topic-split: missingBySentence');
  const c = core();
  const pieces = leftPieces(queries);
  return (pendingTexts || []).map((text) => {
    const words = c.uniqueList(c.getV2OwnerWords(String(text)));
    const missing = words.filter((w) => !pieces.some((p) => c.getV2Near(p, w)));
    return { text: String(text), words, missing };
  });
}

function label(text) {
  wkLap('topic-split: label');
  return String(text).replace(/\s+/g, ' ').trim().split(' ').slice(0, 8).join(' ');
}

// Returns the refusal text, or null when every pending word is already named (the caller keeps its own text then).
function splitRefusal(o) {
  wkLap('topic-split: splitRefusal');
  try {
    const c = core();
    const open = missingBySentence(o.pendingTexts, o.queries).filter((g) => g.missing.length > 0);
    if (open.length === 0) return null;
    const shown = open.slice(0, 6);
    const by = shown.map((g, i) => '[' + (i + 1) + '] "' + label(g.text) + '" -> ' + g.missing.slice(0, 12).join(' ')).join(' | ');
    const lines = shown.map((g, i) => '(' + (i + 1) + ') ' + c.getV2RetryLine('', g.missing.slice(0, 16), [g.text], [])).join(' ; ');
    const more = open.length > shown.length ? ' (' + (open.length - shown.length) + ' more sentences after these)' : '';
    return '[intent-lock] no passing skill search yet for the owner sentences typed since the last pass. ONE TOKEN PER OWNER SENTENCE: every sentence may ride in ONE search call (owner road 2026-11-19), each as its own ORIGINAL=CORRECTED=STRENGTHENED=english token, never a bare keyword list (intent-lock step 1); one malformed token keeps only its own sentence pending --each search drains the owner words it names, and the lock opens once your searches together name all the pending words. STILL MISSING, BY SENTENCE: ' + by + more + '. READY LINES, ONE PER SENTENCE (copy one, ' + String(o.fillHow || 'fill every <...> yourself') + ', run it, read the top 3 skills it prints, then take the next): ' + lines + ' -> wkappbot skill read intent-lock';
  } catch (_) {
    return null;
  }
}

module.exports = { oldestPendingTs, windowSince, missingBySentence, splitRefusal };
