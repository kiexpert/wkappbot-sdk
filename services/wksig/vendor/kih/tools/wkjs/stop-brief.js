'use strict';
// stop-brief.js -- the one formatter that makes every Stop refusal short (owner 2026-11-16: ~60k resent characters in one seat).
// A refused Stop prints "[tag] <one short reason line>" plus ONE fixed road. The tutorial paragraphs (FIX / KIND HELP / Most common
// cause / Reflex-reinforce / "-> wkappbot skill read ..." footers) are cut; what a gate said BEFORE them (its reason, YOURS /
// ACCEPTED lines) stays. Applied once, at the single join point of the JS hub (contract.js runGuards, event stop). Fail-open: any
// error returns the original text unchanged.
// the road names the stop-lint script by ABSOLUTE root (this file lives at tools/wkjs, so the root is two levels up);
// the reason shrinks to keep the whole refusal under 300 characters, so the absolute road always survives;
// only a root so long that fewer than 40 reason characters would remain falls back to the root-relative form
const path = require('path');
const KIH_ROOT_FWD = path.resolve(__dirname, '..', '..').split(path.sep).join('/');
const LINT_RUN = 'wkharness-claude-stop/wk-stop-lint.ps1 -DraftFile YOUR-DRAFT (any path you choose, e.g. .tmp/draft-SID8.md)';
const CAP = 300;
let ROAD = 'ROAD: pwsh -NoProfile -File ' + KIH_ROOT_FWD + '/tools/' + LINT_RUN;
if (CAP - 1 - ROAD.length < 40) ROAD = 'ROAD: pwsh -NoProfile -File tools/' + LINT_RUN;
const PAY = 'pay it: wkappbot skill edit <model>-reflection --like "<verbatim step fragment>" --why "<6+ new words>", then stop again.';
const MAX = 170; // reason characters ceiling; the live ceiling is reasonCap(road), so the whole refusal stays under 300
function reasonCap(road) {
  wkLap('stop-brief: reasonCap');
  return Math.min(MAX, CAP - 1 - String(road).length);
}
// the first line that starts a tutorial block ends the reason; a footer glued to the same line is cut too
const CUT_LINE = /^\s*(?:FIX\b|KIND HELP\b|Most common cause\b|Reflex-reinforce\b|PAY WITH\b|RETRY LINE\b|ROAD\b|This frame comes from\b|See:\s|-> |→ )/i;
const CUT_TAIL = /\s*(?:\bFIX\s*:|\bKIND HELP\s*:|\bMost common cause\s*:|(?:->|→)\s*wkappbot skill read|\bPAY EACH DEBT\b|\bPAY WITH\s*:|\bStop and do this once\b).*$/i;
// gates whose road is not "write a draft": the owed like is paid by one command, nothing else
const OWN_ROAD = { 'debt-at-stop': PAY };

let wkLap = () => {}; // the profile mark every wkjs function opens with (owner directive 2026-09-14); a missing contract stays silent
try { wkLap = require('./contract').wkLap || wkLap; } catch (e) { /* silent */ }

function briefStopDeny(tag, text, sid) {
  wkLap('stop-brief: briefStopDeny');
  try {
    const t = String(tag || 'stop');
    // seat 1124: the printed road must run as printed, so it carries the hook's session id when it has one.
    let road = /^[A-Za-z0-9-]{8,}$/.test(String(sid || '')) ? ROAD + ' -SessionId ' + String(sid) : ROAD;
    if (reasonCap(road) < 40) road = ROAD;
    const raw = String(text == null ? '' : text).replace(/\r/g, '');
    const lines = raw.split('\n').map((s) => s.trim()).filter(Boolean);
    const keep = [];
    for (const l of lines) { if (keep.length && CUT_LINE.test(l)) break; keep.push(l); }
    let body = keep.join(' ').replace(CUT_TAIL, '').replace(/\s+/g, ' ').trim();
    if (!body) body = '[' + t + '] refused';
    if (!body.startsWith('[')) body = '[' + t + '] ' + body;
    if (OWN_ROAD[t]) {
      body = body.replace(/\s+--(?:\s.*)?$/, '').replace(/\s*HOW TO PAY\b.*$/i, '').trim();
      const ownCap = reasonCap(OWN_ROAD[t]);
      if (body.length > ownCap) body = body.slice(0, ownCap - 1).trimEnd() + '…';
      return body + '\n' + OWN_ROAD[t];
    }
    const cap = reasonCap(road);
    if (body.length > cap) body = body.slice(0, cap - 1).trimEnd() + '…';
    return body + '\n' + road;
  } catch (e) {
    return String(text == null ? '' : text);
  }
}

module.exports = { briefStopDeny, ROAD, PAY, MAX, reasonCap, CAP };
