'use strict';
// skill-list-guard.js -- JS port of tools/wkharness-guards-write.ps1 lines 81-131 (SKILL-LIST-CHECK-GUARD).
// WARNS only, never refuses: the ps1 writes to stderr and does not Block, so the port returns a "context" verdict.
// Once an hour per session, an Edit/Write is allowed with a reminder unless the session transcript already holds a
// `wkappbot skill list|news` call. Marker lives in the session ledger (contract.js), not in the OS temp folder.
const path = require('path');
const fs = require('fs');
let wkLap;
try { ({ wkLap } = require('../../contract')); } catch (_) {
  ({ wkLap } = require(path.join(__dirname, '..', '..', 'contract')));
}

const TOOLS = ['Edit', 'Write', 'Update', 'replace_file_content', 'write_to_file', 'multi_replace_file_content'];
const STALE_MS = 60 * 60 * 1000;
const MARKER = 'skill-list-checked.json';
const SKILL_LIST_RX = /wkappbot\s+skill\s+(list|news)/;
const TAIL_BYTES = 512 * 1024; // the ps1 windows the tail in progressive 128KB steps; the JS reads one bounded tail.
const REMINDER = '\n[skill-list-guard] There may be new skills -- not checked since session start:\n  wkappbot skill news   <- added/changed in last 7 days (recommended)\n  wkappbot skill list   <- full list (if needed)\n';

function transcriptRanSkillList(transcriptPath) {
  wkLap('skill-list-guard: transcriptRanSkillList');
  if (!transcriptPath) return false;
  try {
    const fd = fs.openSync(transcriptPath, 'r');
    try {
      const size = fs.fstatSync(fd).size;
      const len = Math.min(TAIL_BYTES, size);
      const buf = Buffer.alloc(len);
      fs.readSync(fd, buf, 0, len, size - len);
      return SKILL_LIST_RX.test(buf.toString('utf8'));
    } finally { fs.closeSync(fd); }
  } catch (_) {
    return false;
  }
}

function isFresh(saved) {
  wkLap('skill-list-guard: isFresh');
  if (!saved || !saved.ts) return false;
  const t = Date.parse(saved.ts);
  return Number.isFinite(t) && (Date.now() - t) < STALE_MS;
}

module.exports = {
  name: 'skill-list-guard',
  event: 'pre',
  tag: 'skill-list-guard',
  order: 32,
  check(ctx) {
    wkLap('skill-list-guard: check');
    try {
      const tool = String((ctx && ctx.toolName) || '');
      const sid = String((ctx && ctx.sid) || '');
      if (!TOOLS.includes(tool) || !sid) return { verdict: 'allow' };
      const ledger = ctx.ledger(sid);
      if (isFresh(ledger.readJson(MARKER, null))) return { verdict: 'allow' };
      const ran = transcriptRanSkillList(ctx.input && (ctx.input.transcript_path || ctx.input.transcriptPath));
      ledger.write(MARKER, { ts: new Date().toISOString(), state: ran ? 'ok' : 'warned' });
      if (ran) return { verdict: 'allow' };
      return { verdict: 'context', text: REMINDER };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  transcriptRanSkillList,
  isFresh,
  REMINDER,
  TOOLS,
};
