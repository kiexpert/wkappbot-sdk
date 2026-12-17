'use strict';
// wkappbot skill read delegation-completion-reflex-like-spec  # Usage: the like-to-md engraving this module ports (SPEC LIKE-TO-MD)
// wkappbot skill read proto-to-live-wiring  # Impl: one module, the ps1 stays the fallback until every leg is green
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: like-trace.selftest.js and like-trace-parity.js against the ps1
// tools/wkjs/post/like-trace.js -- JS twin of tools/Add-WkLikedReflexToMd.ps1 (owner order 2026-11-13: port the PostToolUse like-trace).
// A successful `wkappbot skill edit ID --like "FRAG" --why "..."` engraves "- FRAG -> wkappbot skill read ID --keep 'FRAG'" under
// "## Liked reflexes [ALL]"; an --add-step or a --find/--replace engraves a "## Skill news [ALL]" line instead. Only the FIRST LINE of the
// command can carry the like (a Write whose body contains one is not a like), the output must hold "[SKILL] Updated:", a fragment with an
// apostrophe is skipped, and a --why sharing no content word with the fragment is skipped. Pure functions take md text in and return md text
// out (null = nothing changes), so the selftest needs no repo. Never throws: addLikedReflexToMd returns '' on any error.
const fs = require('fs');
const path = require('path');
const os = require('os');
const { execFileSync } = require('child_process');
let wkLap = function () {};
try { const c = require('../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) { /* standalone */ }

const LIKED_HEAD = '## Liked reflexes [ALL]';
const NEWS_HEAD = '## Skill news [ALL]';
const EDIT_RE = /\bwkappbot\s+skill\s+edit\s+([A-Za-z0-9._-]+)/i;
const Q = '(?:"([^"]+)"|\'([^\']+)\')';
// Same cap and same measure as .githooks/lib/fat-md-growth.sh (FAT_MD_CAP=32768, grep -vE '^## harness:|^wkappbot skill read ' | wc -c).
const FAT_MD_CAP = 32768;
// Lines evicted by the last update call; read and cleared by takeEvicted() from the entry points.
let lastEvicted = [];

function takeEvicted() {
  wkLap('like-trace: takeEvicted');
  const out = lastEvicted;
  lastEvicted = [];
  return out;
}

// Bytes the cap gate measures: every line except '## harness:' rule lines and 'wkappbot skill read' lines, newline included.
function gateBytes(mdText) {
  wkLap('like-trace: gateBytes');
  const ls = String(mdText === null || mdText === undefined ? '' : mdText).split('\n');
  if (ls.length && ls[ls.length - 1] === '') ls.pop();
  let n = 0;
  for (const l of ls) {
    if (/^## harness:/.test(l) || /^wkappbot skill read /.test(l)) continue;
    n += Buffer.byteLength(l, 'utf8') + 1;
  }
  return n;
}

// Cap eviction for one section. items = the section's lines after the new one was placed; newIdx = where the new line sits in items.
// dropFromTop 'above' = evict the line directly above newIdx (least liked: a re-like moves a line up, a new line is appended last; Liked section); true = from the top; false = from the bottom (oldest in prepend order, Skill news).
// Eviction runs only while the file is past FAT_MD_CAP AND larger than beforeBytes (HEAD's measured size when known, else the size
// before this engrave; the number the fat-md gate compares against). It evicts engraved lines only (never prose, never the new line) until the
// measure is no longer growing, with no fixed count: a long new line may need several short victims. If no engraved victim is
// left and the file still grows past the cap, returns null: the engrave is refused and the md stays unchanged.
function isEngraved(l) {
  wkLap('like-trace: isEngraved');
  return /^- /.test(l) && (/ -> wkappbot skill read \S+ --keep '/.test(l) || /^- wkappbot skill read \S+ --keep /.test(l));
}

function pickVictim(keep, nidx, dropFromTop) {
  wkLap('like-trace: pickVictim');
  if (dropFromTop === 'above') {
    for (let r = nidx - 1; r >= 0; r--) if (isEngraved(keep[r])) return r;
    // Nothing above (a re-like landed the new line at index 0): the least liked engraved line is then the bottom-most one.
    for (let r = keep.length - 1; r > nidx; r--) if (isEngraved(keep[r])) return r;
    return -1;
  }
  const order = [];
  for (let r = 0; r < keep.length; r++) if (r !== nidx) order.push(r);
  if (dropFromTop === false) order.reverse();
  for (const r of order) if (isEngraved(keep[r])) return r;
  return -1;
}

function evictForCap(lines, start, end, items, newIdx, dropFromTop, nl, beforeBytes) {
  wkLap('like-trace: evictForCap');
  const keep = items.slice();
  let nidx = newIdx;
  const before = beforeBytes === undefined ? FAT_MD_CAP : beforeBytes;
  const sizeOf = (its) => gateBytes(lines.slice(0, start).concat(its, lines.slice(end)).join(nl));
  const growing = () => { const s = sizeOf(keep); return s >= FAT_MD_CAP && s > before; };
  const evicted = [];
  while (growing()) {
    const r = pickVictim(keep, nidx, dropFromTop);
    if (r < 0) break;
    evicted.push(keep[r]);
    keep.splice(r, 1);
    if (r < nidx) nidx--;
  }
  if (growing()) return null;
  for (const e of evicted) lastEvicted.push(e);
  return keep;
}

// LINE-COUNT CAPS (owner order 2026-12-04, T4): Liked reflexes keep at most LIKED_MAX engraved lines, Skill news at most NEWS_MAX. The new line is never the victim.
const LIKED_MAX = 30;
const NEWS_MAX = 4;
function capCount(items, nidx, max, dropFromTop) {
  wkLap('like-trace: capCount');
  const keep = items.slice();
  let ni = nidx;
  while (keep.length > max) {
    const r = pickVictim(keep, ni, dropFromTop);
    if (r < 0) break;
    lastEvicted.push(keep[r]);
    keep.splice(r, 1);
    if (r < ni) ni--;
  }
  return keep;
}

function likeContentWords(text) {
  wkLap('like-trace: likeContentWords');
  const out = [];
  for (const m of String(text === null || text === undefined ? '' : text).toLowerCase().matchAll(/[a-z0-9]{4,}/g)) if (!out.includes(m[0])) out.push(m[0]);
  return out;
}

function likeJaccard(a, b) {
  wkLap('like-trace: likeJaccard');
  const wa = likeContentWords(a); const wb = likeContentWords(b);
  if (!wa.length || !wb.length) return 0.0;
  const inter = wa.filter((w) => wb.includes(w)).length;
  return inter / (wa.length + wb.length - inter);
}

function firstLine(command) {
  wkLap('like-trace: firstLine');
  return String(command === null || command === undefined ? '' : command).split(/\r?\n/, 1)[0];
}

function quoted(command, flag) {
  wkLap('like-trace: quoted');
  const m = new RegExp('--' + flag + '\\s+' + Q).exec(String(command));
  if (!m) return null;
  return m[1] !== undefined ? m[1] : m[2];
}

function likeFromCommand(command) {
  wkLap('like-trace: likeFromCommand');
  const m = EDIT_RE.exec(firstLine(command));
  if (!m) return null;
  const frag = quoted(command, 'like');
  if (frag === null) return null;
  const why = quoted(command, 'why');
  return { Id: m[1], Fragment: frag.trim(), Why: why === null ? '' : why };
}

function replaceFromCommand(command) {
  wkLap('like-trace: replaceFromCommand');
  const m = EDIT_RE.exec(firstLine(command));
  if (!m) return null;
  const id = m[1];
  const add = quoted(command, 'add-step');
  if (add !== null) {
    const w = add.split(/\s+/).filter(Boolean);
    return { Id: id, Snippet: w.slice(0, 12).join(' ').trim(), Kind: 'add-step' };
  }
  const oldS = quoted(command, 'find');
  const newS = quoted(command, 'replace');
  if (oldS === null || newS === null) return null;
  let added;
  if (newS.startsWith(oldS)) added = newS.slice(oldS.length);
  else if (newS.endsWith(oldS)) added = newS.slice(0, newS.length - oldS.length);
  else added = newS;
  const w = added.replace(/^[\s;,.()-]+/, '').split(/\s+/).filter(Boolean);
  return { Id: id, Snippet: w.slice(0, 12).join(' ').trim(), Kind: 'replace' };
}

function likedMdName(family) {
  wkLap('like-trace: likedMdName');
  const f = String(family === null || family === undefined ? '' : family);
  if (/^grok/.test(f)) return 'GROK.md';
  if (/^codex/.test(f)) return 'CODEX.md';
  if (/^agy/.test(f)) return 'AGY.md';
  return 'CLAUDE.md';
}

// Splits md text into its lines plus the newline it uses, the way the ps1 does.
function splitMd(mdText) {
  wkLap('like-trace: splitMd');
  const nl = /\r\n/.test(String(mdText || '')) ? '\r\n' : '\n';
  const lines = mdText ? String(mdText).split(/\r?\n/) : [];
  return { nl, lines };
}

// The item block under a heading: [start, end) of the leading "- " lines.
function itemRange(lines, hi) {
  wkLap('like-trace: itemRange');
  let start = hi + 1;
  while (start < lines.length && lines[start] === '') start++;
  let end = start;
  while (end < lines.length && lines[end].startsWith('- ')) end++;
  return [start, end];
}

function updateLikedReflexLines(mdText, id, fragment, max, similar, headBytes) {
  wkLap('like-trace: updateLikedReflexLines');
  lastEvicted = [];
  const mx = max === undefined ? 0 : max;
  const sim = similar === undefined ? 0.7 : similar;
  const { nl, lines } = splitMd(mdText);
  const newLine = '- ' + fragment + " -> wkappbot skill read " + id + " --keep '" + fragment + "'";
  const hi = lines.indexOf(LIKED_HEAD);
  if (hi < 0) {
    let pi = -1;
    for (let k = 0; k < lines.length; k++) { if (/^## (?:Pending|Spokesman mode)\b/i.test(lines[k])) { pi = k; break; } }
    const block = [LIKED_HEAD, '', newLine, ''];
    if (pi >= 0) lines.splice(pi, 0, ...block);
    else { if (lines.length > 0 && lines[lines.length - 1] !== '') lines.push(''); lines.push(...block); }
    return lines.join(nl);
  }
  const [start, end] = itemRange(lines, hi);
  let items = lines.slice(start, end);
  let hit = -1;
  for (let k = 0; k < items.length; k++) {
    const oldFrag = items[k].replace(/^- /, '').replace(/ -> wkappbot skill read [\s\S]*$/, '');
    if (likeJaccard(oldFrag, fragment) >= sim) { hit = k; break; }
  }
  const before = typeof headBytes === 'number' ? headBytes : gateBytes(lines.join(nl));
  let newIdx;
  if (hit >= 0) {
    if (hit === 0 && items[0] === newLine) return null;
    items[hit] = newLine;
    if (hit > 0) { const t = items[hit - 1]; items[hit - 1] = items[hit]; items[hit] = t; }
    newIdx = hit > 0 ? hit - 1 : 0;
  } else {
    items.push(newLine);
    while (mx > 0 && items.length > mx) items.splice(items.length - 2, 1);
    newIdx = items.length - 1;
  }
  // Cap eviction BEFORE the change lands: the new line is never the victim, and a change that would still grow a capped file returns null.
  items = capCount(items, newIdx, LIKED_MAX, 'above');
  newIdx = items.indexOf(newLine);
  items = evictForCap(lines, start, end, items, newIdx, 'above', nl, before);
  if (items === null) return null;
  lines.splice(start, end - start, ...items);
  return lines.join(nl);
}

function skillAgeDays(id, root, now) {
  wkLap('like-trace: skillAgeDays');
  const dirs = [];
  if (root) dirs.push(path.join(root, 'skills'));
  dirs.push('D:/GitHub/WKAppBot/bin/wkappbot.hq/skills');
  const stamp = now === undefined ? Date.now() : now;
  for (const d of dirs) {
    const f = findFile(d, id + '.skill.json');
    if (f) { try { return (stamp - fs.statSync(f).mtimeMs) / 86400000; } catch (_) { /* vanished */ } }
  }
  return null;
}

function findFile(dir, name) {
  wkLap('like-trace: findFile');
  let ents;
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return null; }
  for (const e of ents.slice().sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) { const f = findFile(p, name); if (f) return f; } else if (e.name === name) return p;
  }
  return null;
}

function updateSkillNewsLines(mdText, id, snippet, kind, skillAge, maxAgeDays, headBytes) {
  wkLap('like-trace: updateSkillNewsLines');
  lastEvicted = [];
  const age = skillAge || (() => null);
  const maxAge = maxAgeDays === undefined ? 3 : maxAgeDays;
  const { nl, lines } = splitMd(mdText);
  const tag = kind === 'add-step' ? ' (add-step)' : '';
  const keep = "--keep '" + snippet + "'" + tag;
  const prefix = '- wkappbot skill read ' + id + ' ';
  const hi = lines.indexOf(NEWS_HEAD);
  if (hi < 0) {
    const block = [NEWS_HEAD, '', prefix + keep, ''];
    let si = -1;
    for (let k = 0; k < lines.length; k++) { if (/^## Spokesman mode\b/i.test(lines[k])) { si = k; break; } }
    if (si >= 0) lines.splice(si, 0, ...block);
    else { if (lines.length > 0 && lines[lines.length - 1] !== '') lines.push(''); lines.push(...block); }
    return lines.join(nl);
  }
  const [start, end] = itemRange(lines, hi);
  let items = lines.slice(start, end);
  let found = -1;
  for (let k = 0; k < items.length; k++) { if (items[k].startsWith(prefix)) { found = k; break; } }
  let newLine;
  if (found >= 0) {
    const rest = items[found].slice(prefix.length).trim();
    if (rest.includes("--keep '" + snippet + "'")) return null;
    items.splice(found, 1);
    newLine = rest ? prefix + keep + ' ' + rest : prefix + keep;
  } else {
    newLine = prefix + keep;
  }
  items.unshift(newLine);
  const kept = [];
  for (let k = 0; k < items.length; k++) {
    if (k < 10) { kept.push(items[k]); continue; }
    const m = /^- wkappbot skill read (\S+) /.exec(items[k]);
    const a = age(m ? m[1] : '');
    if (a !== null && a !== undefined && Number(a) < maxAge) kept.push(items[k]);
  }
  // Cap eviction BEFORE the prepend lands: the new line is item 0 here, so the bottom (oldest) lines go first.
  items = evictForCap(lines, start, end, capCount(kept, 0, NEWS_MAX, false), 0, false, nl, typeof headBytes === 'number' ? headBytes : gateBytes(lines.join(nl)));
  if (items === null) return null;
  lines.splice(start, end - start, ...items);
  const after = start + items.length;
  if (after < lines.length && lines[after] !== '') lines.splice(after, 0, '');
  return lines.join(nl);
}

function gitRoot(cwd) {
  wkLap('like-trace: gitRoot');
  try { return execFileSync('git', ['-C', cwd, 'rev-parse', '--show-toplevel'], { encoding: 'utf8', timeout: 10000, stdio: ['ignore', 'pipe', 'ignore'] }).trim(); } catch (_) { return ''; }
}

// Twin of Test-WkSpokesmanSeat (tools/Add-WkLikedReflexToMd.ps1): a session id listed as a whole token on a '## Seat:' line of the repo
// SPOKESMAN.md is a spokesman seat. ps1 -match is case-insensitive, so the line test is too.
function spokesmanSeat(root, sessionId) {
  wkLap('like-trace: spokesmanSeat');
  try {
    if (!root || !sessionId) return false;
    const sm = path.join(root, 'SPOKESMAN.md');
    if (!fs.existsSync(sm)) return false;
    const esc = String(sessionId).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const re = new RegExp('^## Seat:.*(?<![A-Za-z0-9_-])' + esc + '(?![A-Za-z0-9_-])', 'i');
    return fs.readFileSync(sm, 'utf8').replace(/^\uFEFF/, '').split(/\r\n|\r|\n/).some((ln) => re.test(ln));
  } catch (_) { return false; }
}

// Twin of Get-WkFamilyMdPair(...).GlobalPath (tools/wkharness-common-onload-scan/Get-WkFamilyMdPair.ps1): the family's GLOBAL process-name md.
const FAMILY_HOME_DIR = { claude: '.claude', codex: '.codex', agy: '.gemini/antigravity-cli', gemini: '.gemini/antigravity-cli' };
function familyGlobalMd(family, repoRoot, homeRoot) {
  wkLap('like-trace: familyGlobalMd');
  let f = String(family === null || family === undefined ? '' : family).toLowerCase();
  if (!f || f === 'opus' || f === 'sonnet' || f === 'haiku') f = 'claude';
  const name = f === 'gemini' ? 'agy' : f;
  const dir = Object.prototype.hasOwnProperty.call(FAMILY_HOME_DIR, f) ? FAMILY_HOME_DIR[f] : '.' + f;
  return path.join(homeRoot || os.homedir(), dir, name.toUpperCase() + '.md');
}

// Picks the md a liked or skill-news line is engraved into. null = nowhere to write.
// familyMdPair: optional (family, repoRoot, homeRoot) -> global md path, the Get-WkFamilyMdPair seam (familyGlobalMd is the twin).
// sessionId: optional; a spokesman seat (spokesmanSeat) writes SPOKESMAN.md and never takes the family route, like the ps1.
function likedMdTarget(id, cwd, family, homeRoot, opts) {
  wkLap('like-trace: likedMdTarget');
  const o = opts || {};
  if (!cwd || !fs.existsSync(cwd)) return null;
  const root = (o.gitRoot || gitRoot)(cwd);
  if (!root) return null;
  let mdName = likedMdName(family);
  // opts.mdName: a seat with its own md (SPOKESMAN.md on a spokesman seat) takes the like there when that file exists.
  if (o.mdName && fs.existsSync(path.join(root, o.mdName))) mdName = o.mdName;
  const spokesman = !!o.sessionId && spokesmanSeat(root, o.sessionId);
  if (spokesman) mdName = 'SPOKESMAN.md';
  let md = path.join(root, mdName);
  const mine = findFile(path.join(root, 'skills'), id + '.skill.json');
  // opts.repoMd: the skill is NOT a local file (a read-only cached remote skill), yet its like belongs to THIS repo's md, never the global one.
  if (!mine && !spokesman && !o.repoMd && typeof o.familyMdPair === 'function') {
    const g = o.familyMdPair(family, root, homeRoot);
    if (g) md = g;
  }
  let text;
  if (fs.existsSync(md)) text = fs.readFileSync(md, 'utf8').replace(/^\uFEFF/, '');
  else if (mdName !== 'CLAUDE.md') text = '# ' + mdName + ' -- liked reflexes of the ' + family + ' family in this repo (owner 2026-10-09)\n';
  else return null;
  // The fat-md gate compares the staged md with HEAD, so cap eviction must measure against HEAD too (undefined when the md has no HEAD blob).
  let headBytes;
  try {
    const rel = path.relative(root, md).split(path.sep).join('/');
    if (rel && !rel.startsWith('..')) headBytes = gateBytes(execFileSync('git', ['-C', root, 'show', 'HEAD:' + rel], { encoding: 'utf8', timeout: 10000, stdio: ['ignore', 'pipe', 'ignore'] }).replace(/^﻿/, ''));
  } catch (_) { headBytes = undefined; }
  return { Md: md, Text: text, MdName: mdName, Root: root, HeadBytes: headBytes };
}

// A like on a READ-ONLY cached skill (owner design 2026-11-13: "a like on a read-only skill only moves its line in the md, this is harness work"):
// the skill file is never written, the harness records the like in the repo md's Liked reflexes list (SPOKESMAN.md on a spokesman seat, via
// opts.mdName), where an existing line moves up and a new one is added. Same content rules as the hook entry: first line only, no apostrophe,
// the --why shares a content word with the fragment. Returns a one-line note or ''. Never throws.
function evictNotes() {
  wkLap('like-trace: evictNotes');
  // ps1 Get-WkEvictNote: one suffix on the same line, names joined by '; '.
  const names = takeEvicted().map((l) => String(l).slice(0, 60));
  return names.length ? ' [engrave] evicted: ' + names.join('; ') : '';
}

function engraveLike(command, cwd, family, opts) {
  wkLap('like-trace: engraveLike');
  try {
    const like = likeFromCommand(command);
    if (!like || like.Fragment.includes("'")) return '';
    const fw = likeContentWords(like.Fragment);
    if (!likeContentWords(like.Why).filter((w) => fw.includes(w)).length) return '';
    const o = Object.assign({}, opts || {}, { repoMd: true });
    const tg = likedMdTarget(like.Id, cwd, family === undefined ? 'claude' : family, o.homeRoot, o);
    if (!tg) return '';
    const next = updateLikedReflexLines(tg.Text, like.Id, like.Fragment, undefined, undefined, tg.HeadBytes);
    if (next === null) return '[liked-reflex] not engraved into ' + path.basename(tg.Md) + ' (already first, or the cap has nothing evictable left): ' + like.Id;
    fs.mkdirSync(path.dirname(tg.Md), { recursive: true });
    fs.writeFileSync(tg.Md, next);
    return '[liked-reflex] engraved into ' + path.basename(tg.Md) + ': ' + like.Id + evictNotes();
  } catch (_) {
    return '';
  }
}

// Hook entry: returns a one-line note, or '' when nothing was done. Never throws.
function addLikedReflexToMd(command, output, cwd, family, homeRoot, opts) {
  wkLap('like-trace: addLikedReflexToMd');
  try {
    const fam = family === undefined ? 'claude' : family;
    if (!String(output === null || output === undefined ? '' : output).match(/\[SKILL\] Updated:/i)) return ''; // ps1 -notmatch is case-insensitive
    const rep = replaceFromCommand(command);
    if (rep && rep.Snippet && !rep.Snippet.includes("'")) {
      const tg = likedMdTarget(rep.Id, cwd, fam, homeRoot, opts);
      if (!tg) return '';
      const newNews = updateSkillNewsLines(tg.Text, rep.Id, rep.Snippet, rep.Kind, (i) => skillAgeDays(i, tg.Root), undefined, tg.HeadBytes);
      fs.mkdirSync(path.dirname(tg.Md), { recursive: true });
      if (newNews !== null) { fs.writeFileSync(tg.Md, newNews); return '[skill-news] engraved into ' + path.basename(tg.Md) + ': ' + rep.Id + evictNotes(); }
      return '';
    }
    const like = likeFromCommand(command);
    if (!like) return '';
    if (like.Fragment.includes("'")) return '';
    const fw = likeContentWords(like.Fragment);
    const ww = likeContentWords(like.Why);
    if (!ww.filter((w) => fw.includes(w)).length) return '[liked-reflex] not engraved: --why shares no 4-letter word with the fragment (repeat a word of the liked sentence in --why)'; // ps1 Add-WkLikedReflexToMd.ps1 line 359 returns this note
    const tg = likedMdTarget(like.Id, cwd, fam, homeRoot, opts);
    if (!tg) return '';
    const next = updateLikedReflexLines(tg.Text, like.Id, like.Fragment, undefined, undefined, tg.HeadBytes);
    if (next === null) return '';
    fs.mkdirSync(path.dirname(tg.Md), { recursive: true });
    fs.writeFileSync(tg.Md, next);
    return '[liked-reflex] engraved into ' + path.basename(tg.Md) + ': ' + like.Id + evictNotes();
  } catch (_) {
    return '';
  }
}

module.exports = { likeContentWords, likeJaccard, likeFromCommand, replaceFromCommand, likedMdName, updateLikedReflexLines, updateSkillNewsLines, skillAgeDays, likedMdTarget, spokesmanSeat, familyGlobalMd, addLikedReflexToMd, engraveLike, gateBytes, evictForCap, takeEvicted, FAT_MD_CAP };
