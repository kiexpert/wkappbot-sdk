'use strict';
// tools/wkjs/guards/pre/bigfile-read.js -- refuses reads of huge files and points to the budgeted reader.
// Owner order (spokesman item K): a tool that reads a huge file, such as a session transcript, blows the budget.
// REFUSES:
//  (a) Read of a file over 2 MB with no `limit`, or a *.jsonl under a .claude/projects folder over 256 KB with no `limit`.
//  (b) Bash or PowerShell cat, head, tail, sed -n or grep on such a file with no explicit limit.
// EXEMPT: wkhippo, wkappbot file read, wkappbot file grep, wkappbot skill, git; any explicit byte or line limit; a pipe
// into head or wc. Missing or unreadable files allow. Any error allows (fail open).
// Mode: shadow (registry row). No ps1 twin.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');

const MSG = '[bigfile-read] use wkappbot file read PATH --offset N --limit N, or wkhippo for a session transcript; ReadFormatter keeps it inside the budget';
const BIG_BYTES = 2 * 1024 * 1024;
const TRANSCRIPT_BYTES = 256 * 1024;
const TRANSCRIPT_RE = /[\\/]\.claude[\\/]projects[\\/].*\.jsonl$/i;
const EXEMPT_RE = /^\s*(?:wkhippo\b|wkappbot\s+file\s+(?:read|grep)\b|wkappbot\s+skill\b|git\b)/i;
// An explicit limit inside one pipeline piece: head/tail -N or -n N or -c N, grep -m N, sed -n 'A,Bp', or --limit/--offset.
const LIMITED_RE = /(?:^|\s)(?:head|tail)\s+-(?:[nc]\s*)?\d+|(?:^|\s)-m\s*\d+|sed\s+-n\s+['"]?\d+,\d+p|--limit\b|--offset\b/;
const VERBS = ['cat', 'head', 'tail', 'sed', 'grep'];

function sizeOf(p) {
  wkLap('bigfile-read: sizeOf');
  try { const st = fs.statSync(p); return st.isFile() ? st.size : -1; } catch (e) { return -1; }
}

function resolvePath(ctx, p) {
  wkLap('bigfile-read: resolvePath');
  const s = String(p || '').trim();
  if (!s) return '';
  return path.isAbsolute(s) ? s : path.resolve(String(ctx.cwd || process.cwd()), s);
}

function isHuge(p) {
  wkLap('bigfile-read: isHuge');
  if (!p) return false;
  const size = sizeOf(p);
  if (size < 0) return false;
  return size > BIG_BYTES || (TRANSCRIPT_RE.test(p) && size > TRANSCRIPT_BYTES);
}

function stripQuotes(t) {
  wkLap('bigfile-read: stripQuotes');
  return String(t).replace(/^['"]|['"]$/g, '');
}

// One chain segment (already split on && || ;): refuses when its first verb reads a huge file without a limit.
function segmentRefuses(seg, ctx) {
  wkLap('bigfile-read: segmentRefuses');
  const pieces = seg.split('|');
  if (pieces.slice(1).some((pc) => /^\s*(?:head|wc)\b/.test(pc))) return false;
  const first = pieces[0];
  if (LIMITED_RE.test(first)) return false;
  const tokens = first.trim().split(/\s+/).filter(Boolean).map(stripQuotes);
  if (!tokens.length) return false;
  const verb = path.basename(tokens[0]).toLowerCase();
  if (!VERBS.includes(verb)) return false;
  return tokens.slice(1).some((t) => !t.startsWith('-') && isHuge(resolvePath(ctx, t)));
}

function shellVerdict(ctx) {
  wkLap('bigfile-read: shellVerdict');
  const cmd = String(ctx.command || '');
  if (!cmd.trim() || EXEMPT_RE.test(cmd)) return { verdict: 'allow' };
  const segments = cmd.split(/&&|\|\||;|\n/);
  for (const seg of segments) {
    if (segmentRefuses(seg, ctx)) return { verdict: 'deny', text: MSG };
  }
  return { verdict: 'allow' };
}

function readVerdict(ctx) {
  wkLap('bigfile-read: readVerdict');
  const ti = ctx.toolInput || {};
  const bounded = (v) => v !== undefined && v !== null && v !== '';
  if (bounded(ti.limit) || bounded(ti.offset)) return { verdict: 'allow' };
  return isHuge(resolvePath(ctx, ctx.filePath)) ? { verdict: 'deny', text: MSG } : { verdict: 'allow' };
}

module.exports = {
  name: 'bigfile-read',
  event: 'pre',
  tag: 'bigfile-read',
  order: 28.5,
  check(ctx) {
    wkLap('bigfile-read: check');
    try {
      const tool = String((ctx && ctx.toolName) || '');
      if (tool === 'Read') return readVerdict(ctx);
      if (tool === 'Bash' || tool === 'PowerShell') return shellVerdict(ctx);
      return { verdict: 'allow' };
    } catch (e) {
      return { verdict: 'allow' };
    }
  },
};
