'use strict';
const { wkLap } = require('../../contract');
// tools/wkjs/guards/post/web-result-skill-edit.js -- nudge only, never a block (owner 2026-11-15: a good finding from a
// web search must be absorbed fast). After a successful WebSearch or WebFetch result the post hook prints ONE ready line:
//   wkappbot skill edit <skill-id> --add-step "ROAD <date>: <one-line finding> (source: <url>)"
// The seat fills the finding placeholder and runs the line. Skill id: the governing skill the intent lock left in the
// session ledger (key governing-skill), else the placeholder <skill-id>. No skill search runs here (it takes over 1 s).
// Every other tool, and a failed fetch or search, prints nothing. Fail-open: any throw allows silently.

const TAG = 'web-result-skill-edit';
const WEB_TOOLS = ['WebSearch', 'WebFetch'];

function wkLapSafe(ctx, label) {
  if (ctx && typeof ctx.wkLap === 'function') ctx.wkLap(label);
}

function resultFailed(resp) {
  wkLap('web-result-skill-edit: resultFailed');
  wkLapSafe(null, 'web-result-skill-edit: resultFailed');
  if (resp === null || resp === undefined || resp === '') return true;
  if (typeof resp === 'string') return /^\s*(error|request failed|failed to fetch)/i.test(resp);
  if (typeof resp !== 'object') return true;
  if (resp.is_error === true || resp.isError === true) return true;
  if (resp.error) return true;
  if (resp.success === false) return true;
  if (typeof resp.code === 'number' && (resp.code < 200 || resp.code >= 300)) return true;
  return false;
}

function sourceFor(toolName, ti) {
  wkLap('web-result-skill-edit: sourceFor');
  wkLapSafe(null, 'web-result-skill-edit: sourceFor');
  if (toolName === 'WebFetch') return String(ti.url || '').trim() || '<url>';
  return '<url>';
}

function governingSkill(ctx) {
  wkLap('web-result-skill-edit: governingSkill');
  wkLapSafe(ctx, 'web-result-skill-edit: governingSkill');
  try {
    const v = ctx.ledger(ctx.sid).read('governing-skill', '').trim();
    if (/^[a-z0-9][a-z0-9._-]{1,120}$/i.test(v)) return v;
  } catch (_) { /* fail-open: placeholder below */ }
  return '<skill-id>';
}

function readyLine(ctx) {
  wkLap('web-result-skill-edit: readyLine');
  wkLapSafe(ctx, 'web-result-skill-edit: readyLine');
  const date = new Date().toISOString().slice(0, 10);
  const id = governingSkill(ctx);
  const src = sourceFor(ctx.toolName, ctx.toolInput || {});
  return `[${TAG}] ready line, fill the finding then run it: wkappbot skill edit ${id} --add-step "ROAD ${date}: <one-line finding> (source: ${src})"`;
}

module.exports = {
  name: 'web-result-skill-edit',
  event: 'post',
  tag: TAG,
  order: 40,
  check(ctx) {
    wkLapSafe(ctx, 'web-result-skill-edit: check');
    try {
      if (!WEB_TOOLS.includes(ctx.toolName)) return { verdict: 'allow' };
      const resp = (ctx.input && (ctx.input.tool_response !== undefined ? ctx.input.tool_response : ctx.input.tool_result));
      if (resultFailed(resp)) return { verdict: 'allow' };
      return { verdict: 'context', text: readyLine(ctx) };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
};
