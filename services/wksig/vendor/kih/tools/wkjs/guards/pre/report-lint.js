'use strict';
// report-lint guard (owner order 2026-11-12, kih-root2-pyfix). A root's report to the spokesman goes out through
// mcp__claude-code-remote__send_message; this PreToolUse guard runs the per-paragraph citation rule of the Stop lint
// over that message text and WARNS, never blocks. Verdict: 'context' with the first finding as text (contract.js
// counts a context verdict as allow). SHAPE ONLY: it checks that each paragraph of a report carries an evidence line
// directly under it. It does not check quote spend, quote relevance or skill like state -- those need session state
// that a PreToolUse payload does not carry; the Stop gate still does them.
// The rule is NOT copied here: paragraphs come from skillref-lib.replyParagraphs (the Stop gate's own splitter) and the
// evidence test from skillref-lib.citationTokens over the evidence line. A message is a report when any paragraph body
// is longer than 200 characters; short coordination messages produce no warning.

const { wkLap } = require('../../contract');
const lib = require('../stop/skillref-lib');

const RE_SEND_MESSAGE = /^mcp__claude-code-remote__send_message$/i;
const REPORT_MIN_CHARS = 200;
const HEAD_CHARS = 80;

// True when the message text is a report: at least one paragraph longer than REPORT_MIN_CHARS.
function isReport(paras) {
  wkLap('report-lint: isReport');
  return paras.some((p) => String(p.body || '').length > REPORT_MIN_CHARS);
}

// True when the paragraph's evidence line (the lib's keep block) names a skill id or a file the lib can resolve by name.
function isCited(p) {
  wkLap('report-lint: isCited');
  const keep = String((p && p.keep) || '');
  if (keep.trim() === '') return false;
  const tok = lib.citationTokens(keep);
  return tok.ids.length > 0 || tok.paths.length > 0;
}

// The first uncited paragraph of a report, as the warning text the sender sees.
function finding(paras) {
  wkLap('report-lint: finding');
  for (let i = 0; i < paras.length; i++) {
    if (isCited(paras[i])) continue;
    const head = String(paras[i].body || '').replace(/\s+/g, ' ').slice(0, HEAD_CHARS);
    return '[report-lint] WARNING only, the message was sent. paragraph ' + (i + 1) +
      ' [skill-ref-gate] Uncited paragraph (first 80 chars): ' + head + '. ' +
      'Put an evidence line directly under each paragraph: wkappbot skill read SKILL_ID --keep \'a sentence copied from that skill\'.';
  }
  return '';
}

module.exports = {
  name: 'report-lint',
  event: 'pre',
  tag: 'report-lint',
  order: 4.6,
  check(ctx) {
    wkLap('report-lint: check');
    try {
      if (!ctx || !RE_SEND_MESSAGE.test(String(ctx.toolName || ''))) return { verdict: 'allow' };
      const ti = ctx.toolInput;
      if (!ti || typeof ti !== 'object' || typeof ti.message !== 'string' || ti.message.trim() === '') return { verdict: 'allow' };
      const paras = lib.replyParagraphs(ti.message) || [];
      if (!isReport(paras)) return { verdict: 'allow' };
      const text = finding(paras);
      if (!text) return { verdict: 'allow' };
      return { verdict: 'context', text: text };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
};
