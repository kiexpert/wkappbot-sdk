'use strict';
// tools/wkjs/guards/pre/webfetch-root.js -- refuses WebFetch, and WebSearch in ANY mode, from a ROOT or spokesman seat.
// Spokesman spec 1117 (owner 2026-11-16): WebFetch spends huge token amounts; the page body must never land in a ROOT or
// spokesman context. One haiku sector holds the page or the search results; the root keeps only a short answer with its
// source URLs. Rules: (a) WebFetch from a root seat -> deny, naming three moves in order; (b) WebSearch from a root seat ->
// deny in ANY mode (tool_input.mode is ignored), naming the haiku-sector move; (c) sectors (isSubagent, from agent_id) are
// exempt, and a customer install (.wk-user-install) stands down. Fail-open on every error, the contract rule for guards.
const { wkLap } = require('../../contract');
const { isUserInstall } = require('./userinstall');

const WEBFETCH_MESSAGE =
  '[webfetch-root] WebFetch from a root seat is refused: the page body must never land in a ROOT or spokesman context. ' +
  'THREE MOVES, in this order: ' +
  '(a) where wkappbot cdp works: wkappbot cdp open URL, then wkappbot a11y read GRAP (bounded, never a full dump); ' +
  '(b) fallback for seats without it: bin/wkweb read URL --budget 4096 --keep WORD; ' +
  '(c) or dispatch one haiku sector (cheap model mandatory) whose brief carries the URL and the exact question, ' +
  'and let the sector return a short answer. The page lives only in the sector context.';

const WEBSEARCH_MESSAGE =
  '[webfetch-root] WebSearch from a root seat is refused in ANY mode: the result pages must never land in a ROOT or ' +
  'spokesman context. ONE MOVE: dispatch one haiku sector (cheap model mandatory) whose brief carries the search question ' +
  'and asks for the answer with source URLs. The results live only in the sector context.';

function refusalFor(ctx) {
  wkLap('webfetch-root: refusalFor');
  const tool = String((ctx || {}).toolName || '');
  if (tool === 'WebFetch') return WEBFETCH_MESSAGE;
  if (tool === 'WebSearch') return WEBSEARCH_MESSAGE;
  return '';
}

module.exports = {
  name: 'webfetch-root',
  event: 'pre',
  tag: 'webfetch-root',
  order: 28.6,
  check(ctx) {
    wkLap('webfetch-root: check');
    try {
      if (!ctx || ctx.isSubagent) return { verdict: 'allow' };
      if (isUserInstall(ctx)) return { verdict: 'allow' };
      const text = refusalFor(ctx);
      if (text) return { verdict: 'deny', text };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  refusalFor,
};
