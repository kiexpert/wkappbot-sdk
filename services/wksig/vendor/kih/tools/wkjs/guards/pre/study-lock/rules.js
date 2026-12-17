'use strict';
// tools/wkjs/guards/pre/study-lock/rules.js -- the study-lock REQUIRED-SKILL resolver. A port of the PowerShell truth in
// tools/wkharness-common-skilllock.ps1: Get-WkAggregatedSkillLockRules (sources, freshness, score, valid count),
// Get-wkharnessSkillRules (the "## harness:skill <pattern>" blocks), Get-WkClaudeMdMatchedSkills (glob/regex match) and
// Convert-WkGlobToRegex (tools/wkharness-common-utils.ps1). Reads files only; never writes.
// Not ported (fail-open, see REPORT.md): skill-store existence and skill file mtimes (the stale check), base scores
// (taken from the caller: the parity case state, else 100 = the ps1 "uncomputable score is NOT low" rule).
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../../contract');

// The live $script:WkSourceFileExtRegex: tools/wkharness-common.ps1 line 13 sets it before the heart runs, and the heart
// (line 61) keeps an existing value. The narrower list in wkharness-heart-v2.ps1 line 62 is only the fallback.
// PowerShell -match is case-insensitive, so this is /i.
const SOURCE_EXT_RE = /\.(?:cs|csproj|sln|csx|ps1|psm1|psd1|py|pyw|ts|tsx|js|jsx|cpp|cc|cxx|c|hh|hpp|hxx|h|go|rs|java|kt|swift|mm|m|vb|fs|fsx|fsi|rb|php|sql|sh|bash|cmd|bat)$/i;
const LOW_SCORE = 60;
const DEFAULT_SCORE = 100;

function isSourcePath(target) {
  wkLap('study-lock: isSourcePath');
  return SOURCE_EXT_RE.test(String(target || '').replace(/\\/g, '/'));
}

// A PowerShell pattern as a JS RegExp: a leading (?i)/(?im) becomes flags; every match is case-insensitive, as
// PowerShell -match is. Returns null when the pattern does not compile in JS (the rule then matches nothing).
function psRegex(pattern) {
  wkLap('study-lock: psRegex');
  let p = String(pattern);
  let multi = false;
  const flags = p.match(/^\(\?([imsx]+)\)/);
  if (flags) { multi = flags[1].includes('m'); p = p.slice(flags[0].length); }
  try { return new RegExp(p, multi ? 'im' : 'i'); } catch { return null; }
}

// Convert-WkGlobToRegex: ** and * and ? with / as the separator, everything else literal.
function globToRegex(pattern) {
  wkLap('study-lock: globToRegex');
  const s = String(pattern).replace(/\\/g, '/');
  let out = '';
  let i = 0;
  while (i < s.length) {
    if (s.startsWith('**/', i)) { out += '(?:.*/)?'; i += 3; }
    else if (s.startsWith('**', i)) { out += '.*'; i += 2; }
    else if (s[i] === '*') { out += '[^/]*'; i += 1; }
    else if (s[i] === '?') { out += '[^/]'; i += 1; }
    else { out += /[\\^$.|?*+()[\]{}]/.test(s[i]) ? '\\' + s[i] : s[i]; i += 1; }
  }
  return '.*' + out + '.*';
}

