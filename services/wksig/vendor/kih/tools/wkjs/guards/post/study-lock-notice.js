'use strict';
// tools/wkjs/guards/post/study-lock-notice.js -- JS twin of the read-time study-lock notice in tools/wkharness-claude-post.ps1
// (PROACTIVE STUDY-LOCK NOTICE AT READ-TIME, lines 208-399). Spokesman 1211 order: PR 2 of 3 (PR 1 added source and comment to the
// aggregate detail rows, PR 3 compares this output with the live ps1 hook). Three output paths, in the ps1 order:
//   1. currency table: header, one row per skill, VALID line, FIX lines, notes, CHEAP AGENT line   (ps1 lines 242-322)
//   2. UNGUARDED SOURCE banner when no skill-lock rule matches a source file                          (ps1 lines 323-342)
//   3. wksplit-lock line for a source over 400 lines, plus the auto-registered rule append             (ps1 lines 349-389)
// Pure functions take every input as an argument; the one write (appendWksplitRule) is its own function. Fails open: any error -> no lines.
// Not ported (the caller supplies them): the aggregate itself (rules.js aggregate), the session read ids, the unguarded predicate
// (Test-WkSourceFileUnguarded) and the skill file mtime used for STALE.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');
const rules = require('../pre/study-lock/rules');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const FILE_READ_RX = /^\s*(?:[\w./\\-]*[/\\])?wkappbot(?:-core(?:\.exe)?)?\s+file\s+read\b/i;
const FILE_READ_PATH_RX = /wkappbot(?:-core(?:\.exe)?)?\s+file\s+read\s+(?:--\S+\s+)*["']?([^"'\s]+)/i;
const CHEAP_AGENT_RX = /[/\\]wkappbot-kih[/\\]tools[/\\][^/\\]*\.ps1$|[/\\]wkappbot\.hq[/\\]doctor[/\\][^/\\]*\.ps1$/i;
const WKSPLIT_SOURCE_RX = /\.(ps1|psm1|cs|py|ts|tsx|js|jsx|go|rs|java|rb|php|sh)$/i;
const WKSPLIT_LINE_CAP = 400;

// PowerShell [int] rounds half to even: [int]2.5 is 2 and [int]3.5 is 4.
function psRoundInt(x) {
  wkLap('study-lock-notice: psRoundInt');
  const f = Math.floor(x);
  const d = x - f;
  if (d < 0.5) return f;
  if (d > 0.5) return f + 1;
  return f % 2 === 0 ? f : f + 1;
}

function isDir(p) {
  wkLap('study-lock-notice: isDir');
  try { return fs.statSync(p).isDirectory(); } catch { return false; }
}

// ps1 lines 210-228: which file a read-type tool call names. Glob names none. Returns '' when the call is not a notice trigger.
function targetOfRead(toolName, input, commandText) {
  wkLap('study-lock-notice: targetOfRead');
  const tool = String(toolName || '');
  const inp = input || {};
  const cmd = SHELL_TOOLS.includes(tool) ? String(commandText || '') : '';
  const isFileRead = FILE_READ_RX.test(cmd);
  if (tool === 'Read') return String(inp.file_path || '');
  if (tool === 'Grep') {
    const p = String(inp.path || '');
    return (p && /\.\w+$/.test(p) && !isDir(p)) ? p : '';
  }
  if (isFileRead) {
    const m = FILE_READ_PATH_RX.exec(cmd);
    return m ? m[1] : '';
  }
  return '';
}

// ps1 lines 242-322. agg: {detail:[{id, score, low, source, comment, stale, skillMtimeMs}], validCount, staleIds, lowScoreIds, notes}.
// readIds: ids read this session. fileMtimeMs: mtime of the read file (null when unknown), used only for the STALE day count.
function currencyLines(leaf, filePath, agg, readIds, fileMtimeMs) {
  wkLap('study-lock-notice: currencyLines');
  const detail = Array.isArray(agg.detail) ? agg.detail : [];
  const total = detail.length;
  const valid = (agg.validCount === undefined || agg.validCount === null) ? total : Number(agg.validCount);
  const staleIds = Array.isArray(agg.staleIds) ? agg.staleIds : [];
  const lowIds = Array.isArray(agg.lowScoreIds) ? agg.lowScoreIds : [];
  const read = new Set((readIds || []).map((x) => String(x).toLowerCase()));
  const lines = [];
  lines.push('[study-lock] read first so your edit sails through -- currency status for ' + leaf + ' (' + total + ' skill(s)):');
  for (const d of detail) {
    const id = String(d.id);
    let fresh = 'FRESH';
    if (d.stale) {
      let days = '';
      if (d.skillMtimeMs && fileMtimeMs) days = ' (' + psRoundInt((fileMtimeMs - d.skillMtimeMs) / 86400000) + 'd behind)';
      fresh = 'STALE' + days;
    }
    const hasScore = d.score !== undefined && d.score !== null;
    const scoreTag = hasScore ? (d.low ? 'SCORE:' + psRoundInt(Number(d.score)) + '/100 [LOW]' : 'SCORE:' + psRoundInt(Number(d.score)) + '/100') : '';
    const readTag = read.has(id.toLowerCase()) ? 'READ' : 'unread';
    const cmt = d.comment ? '  # ' + d.comment : '';
    const badges = [fresh, scoreTag, readTag].filter((x) => x).join('  ');
    lines.push('  ' + id.padEnd(40) + ' ' + badges.padEnd(38) + ' [' + d.source + ']' + cmt);
  }
  lines.push('  VALID ' + valid + '/' + total + '  ' + (valid >= 3 ? 'OK (>= 3)' : 'NEED MORE (< 3)'));
  const fix = [];
  if (staleIds.length > 0) {
    fix.push('  FIX stale: wkappbot skill edit ' + staleIds[0] + " --add-step '<what changed in " + leaf + ">'");
    for (const sid of staleIds.slice(1)) fix.push('             wkappbot skill edit ' + sid + " --add-step '<what changed in " + leaf + ">'");
  }
  if (lowIds.length > 0) {
    fix.push('  FIX low-score: wkappbot skill edit ' + lowIds[0] + " --like '<verbatim fragment>' (adds no step) or merge two steps with --find/--replace   # need score>=60; an --add-step past 20 steps LOWERS it");
  }
  const unread = detail.map((d) => String(d.id)).filter((id) => !read.has(id.toLowerCase()));
  if (unread.length > 0) fix.push('  FIX unread: wkappbot skill read ' + unread[0] + '   # (then read remaining: ' + unread.join(', ') + ')');
  if (valid < 3 && staleIds.length === 0 && lowIds.length === 0 && unread.length === 0) {
    fix.push('  FIX: only ' + total + " skills registered -- add more '## harness:skill' entries or '#/// wkappbot skill read <id>' markers (need >= 3 valid)");
  }
  for (const f of fix) lines.push(f);
  for (const n of (Array.isArray(agg.notes) ? agg.notes : [])) if (n) lines.push('  note: ' + n);
  if (CHEAP_AGENT_RX.test(filePath)) {
    const stem = path.basename(filePath, path.extname(filePath));
    lines.push("  [CHEAP AGENT] to edit this, work on a sandbox copy '" + stem + "-proto.ps1' -- ROOT reviews and merges.");
  }
  return lines;
}

// ps1 lines 325-340. repoRoot: nearest ancestor holding .git, or '' when unknown.
function unguardedLines(leaf, repoRoot) {
  wkLap('study-lock-notice: unguardedLines');
  const md = repoRoot ? (path.join(repoRoot, 'REFLEX.md').replace(/\\/g, '/')) : '<this-file-repo-root>/REFLEX.md';
  const esc = leaf.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return [
    '==================== !!  UNGUARDED SOURCE  !! ====================',
    '[study-lock] ' + leaf + ' has NO skill-lock -- edits are UNGUARDED and DANGEROUS.',
    '  A silent bug in an unguarded source can BRICK the harness/fleet with NO warning',
    '  (e.g. a null $perfMap.ContainsKey() in wkjobs.ps1 bricked ALL Agent delegation 2026-06-21).',
    '  PROTECT IT NOW -- add a harness:skill rule to the REFLEX.md of the repo where THIS FILE LIVES,',
    "  NOT the session CWD (the study-lock reads the FILE's OWN repo-root REFLEX.md; harness rules never go in CLAUDE.md):",
    '    -> ' + md,
    '  ## harness:skill (?i)[/\\\\]' + esc + '$',
    '  wkappbot skill read <usage-skill>  # Usage',
    '  wkappbot skill read <impl-skill>   # Impl',
    '  wkappbot skill read <task-skill>   # Task',
    '=================================================================='
  ];
}

// ps1 lines 354-358.
function wksplitLine(leaf, filePath, lineCount) {
  wkLap('study-lock-notice: wksplitLine');
  const ext = path.extname(filePath).toLowerCase();
  let tool;
  if (/ps1|psm1/.test(ext)) tool = 'wksplit-ps1.sh <file>';
  else if (ext === '.cs') tool = 'wksplit-cs.sh <file>';
  else tool = '(no dedicated splitter for ' + ext + ' -- read any wksplit-* skill for the 0-token approach)';
  return '[wksplit-lock] ' + leaf + ' is ' + lineCount + ' lines (>400 soft cap). Do NOT hand-split or burn LLM tokens -- use the 0-token deterministic splitter: ' + tool + ' . Lock satisfied by reading ANY wksplit-* skill. wkappbot skill read wksplit-cs-utility';
}

// Get-Content line count: a trailing newline does not add a line.
function countLines(text) {
  wkLap('study-lock-notice: countLines');
  if (!text) return 0;
  const parts = String(text).split(/\r?\n/);
  if (parts[parts.length - 1] === '') parts.pop();
  return parts.length;
}

// ps1 lines 372-378: does an existing harness:skill rule of REFLEX.md or CLAUDE.md already cover the file?
function wksplitCovered(mdText, filePath, leaf) {
  wkLap('study-lock-notice: wksplitCovered');
  const norm = filePath.replace(/\\/g, '/').toLowerCase();
  const leafLow = leaf.toLowerCase();
  const rx = /^## harness:skill\s+(.+)$/gm;
  let m;
  while ((m = rx.exec(mdText)) !== null) {
    const pat = m[1].trim();
    const re = rules.looksRegex(pat) ? rules.psRegex(pat) : new RegExp(rules.globToRegex(pat), 'i');
    if (re && (re.test(norm) || re.test(leafLow))) return true;
  }
  return false;
}

// ps1 lines 379-383: the one write. Appends the auto rule to REFLEX.md once per file; returns the notice line or ''.
function appendWksplitRule(repoRoot, filePath, leaf, lineCount, today) {
  wkLap('study-lock-notice: appendWksplitRule');
  try {
    if (!repoRoot || !fs.existsSync(repoRoot)) return '';
    const mdPath = path.join(repoRoot, 'REFLEX.md');
    const parts = [];
    for (const name of ['REFLEX.md', 'CLAUDE.md']) {
      const p = path.join(repoRoot, name);
      if (fs.existsSync(p)) parts.push(fs.readFileSync(p, 'utf8'));
    }
    const mdText = parts.join('\n');
    const tag = '## wksplit-400-lock ' + leaf;
    const norm = filePath.replace(/\\/g, '/').toLowerCase();
    if (!mdText || mdText.includes(tag) || wksplitCovered(mdText, filePath, leaf) || /\/\.tmp\//.test(norm)) return '';
    const rule = '\n' + tag + ' (auto: ' + lineCount + ' lines, read on ' + today + ')\n## harness:skill **/' + leaf + '\n' +
      'wkappbot skill read proto-to-live-wiring-howto  # Usage: the brief shape and the promotion sequence\n' +
      'wkappbot skill read proto-to-live-wiring-ref  # Impl: every wiring defect paired with the check that caught it\n' +
      'wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: run-verify after edit\n';
    fs.appendFileSync(mdPath, rule + '\n', 'utf8');
    return '[wksplit-lock] auto-registered a harness:skill (wksplit) rule for ' + leaf + ' in ' + path.basename(repoRoot) + '/REFLEX.md -- editing it now requires a wksplit-* skill read first.';
  } catch { return ''; }
}

// The whole duty. deps are injected so the selftest runs on fixed inputs:
//   deps.aggregate(filePath) -> agg | null ; deps.readIds() -> [id] ; deps.isUnguarded(filePath) -> bool ; deps.repoRoot(filePath) -> string
//   deps.fileInfo(filePath) -> {exists, lineCount, mtimeMs} ; deps.today() -> 'yyyy-MM-dd' ; deps.selftestEnv -> bool (wkharness_SELFTEST === '1')
function buildNotice(toolName, input, commandText, deps) {
  wkLap('study-lock-notice: buildNotice');
  try {
    const filePath = targetOfRead(toolName, input, commandText);
    if (!filePath || deps.selftestEnv) return [];
    const leaf = path.basename(filePath.replace(/\\/g, '/'));
    const lines = [];
    const agg = deps.aggregate(filePath);
    const info = deps.fileInfo(filePath) || { exists: false, lineCount: 0, mtimeMs: null };
    if (agg && Array.isArray(agg.detail) && agg.detail.length > 0) {
      for (const l of currencyLines(leaf, filePath, agg, deps.readIds(), info.mtimeMs)) lines.push(l);
    } else if (deps.isUnguarded(filePath)) {
      for (const l of unguardedLines(leaf, deps.repoRoot(filePath))) lines.push(l);
    }
    if (WKSPLIT_SOURCE_RX.test(filePath) && info.exists && info.lineCount > WKSPLIT_LINE_CAP) {
      lines.push(wksplitLine(leaf, filePath, info.lineCount));
      const reg = appendWksplitRule(deps.repoRoot(filePath), filePath, leaf, info.lineCount, deps.today());
      if (reg) lines.push(reg);
    }
    return lines;
  } catch { return []; }
}

module.exports = { buildNotice, targetOfRead, currencyLines, unguardedLines, wksplitLine, wksplitCovered, appendWksplitRule, countLines, psRoundInt, WKSPLIT_LINE_CAP };
