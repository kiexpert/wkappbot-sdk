'use strict';
// .tmp/lfb/largefile-proto.js -- PROTO of heart-v2/largefile.js with two bypass fixes (harsh QA rows C23-C26):
//   (B1) a glob whose literal prefix (up to the first * ? [) lies in a transcript dir (~/.claude/projects, ~/.codex/sessions,
//        ~/.gemini under HOME) is a transcript read, so cat ~/.claude/projects/*/*.jsonl is refused.
//   (B2) command substitution: the inner text of $( ... ) and of backticks runs through the same segment analysis, so
//        echo $(cat BIGFILE) and echo `cat BIGFILE` are refused when BIGFILE is over 32768 bytes.
// Refuses a READ of a file over 32768 bytes, or of any *.jsonl under ~/.claude/projects, ~/.codex/sessions
// or ~/.gemini at any size. A grep whose output carries no file content (a pattern that is not match-all, with no -v, or
// -c -l -q -o -m) is refused only for a transcript. Exempt: a segment whose head is wkappbot, wkhippo or git; a Read with
// limit <= 200; a write. Fail-open on any error.
// Not wired into heart-v2/dispatch.js: ROOT promotes it after the selftest passes from the canonical path.
const fs = require('fs');
const os = require('os');
const path = require('path');
const { wkLap } = require('../../../contract');
const { classifyForRead, splitSegments } = require('./writetarget');
const core = require('../../../core/harness-core.js');

const LIMIT_BYTES = 32768;
const READ_LINE_CAP = 200;
const BUDGET_MS = 1000;
const SUBST_DEPTH = 4;
const EXEMPT_HEADS = ['wkappbot', 'wkhippo', 'git'];
const TRANSCRIPT_DIRS = ['.claude/projects', '.codex/sessions', '.gemini'];
const READ_TOOLS = /^(Read|read|view_file|read_file)$/;
const SHELL_TOOLS = /^(Bash|PowerShell|shell_command|shell|run_command|bash)$/i;
const REFUSAL_HINT = 'use wkhippo reflex SID --summary or wkhippo trace SID --last N for a session transcript, wkappbot file read PATH --offset N --limit N to read part of a file, or wkappbot file edit for an edit';
const state = { reason: '' };

function homeDir() {
  wkLap('largefile: homeDir');
  return process.env.HOME || os.homedir();
}

function expandPath(raw, cwd) {
  wkLap('largefile: expandPath');
  const home = homeDir();
  let s = String(raw);
  if (s === '~' || /^~[\\/]/.test(s)) s = home + s.slice(1);
  s = s.replace(/\$HOME\b|\$\{HOME\}/g, home);
  return path.isAbsolute(s) ? s : path.resolve(cwd, s);
}

function statFile(p) {
  wkLap('largefile: statFile');
  try {
    const st = fs.statSync(p);
    return st.isFile() ? st : null;
  } catch (e) {
    return null;
  }
}

function isTranscript(p) {
  wkLap('largefile: isTranscript');
  if (!/\.jsonl$/i.test(p)) return false;
  let real = p;
  try { real = fs.realpathSync(p); } catch (e) { real = p; }
  const home = homeDir();
  return [p, real].some((q) => TRANSCRIPT_DIRS.some((d) => q.startsWith(path.join(home, d) + path.sep)));
}

// B1: a glob token counts as a transcript read when its literal prefix (before the first * ? [) lies inside a transcript
// dir. The file need not exist: the glob is expanded by the shell, so statFile of the literal token finds nothing.
function globTranscript(p) {
  wkLap('largefile: globTranscript');
  const at = p.search(/[*?[]/);
  if (at < 0) return false;
  const prefix = p.slice(0, at);
  const home = homeDir();
  return TRANSCRIPT_DIRS.some((d) => prefix.startsWith(path.join(home, d) + path.sep));
}

function segmentHead(seg) {
  wkLap('largefile: segmentHead');
  let s = String(seg).trim();
  for (;;) {
    const m = /^(?:[A-Za-z_][A-Za-z0-9_]*=\S*\s+|sudo\s+(?:-\S+\s+)*)/.exec(s);
    if (!m) break;
    s = s.slice(m[0].length);
  }
  return (s.split(/\s+/)[0] || '').replace(/^.*[\\/]/, '').replace(/\.(exe|cmd|ps1)$/i, '').toLowerCase();
}

function limitOf(ti) {
  wkLap('largefile: limitOf');
  if (ti.limit === undefined || ti.limit === null || ti.limit === '') return null;
  const n = Number(ti.limit);
  return Number.isFinite(n) ? n : null;
}

function elapsedMs(t0) {
  wkLap('largefile: elapsedMs');
  return Number(process.hrtime.bigint() - t0) / 1e6;
}

// Blanks the body of single-quoted runs (same length, so indices stay aligned): a $( or backtick inside '...' is literal.
function maskSingleQuoted(s) {
  wkLap('largefile: maskSingleQuoted');
  let inS = false;
  let out = '';
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (ch === "'") { inS = !inS; out += ch; continue; }
    out += inS ? '_' : ch;
  }
  return out;
}

// B2: the inner texts of every $( ... ) and `...` in one shell segment. An unclosed $( runs to the end of the segment.
function substitutionsOf(seg) {
  wkLap('largefile: substitutionsOf');
  const src = String(seg);
  const m = maskSingleQuoted(src);
  const out = [];
  for (let i = 0; i < m.length; i++) {
    if (m[i] !== '$' || m[i + 1] !== '(') continue;
    let depth = 1;
    let j = i + 2;
    while (j < m.length && depth > 0) {
      if (m[j] === '(') depth++;
      else if (m[j] === ')') depth--;
      j++;
    }
    out.push(src.slice(i + 2, depth === 0 ? j - 1 : j));
    i = j - 1;
  }
  for (let i = 0; i < m.length; i++) {
    if (m[i] !== '`') continue;
    const close = m.indexOf('`', i + 1);
    const end = close < 0 ? m.length : close;
    out.push(src.slice(i + 1, end));
    i = end;
  }
  return out.filter((t) => t.trim() !== '');
}