// The ps1 auto-detect: a regex carries regex-only syntax ((?..), a backslash, a ^ or $ anchor, a {n} quantifier).
function looksRegex(pat) {
  wkLap('study-lock: looksRegex');
  return /\(\?/.test(pat) || pat.includes('\\') || /[\^$]/.test(pat) || /\{\d/.test(pat);
}

function ruleRegex(pattern) {
  wkLap('study-lock: ruleRegex');
  if (looksRegex(pattern)) return psRegex(pattern);
  try { return new RegExp(globToRegex(pattern), 'i'); } catch { return null; }
}

// Get-wkharnessSkillRules: each "## harness:skill <pattern>" header owns the "wkappbot skill read <id>" lines below it
// (blank and "#" prose lines are skipped; any other line or the next "##" ends the block).
function parseRules(text) {
  wkLap('study-lock: parseRules');
  const lines = String(text).split(/\r?\n/);
  const head = /^\s*##\s+harness:skill\s+(.+?)\s*$/i;
  const read = /^\s*wkappbot\s+skill\s+read\s+([A-Za-z0-9_.-]+)\b[ \t]*(#[^\r\n]*)?/i;
  const rules = [];
  for (let i = 0; i < lines.length; i++) {
    const h = lines[i].match(head);
    if (!h) continue;
    const rule = { pattern: h[1].trim(), ids: [], comments: {}, notes: [] };
    let j = i + 1;
    while (j < lines.length) {
      const next = lines[j];
      if (/^\s*##\s+/.test(next)) break;
      const r = next.match(read);
      if (r) {
        if (!rule.ids.includes(r[1])) rule.ids.push(r[1]);
        // the "# Usage: ..." note after the id is shown beside the skill in the read-time notice (ps1 Detail[].Comment)
        if (r[2] && !rule.comments[r[1]]) rule.comments[r[1]] = r[2].replace(/^#\s*/, '').trim();
      }
      else if (next.trim().length === 0) { /* blank line inside the block */ }
      else if (/^\s*#/.test(next)) {
        // a prose line under the heading is a note printed under the read-time table (ps1 Get-wkharnessSkillRules Notes)
        const noteText = next.replace(/^\s*#+\s?/, '').trim();
        if (noteText.length > 0) rule.notes.push(noteText);
      }
      else break;
      j++;
    }
    rules.push(rule);
    i = j - 1;
  }
  return rules;
}

// Every skill id a CLAUDE.md/REFLEX.md rule set names for this path (the ps1 matches the repo-relative path OR the
// absolute path, so a glob written either way matches).
function matchedIds(rules, relPath, normEdit, commentsOut, notesOut) {
  wkLap('study-lock: matchedIds');
  const out = [];
  for (const rule of rules) {
    const rx = ruleRegex(rule.pattern);
    if (!rx) continue;
    if (!rx.test(relPath) && !rx.test(normEdit)) continue;
    for (const id of rule.ids) {
      out.push(id);
      // optional fourth argument: collects the lock-line note of each id (first note wins)
      if (commentsOut && rule.comments && rule.comments[id] && !commentsOut[id]) commentsOut[id] = rule.comments[id];
    }
    // optional fifth argument: collects each matched rule's prose notes once, in match order (ps1 Notes)
    if (notesOut && rule.notes) for (const n of rule.notes) if (!notesOut.includes(n)) notesOut.push(n);
  }
  return out;
}

// Inline "wkappbot skill read <id>" references in a source file body (the ps1 lookbehind (?<!`n) is kept verbatim).
function inlineIds(content) {
  wkLap('study-lock: inlineIds');
  const out = [];
  const rx = /(?<!`n)wkappbot\s+skill\s+read\s+([A-Za-z0-9_.-]+)\b/gi;
  let m;
  // A skill id is lowercase, hyphen-separated and at least four characters (the same shape the verify probe reads by).
  // Prose such as "wkappbot skill read X" or "read A; ... read B" in a locked ps1 comment is not a required read.
  while ((m = rx.exec(content)) !== null) if (/^[a-z][a-z0-9_-]{3,}$/.test(m[1])) out.push(m[1]);
  return out;
}

function readText(file) {
  wkLap('study-lock: readText');
  try { return fs.readFileSync(file, 'utf8'); } catch { return null; }
}

// Get-WkFileRepoRoot: the nearest ancestor holding a .git entry, forward slashes, or null.
function fileRepoRoot(abs) {
  wkLap('study-lock: fileRepoRoot');
  let dir = path.dirname(abs);
  for (let i = 0; i < 40; i++) {
    if (fs.existsSync(path.join(dir, '.git'))) return dir.replace(/\\/g, '/').replace(/\/+$/, '');
    const parent = path.dirname(dir);
    if (!parent || parent === dir) break;
    dir = parent;
  }
  return null;
}

function scoreOf(scores, id) {
  wkLap('study-lock: scoreOf');
  const v = scores.get(String(id).toLowerCase());
  return typeof v === 'number' ? v : DEFAULT_SCORE;
}

// Adds ids not yet seen (case-insensitive, the ps1 $seen HashSet) and returns the ids newly added by this source.
function admitIds(acc, ids, scores, source, comments) {
  wkLap('study-lock: admitIds');
  const fresh = [];
  for (const id of ids) {
    if (!id) continue;
    const key = id.toLowerCase();
    if (acc.seen.has(key)) continue;
    acc.seen.add(key);
    const score = scoreOf(scores, id);
    // source is the ps1 Detail[].Source word (inline, fileRepo or global); comment is the lock-line note, '' when none
    acc.detail.push({ id, score, low: score < LOW_SCORE, source: source || '', comment: (comments && comments[id]) || '' });
    fresh.push(id);
  }
  return fresh;
}

// Get-WkAggregatedSkillLockRules. opts: {target, repoRoot, scores: Map(lowercase id -> score), includeGlobal,
// globalClaudeMd}. Returns {allRequired, detail, validCount, staleIds, lowScoreIds, hasExplicit}.
function aggregate(opts) {
  wkLap('study-lock: aggregate');
  const abs = path.resolve(opts.repoRoot, String(opts.target));
  const norm = abs.replace(/\\/g, '/');
  const acc = { seen: new Set(), detail: [] };
  const allNotes = [];
  const src = { inline: [], fileRepo: [], global: [] };

  const content = readText(abs);
  if (content !== null && SOURCE_EXT_RE.test(norm)) src.inline = admitIds(acc, inlineIds(content), opts.scores, 'inline');

  const specs = [];
  const root = fileRepoRoot(abs);
  if (root) {
    specs.push([path.join(root, 'CLAUDE.md'), root, 'fileRepo']);
    specs.push([path.join(root, 'REFLEX.md'), root, 'fileRepo']);
  }
  if (opts.includeGlobal && opts.globalClaudeMd) {
    specs.push([opts.globalClaudeMd, null, 'global']);
    specs.push([opts.globalClaudeMd.replace(/CLAUDE\.md$/, 'REFLEX.md'), null, 'global']);
  }
  for (const [claudePath, rootForRel, source] of specs) {
    const text = readText(claudePath);
    let relPath = norm;
    if (rootForRel && norm.toLowerCase().startsWith(rootForRel.toLowerCase() + '/')) relPath = norm.slice(rootForRel.length + 1);
    const notes = {};
    const ids = text === null ? [] : matchedIds(parseRules(text), relPath, norm, notes, allNotes);
    // concat, not assign: CLAUDE.md and REFLEX.md are both 'fileRepo' sources and the second (often empty) one used to erase the first
    src[source] = src[source].concat(admitIds(acc, ids, opts.scores, source, notes));
  }

  const lowScoreIds = acc.detail.filter((d) => d.low).map((d) => d.id);
  return {
    allRequired: acc.detail.map((d) => d.id),
    detail: acc.detail,
    validCount: acc.detail.filter((d) => !d.low).length,
    staleIds: [],
    lowScoreIds,
    hasExplicit: src.fileRepo.length + src.global.length > 0,
    notes: allNotes,
  };
}

module.exports = { aggregate, isSourcePath, parseRules, matchedIds, inlineIds, fileRepoRoot, globToRegex, psRegex, looksRegex, SOURCE_EXT_RE, LOW_SCORE, DEFAULT_SCORE };