// seat 1129: tar -t (list) and tar -x (extract to files) print names or write files, and unzip lists or extracts to files (seat 1211), so none of them
// reads the archive into context; -O, --to-stdout, --to-command (seat 1130: pipes every member to a command such as
// cat) and unzip -p/-c print content and stay reads.
function isArchiveListing(seg) {
  wkLap('largefile: isArchiveListing');
  const head = segmentHead(seg);
  if (head !== 'tar' && head !== 'unzip') return false;
  const toks = String(seg).trim().split(/\s+/);
  const at = toks.findIndex((t) => t.replace(/^.*[\\/]/, '').toLowerCase() === head);
  const args = toks.slice(at + 1);
  if (head === 'unzip') return !args.some((t) => /^-[A-Za-z]*[pc]/.test(t));
  // GNU tar takes any unambiguous long-option prefix, so --to-c=cat and --to-s count too (seat 1130 re-review).
  const toOut = (t) => { const name = t.split('=')[0]; return name.length > 5 && ('--to-command'.startsWith(name) || '--to-stdout'.startsWith(name)); };
  if (args.some((t) => toOut(t) || /^-[A-Za-z]*O/.test(t))) return false;
  if (args.some((t) => t === '--list' || t === '--extract' || t === '--get')) return true;
  const first = args[0] || '';
  const letters = /^-[A-Za-z]+$/.test(first) ? first.slice(1) : (/^[A-Za-z]+$/.test(first) ? first : '');
  return /[tx]/.test(letters);
}

function takeTargets(out, c) {
  wkLap('largefile: takeTargets');
  for (const t of c.readTargets) out.push({ raw: t, full: true });
  for (const t of c.transcriptTargets) out.push({ raw: t, full: false });
}

// The shell read-side targets of one command line, substitutions included. Exempt heads skip their own classification
// but their substitutions are still read: a $( ... ) inside wkappbot is a read like any other.
function shellTargets(toolName, cmd, out, depth) {
  wkLap('largefile: shellTargets');
  for (const seg of splitSegments(String(cmd === undefined || cmd === null ? '' : cmd))) {
    if (EXEMPT_HEADS.indexOf(segmentHead(seg)) < 0 && !isArchiveListing(seg)) {
      const c = classifyForRead(toolName, { command: seg });
      if (c.cls === 'read' || c.cls === 'unknown') takeTargets(out, c);
    }
    if (depth < SUBST_DEPTH) {
      for (const inner of substitutionsOf(seg)) shellTargets(toolName, inner, out, depth + 1);
    }
  }
  return out;
}

// The read-side targets as { raw, full }: full targets are checked for size and transcript, transcript-only for transcript.
// Per shell segment (exempt heads skipped), or the tool's own path for a non-shell tool.
function targetsOf(toolName, ti) {
  wkLap('largefile: targetsOf');
  const tn = String(toolName || '');
  if (SHELL_TOOLS.test(tn)) {
    const cmd = ti.command !== undefined ? ti.command : ti.CommandLine;
    return shellTargets(tn, cmd, [], 0);
  }
  const out = [];
  const c = classifyForRead(tn, ti);
  if (c.cls === 'read' || c.cls === 'unknown') takeTargets(out, c);
  return out;
}

// Returns the first refused target {path, size}, or null when every target is allowed (or fail-open).
function decide(toolName, ti, cwd, t0) {
  wkLap('largefile: decide');
  if (READ_TOOLS.test(String(toolName || ''))) {
    const lim = limitOf(ti);
    if (lim !== null && lim <= READ_LINE_CAP) return null;
  }
  // The judgement is the pure core's (tools/wkjs/core/harness-core.js sizeCapVerdict); this host only resolves paths and stats files.
  const targets = [];
  const files = [];
  for (const tg of targetsOf(toolName, ti)) {
    if (elapsedMs(t0) > BUDGET_MS) break;
    let p;
    try { p = expandPath(tg.raw, cwd); } catch (e) { continue; }
    const t = { path: p, full: tg.full };
    const st = statFile(p);
    if (st) {
      files.push({ path: p, bytes: st.size });
      try { t.real = fs.realpathSync(p); } catch (e) { t.real = p; }
    }
    targets.push(t);
  }
  const v = core.sizeCapVerdict({ targets, facts: { files }, home: homeDir(), limit: LIMIT_BYTES, transcriptDirs: TRANSCRIPT_DIRS });
  return v.verdict === 'block' ? { path: v.path, size: v.size } : null;
}

// getWkLargeFileVerdict(toolName, toolInput, cwd) -> 'allow' | 'block'; on block, state.reason is one line.
function getWkLargeFileVerdict(toolName, toolInput, cwd) {
  wkLap('largefile: getWkLargeFileVerdict');
  state.reason = '';
  try {
    const t0 = process.hrtime.bigint();
    const ti = toolInput && typeof toolInput === 'object' ? toolInput : {};
    const hit = decide(toolName, ti, cwd || process.cwd(), t0);
    if (!hit) return 'allow';
    state.reason = '[largefile] refused ' + hit.path + ' (' + hit.size + ' bytes; limit ' + LIMIT_BYTES + ', or a session transcript): ' + REFUSAL_HINT;
    return 'block';
  } catch (e) {
    return 'allow';
  }
}

module.exports = { getWkLargeFileVerdict, state, LIMIT_BYTES, REFUSAL_HINT };
