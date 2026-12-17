// stop-predicates.js -- CommonJS node port of the Stop skill-ref paragraph predicates. Zero npm deps.
// Ported from (PowerShell, LF line endings, ASCII):
//   tools/wkharness-claude-stop/Test-WkStopGates.ps1 lines 539-756:
//     Test-WkStopSkillDistinct      -> stopSkillDistinct
//     Test-WkReflexTwoLines         -> reflexTwoLines
//     Test-WkLastParagraphHealing   -> lastParagraphHealing
//     Test-WkHasOrdinaryParagraph   -> hasOrdinaryParagraph
//     Test-WkQuoteNotRecitedElsewhere -> quoteNotRecitedElsewhere
//   tools/wkharness-claude-stop/Test-WkReflexEngraved.ps1 -> reflexEngraved
//   tools/wkharness-claude-stop/Test-WkStopStrayFiller.ps1 -> stopStrayFiller
//   tools/wkharness-claude-stop/Test-WkStopSectorMode.ps1  -> stopSectorMode, stopSectorReportOk
//   tools/wkharness-claude-stop/Get-WkStopLoopNudge.ps1    -> loopNudge
// The library half (lines 1-538 of Test-WkStopGates.ps1) is NOT ported here; it is injected as the
// final `lib` argument. Shape this module relies on:
//   lib.replyParagraphs(text)            -> [{ body, keep }]   (PS Get-WkReplyParagraphs; Body / Keep)
//   lib.getSkillFile(id)                 -> truthy when the skill file resolves   (PS Get-WkSkillFile)
//   lib.resolveReadFullPath(path, rs)    -> truthy when the path is in the read set (PS Resolve-WkReadFullPath)
//   lib.repoRoot                         -> repo root (PS: Split-Path (Split-Path $PSScriptRoot))
// PowerShell hashtables compare keys case-insensitively; ciSet() reproduces that.
// PowerShell -match with a [regex] right-hand side is case-SENSITIVE unless the pattern says (?i);
// string right-hand sides are case-INSENSITIVE. Each regex below carries the flag its ps1 source gets.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const DEFAULT_STRAY_WORDS = ['court'];
const RX_SKILL_CORE = /-(howto|ref(?:-t[0-9])?|ref-t[0-9])$/i;
const RX_HEALING = /^\s*reflex[- ](?:reinforce|healing|heal|improvement|strengthening|strengthen)\s*:\s*\S/i;
const RX_FILE_READ_LINE = /wkappbot\s+file\s+read\s+(?:(?:[A-Za-z]:)?[A-Za-z0-9_./\\-]+\.md)\s+--keep\s+['"][^'"]{8,}['"]/;
const RX_SKILL_READ_LINE = /wkappbot\s+skill\s+read\s+[A-Za-z0-9][A-Za-z0-9_-]*(?:-[A-Za-z0-9_-]+)*\s+--keep\s+['"][^'"]{8,}['"]/;
const RX_EVIDENCE_LINE = /^\s*wkappbot\s+(?:skill|file)\s+read\s+\S+\s+--keep\s+'[^']{8,}'/im;
const RX_NOT_EXEMPT_ERR = /error/i;
const RX_TYPE_ID = /^Type\s+Id/i;
const RX_AGENT = /agent-/i;
const RX_RECITE_ID_A = /(?<Id>\S+)\s+.*?Matches[`\s]*(?<Matches>\d+)/i;
const RX_RECITE_ID_B = /(?<Id>[a-f0-9]{8,})\s+.*?(?<Matches>\d+)\s*$/i;
const RX_RECITE_FALSE_POS = /wkappbot\s+(?:skill|file)\s+(?:read|edit).*--keep/i;
const RX_REFLEX_LABEL_G = /Reflex[- ](?:reinforce|healing|heal|improvement|strengthening|strengthen):/gi;
const RX_READ_SKILL_ID = /wkappbot\s+skill\s+read\s+([a-z0-9][a-z0-9-]*)\s+--keep/;
const RX_TOOL_USE = /"type"\s*:\s*"tool_use"/i;
const RX_USER_TYPE = /"type"\s*:\s*"user"/i;
const RX_IS_META = /"isMeta"\s*:\s*true/i;
// CONTINUATION (owner 2026-11-16): a turn opened only by a harness notification continues the previous owner turn, so these rows
// never start a turn (same list as skillref-lib TURNKEY_SKIP_RX and Test-WkStopLintOwnerWaiting).
const RX_NOT_A_TURN_START = /Stop hook feedback|task-notification|cross-session-message|SYSTEM NOTIFICATION|Another Claude session sent a message|Subagent hand-back|agent-message from=|Your previous response had no visible output|MESSAGE FROM NON-USER SOURCE|Request interrupted by user/i;
const RX_EDIT_VERB = /--replace\b|--move-to\b|--delete-step\b/i;
const RX_SIDECHAIN = /"isSidechain"\s*:\s*true/i;
const RX_SUBAGENT_PATH = /subagents[\\/]agent-/i;
const RX_SECTOR_EVIDENCE_G = /wkappbot\s+(skill|file)\s+read\s+(\S+)[^\r\n]*?--keep\s+(['"])(.{8,}?)\3/g;
const RX_SECTOR_HEALING = /^Reflex[- ](?:reinforce|healing|heal|improvement|strengthening|strengthen):/i;

const MSG_NO_ORDINARY = "[cite-refused:no-ordinary-paragraph] Final reply needs at least one ordinary cited paragraph plus the Reflex-reinforce paragraph.\nFIX: wkappbot skill read SKILL_ID --keep 'ONE SENTENCE COPIED FROM A STEP OF THAT SKILL' (run the bare read first and copy a printed sentence; a quote is spent once a gate reads it)\nMost common cause: you ended with only the Reflex-reinforce paragraph and no ordinary work paragraphs.\n\nReflex-reinforce: add at least one ordinary paragraph that names a skill or md file you read and cites evidence.";

function isBlank(v) {
  wkLap('isBlank');
  return v === null || v === undefined || String(v).trim() === '';
}

function keyList(ids) {
  wkLap('keyList');
  if (!ids) return [];
  if (ids instanceof Map) return Array.from(ids.keys());
  if (ids instanceof Set) return Array.from(ids.values());
  if (Array.isArray(ids)) return ids.slice();
  return Object.keys(ids);
}

// PowerShell @{} hashtable: keys compare case-insensitively.
function ciSet(ids) {
  wkLap('ciSet');
  const s = new Set();
  for (const k of keyList(ids)) s.add(String(k).toLowerCase());
  return s;
}

function hasOwn(obj, key) {
  wkLap('hasOwn');
  return obj !== null && typeof obj === 'object' && Object.prototype.hasOwnProperty.call(obj, key);
}

// .NET Regex.Escape character set (verified with pwsh 2026-11-06): \ * + ? | { [ ( ) ^ $ . # and space;
// tab, newline, form feed, carriage return as escapes; vertical tab, ] and } left alone.
function dotnetEscape(s) {
  wkLap('dotnetEscape');
  let out = '';
  for (const ch of String(s)) {
    if ('\\*+?|{[()^$.#'.indexOf(ch) >= 0) out += '\\' + ch;
    else if (ch === ' ') out += '\\ ';
    else if (ch === '\t') out += '\\t';
    else if (ch === '\n') out += '\\n';
    else if (ch === '\f') out += '\\f';
    else if (ch === '\r') out += '\\r';
    else out += ch;
  }
  return out;
}

// Regex escape for patterns this module compiles itself (valid under the u flag too).
function escapeRx(s) {
  wkLap('escapeRx');
  return String(s).replace(/[\\^$.*+?()[\]{}|\/]/g, '\\$&');
}

// [Math]::Round(x) with the default MidpointRounding.ToEven (2.5 -> 2, 3.5 -> 4, -2.5 -> -2).
function roundHalfEven(x) {
  wkLap('roundHalfEven');
  const f = Math.floor(x);
  const d = x - f;
  if (d < 0.5) return f;
  if (d > 0.5) return f + 1;
  return (f % 2 === 0) ? f : f + 1;
}

// Read the first n lines of a file as PowerShell Get-Content -TotalCount n would.
function readFirstLines(p, n) {
  wkLap('readFirstLines');
  const fd = fs.openSync(p, 'r');
  try {
    const buf = Buffer.alloc(65536);
    const got = fs.readSync(fd, buf, 0, buf.length, 0);
    return buf.toString('utf8', 0, got).split(/\r?\n/).slice(0, n);
  } finally {
    fs.closeSync(fd);
  }
}

// Test-WkStopSkillDistinct (ps1 539-566). No try in the ps1; a throw here fails open.
function stopSkillDistinct(allCitedSkills, readSet, lib) {
  wkLap('stopSkillDistinct');
  try {
    const paras = Array.isArray(allCitedSkills) ? allCitedSkills : [];
    if (paras.length < 3) return { pass: true, reason: 'Fewer than 3 cited paragraphs' };
    const seen = new Set();
    for (const p of paras) {
      const ids = (p === null || p === undefined) ? [] : (Array.isArray(p) ? p : [p]);
      for (const skillId of ids) {
        const coreId = String(skillId).replace(RX_SKILL_CORE, '');
        const key = coreId.toLowerCase();
        if (seen.has(key)) {
          const others = keyList(readSet && readSet.ids).filter((k) => String(k).toLowerCase() !== key);
          const otherText = others.length > 0 ? String(others[0]) : 'harness-stop-guard';
          return {
            pass: false,
            reason: '[skill-distinct-paragraph-gate] Each cited paragraph must use a different core skill. ' + coreId + ' was named in two paragraphs. Other read skill: ' + otherText + '.\nFIX: wkappbot skill read SKILL_ID --keep \'ONE SENTENCE COPIED FROM A STEP OF THAT SKILL\' (run the bare read first and copy a printed sentence; a quote is spent once a gate reads it)\nMost common cause: you reused the same skill id across multiple cited paragraphs when citing two or more.\n\nReflex-reinforce: cite a different core skill in each paragraph.'
          };
        }
        seen.add(key);
      }
    }
    return { pass: true, reason: 'All cited skill ids are distinct' };
  } catch (e) {
    return { pass: true, reason: 'fail-open: ' + (e && e.message) };
  }
}

// Test-WkReflexTwoLines (ps1 568-590). Both regexes are [regex] objects in the ps1: case-SENSITIVE.
function reflexTwoLines(reflexKeepText, lib) {
  wkLap('reflexTwoLines');
  if (isBlank(reflexKeepText)) {
    return { pass: false, reason: "[reflex-two-lines-gate] Reflex-reinforce paragraph needs two evidence lines.\nFIX: wkappbot skill read harness-stop-guard --keep 'two evidence lines under reflex'\nThe first line must be: wkappbot file read OFFICIAL_MD --keep 'quote'\nThe second line must be: wkappbot skill read SKILL_ID --keep 'quote'\n" };
  }
  const text = String(reflexKeepText);
  if (!RX_FILE_READ_LINE.test(text)) {
    return { pass: false, reason: "[reflex-two-lines-gate] Reflex-reinforce paragraph needs a file read evidence line.\nFIX: wkappbot skill read harness-stop-guard --keep 'two evidence lines under reflex'\nAdd: wkappbot file read OFFICIAL_MD --keep 'a sentence from that md file'\n" };
  }
  if (!RX_SKILL_READ_LINE.test(text)) {
    return { pass: false, reason: "[reflex-two-lines-gate] Reflex-reinforce paragraph needs a skill read evidence line.\nFIX: wkappbot skill read harness-stop-guard --keep 'two evidence lines under reflex'\nAdd: wkappbot skill read SKILL_ID --keep 'a sentence from that skill'\n" };
  }
  return { pass: true, reason: 'Both evidence lines present' };
}

// Test-WkLastParagraphHealing (ps1 592-636).
function lastParagraphHealing(replyText, lib) {
  wkLap('lastParagraphHealing');
  try {
    if (!isBlank(replyText) && String(replyText).length < 40) return { pass: true, reason: 'Short reply (under 40 chars)' };
    const paras = (lib.replyParagraphs(replyText) || []);
    if (paras.length === 0) return { pass: true, reason: 'No paragraphs (tool-only reply)' };
    let lastPara = null;
    for (let i = paras.length - 1; i >= 0; i--) {
      if (!isBlank(paras[i].body)) { lastPara = paras[i]; break; }
    }
    if (lastPara === null) return { pass: true, reason: 'No body paragraphs (tool-only reply)' };
    const lastText = String(lastPara.body).trim();
    if (!RX_HEALING.test(lastText)) {
      return { pass: false, reason: "[cite-refused:no-improvement-paragraph] Final reply must end with a Reflex-reinforce: paragraph (Reflex-reinforce and Reflex-strengthening are still accepted).\nFIX: wkappbot skill read harness-stop-guard --keep 'every final reply ends with a paragraph labelled Reflex-reinforce'\nMost common cause: your final paragraph does not start with Reflex-reinforce:" };
    }
    const keep = lastPara.keep === null || lastPara.keep === undefined ? '' : String(lastPara.keep);
    if (!RX_EVIDENCE_LINE.test(keep)) {
      return { pass: false, reason: "[cite-refused:no-improvement-paragraph] Reflex-reinforce paragraph needs an evidence line with wkappbot skill/file read and --keep.\nFIX: wkappbot skill read harness-stop-guard --keep 'add the --keep line with a quote from the cited item'\nMost common cause: the Reflex-reinforce paragraph has no --keep evidence line." };
    }
    const twoLines = reflexTwoLines(keep, lib);
    if (twoLines.pass === false) return twoLines;
    return { pass: true, reason: 'Final paragraph has Reflex-reinforce label with evidence and two evidence lines' };
  } catch (e) {
    return { pass: true, reason: 'fail-open: ' + (e && e.message) };
  }
}

// Test-WkHasOrdinaryParagraph (ps1 638-665).
function hasOrdinaryParagraph(paragraphs, lib) {
  wkLap('hasOrdinaryParagraph');
  try {
    if (!paragraphs || paragraphs.length === 0) return { pass: false, reason: MSG_NO_ORDINARY };
    let ordinaryCount = 0;
    for (const p of paragraphs) {
      if (!isBlank(p.body) && !RX_HEALING.test(String(p.body).trim())) ordinaryCount++;
    }
    if (ordinaryCount === 0) return { pass: false, reason: MSG_NO_ORDINARY };
    return { pass: true, reason: 'At least one ordinary paragraph present' };
  } catch (e) {
    return { pass: true, reason: 'fail-open: ' + (e && e.message) };
  }
}

// Test-WkQuoteNotRecitedElsewhere (ps1 667-756). Returns a block string, or null (allow).
// opts: { timeoutMs = 800, mockIndexerOutput = '', wkhippo = 'wkhippo' }. Temp dir under os.tmpdir(), 'wkjs-' prefix.
function quoteNotRecitedElsewhere(quote, sessionId, opts, lib) {
  wkLap('quoteNotRecitedElsewhere');
  let tmpDir = null;
  try {
    const o = opts || {};
    const timeoutMs = o.timeoutMs === undefined ? 800 : o.timeoutMs;
    const mock = o.mockIndexerOutput || '';
    const bin = o.wkhippo || 'wkhippo';
    if (isBlank(quote) || isBlank(sessionId)) return null;
    const q = String(quote);
    const prefix = q.length > 60 ? q.substring(0, 60) : q;
    const pattern = String.raw`(?:wkappbot\s+(?:skill|file)\s+(?:read|edit).*?)?--keep\s+['"]?` + dotnetEscape(prefix);
    const stopWords = ['the', 'and', 'that', 'this', 'with', 'from', 'have', 'been', 'were', 'will'];
    const words = q.split(/[^\p{L}\p{Mn}\p{Nd}\p{Pc}]+/u)
      .filter((w) => w.length >= 5 && stopWords.indexOf(w.toLowerCase()) < 0)
      .sort((a, b) => b.length - a.length);
    if (words.length === 0) return null;
    const keyword = words[0];
    let content;
    if (mock) {
      content = mock;
    } else {
      tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'wkjs-wk-recite-'));
      const outFile = path.join(tmpDir, 'result.txt');
      const fd = fs.openSync(outFile, 'w');
      let r;
      try {
        r = spawnSync(bin, ['recent', '--hours', '168', '--regex', pattern, keyword], { stdio: ['ignore', fd, 'ignore'], timeout: timeoutMs });
      } finally {
        fs.closeSync(fd);
      }
      if (!r || r.error) return null;
      content = fs.existsSync(outFile) ? fs.readFileSync(outFile, 'utf8') : '';
    }
    if (isBlank(content)) return null;
    const lines = String(content).split('\n').filter((l) => l.trim() !== '');
    for (const line of lines) {
      if (RX_NOT_EXEMPT_ERR.test(line) || RX_TYPE_ID.test(line) || RX_AGENT.test(line) || new RegExp(String(sessionId), 'i').test(line)) continue;
      const m = RX_RECITE_ID_A.exec(line) || RX_RECITE_ID_B.exec(line);
      if (m) {
        const matchesCount = m.groups.Matches ? parseInt(m.groups.Matches, 10) : 0;
        const otherId = m.groups.Id ? String(m.groups.Id) : '';
        if (matchesCount > 0 && !isBlank(otherId)) {
          if (RX_RECITE_FALSE_POS.test(line)) continue;
          const shortQuote = q.length > 50 ? q.substring(0, 50) + '...' : q;
          return '[skill-keep-recited-gate] BLOCKED: quote recently used in another session.\nSession: ' + otherId + ' (match count: ' + matchesCount + ')\nQuote: ' + shortQuote + '\n\nFIX: Use a new sentence from a different place in the skill.';
        }
      }
    }
    return null;
  } catch (e) {
    return null;
  } finally {
    if (tmpDir) {
      try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch (_) {}
    }
  }
}

// Words of a text: whitespace-split and lowercased (engrave r1 counts words this way).
function engraveWords(s) {
  wkLap('engraveWords');
  // seat 1202 (G17): edge punctuation is not part of a word, or "window." in the quote never equals "window" in the heal text.
  return String(s).toLowerCase().split(/\s+/).map((w) => w.replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu, '')).filter((w) => w !== '');
}

// True when quote and added share n consecutive words (case-insensitive, whitespace-split).
function sharesRun(quote, added, n) {
  wkLap('sharesRun');
  const q = engraveWords(quote);
  const a = engraveWords(added);
  if (q.length < n || a.length < n) return false;
  const seen = new Set();
  for (let j = 0; j + n <= a.length; j++) seen.add(a.slice(j, j + n).join(' '));
  for (let i = 0; i + n <= q.length; i++) { if (seen.has(q.slice(i, i + n).join(' '))) return true; }
  return false;
}

// Texts this turn's edit lines wrote (lines from index start on). id names one skill, '' means any skill.
// kinds picks the values: 'add-step', 'text', 'why' verbatim; 'replace' minus its --find part (the found text was already there).
function engraveAddedTexts(lines, start, id, kinds) {
  wkLap('engraveAddedTexts');
  const out = [];
  try {
    const want = new Set(kinds || ['add-step', 'text', 'why', 'replace']);
    const idRx = id ? new RegExp('wkappbot\\s+skill\\s+edit\\s+' + escapeRx(id) + '(?![a-z0-9-])', 'i') : /wkappbot\s+skill\s+edit\s+\S/i;
    for (let i = start; i < lines.length; i++) {
      const ln = lines[i];
      if (!RX_TOOL_USE.test(ln)) continue;
      let row;
      try { row = JSON.parse(ln); } catch (_) { continue; }
      const cmds = [];
      if (row && row.input && row.input.command) cmds.push(String(row.input.command));
      const content = row && row.message ? row.message.content : null;
      for (const c of (Array.isArray(content) ? content : [])) { if (c && c.input && c.input.command) cmds.push(String(c.input.command)); }
      for (const cmd of cmds) {
        if (!idRx.test(cmd) || /--like\b/.test(cmd)) continue;
        const vals = new Map();
        for (const mm of cmd.matchAll(/--(find|replace|add-step|text|why)\s+(?:"((?:[^"\\]|\\.)*)"|'([^']*)')/g)) {
          const v = mm[2] !== undefined ? mm[2] : (mm[3] !== undefined ? mm[3] : '');
          if (!vals.has(mm[1])) vals.set(mm[1], []);
          vals.get(mm[1]).push(v);
        }
        const finds = vals.get('find') || [];
        for (const k of ['add-step', 'text', 'why']) { if (want.has(k)) for (const v of (vals.get(k) || [])) out.push(v); }
        if (want.has('replace')) {
          for (const r of (vals.get('replace') || [])) {
            let novel = r;
            for (const f of finds) { if (f && novel.includes(f)) novel = novel.split(f).join(' '); }
            out.push(novel);
          }
        }
      }
    }
  } catch (_) { return []; }
  return out;
}

// Test-WkReflexEngraved (Test-WkReflexEngraved.ps1). Fallback sidecar lives under lib.repoRoot/.tmp.
// ENGRAVE r1 (owner 2026-11-16): this turn's heal counts only when its --replace or --add-step text shares
// 4 consecutive words with the --keep quote of the Reflex-reinforce paragraph. --move-to and --delete-step alone do not count.
function reflexEngraved(replyText, tail, liked, lib) {
  wkLap('reflexEngraved');
  const ok = { pass: true, reason: '' };
  try {
    if (process.env.WK_REFLEX_ENGRAVE_GATE === '0') return ok;
    if (isBlank(replyText) || isBlank(tail)) return ok;
    const text = String(replyText);
    const labels = Array.from(text.matchAll(RX_REFLEX_LABEL_G));
    if (labels.length === 0) return ok;
    const ix = labels[labels.length - 1].index;
    const m = RX_READ_SKILL_ID.exec(text.substring(ix));
    if (!m) return ok;
    const id = m[1];
    // The quote of THIS skill read line, not of a later file-read line in the same paragraph.
    const qm = new RegExp('wkappbot\\s+skill\\s+read\\s+' + escapeRx(id) + "\\s+--keep\\s+(['\"])(.*?)\\1", 'i').exec(text.substring(ix));
    const quote = qm ? qm[2] : '';
    const lines = String(tail).split('\n');
    let start = 0;
    for (let i = lines.length - 1; i >= 0; i--) {
      const ln = lines[i];
      if (RX_USER_TYPE.test(ln) && !/tool_use_id/i.test(ln) && !RX_NOT_A_TURN_START.test(ln) && !RX_IS_META.test(ln)) { start = i; break; }
    }
    for (const added of engraveAddedTexts(lines, start, id, ['add-step', 'replace'])) {
      if (sharesRun(quote, added, 4)) return ok;
    }
    const sidecars = [
      path.join(lib.repoRoot, '.tmp', 'wk-reflex-heal-sidecar.txt'),
      path.join(os.tmpdir(), 'wk-reflex-heal-sidecar.txt'),
    ];
    for (const sf of sidecars) {
      try {
        if (fs.existsSync(sf) && new RegExp(escapeRx(id), 'i').test(fs.readFileSync(sf, 'utf8'))) return ok;
      } catch (_) {}
    }
    return { pass: false, reason: '[reflex-engrave-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nYour Reflex-reinforce paragraph names a mistake, but this turn did not heal the skill it cites (' + id + ') with the quoted road. HEAL IT in one call, then send the same reply again (its quotes stay valid): wkappbot skill edit ' + id + " --find '<the sentence that let the mistake through>' --replace '<that sentence plus the road that works>'. The edit counts only when its --replace or --add-step text names the same road as the --keep quote; --move-to or --delete-step alone do not count. OWNER RULE 2026-12-02: the Reflex-reinforce paragraph quotes the reflex you strengthened THIS turn, so its --keep quote must share a 4-word run with the text this turn's heal wrote into that skill. -> wkappbot skill read skill-readability-optimization-and-healing" };
  } catch (e) {
    return ok;
  }
}

// Test-WkStopStrayFiller (Test-WkStopStrayFiller.ps1). words defaults to ['court'].
function stopStrayFiller(replyText, words, lib) {
  wkLap('stopStrayFiller');
  try {
    const w = (words === undefined) ? DEFAULT_STRAY_WORDS : words;
    if (isBlank(replyText) || !w || w.length === 0) return { pass: true, reason: '' };
    const alt = w.map(escapeRx).join('|');
    const bare = new RegExp('^[\\s\\p{P}]*(' + alt + ')[\\s\\p{P}]*$', 'iu');
    const ends = '[.!?\\u3002\\u2026]';
    const hangul = '[\\uAC00-\\uD7A3]';
    const glued = new RegExp('(?:' + ends + '|' + hangul + ')\\s*(' + alt + ')[\\s\\p{P}]*$', 'iu');
    let inFence = false;
    let n = 0;
    for (const raw of String(replyText).split(/\r?\n/)) {
      n++;
      const line = raw.trim();
      if (line.startsWith('```')) { inFence = !inFence; continue; }
      if (inFence || line === '' || /^wkappbot\s/i.test(line)) continue;
      let m = bare.exec(line);
      if (!m) m = glued.exec(line);
      if (m) {
        return { pass: false, reason: '[stray-filler-gate] line ' + n + ' carries the stray filler token "' + m[1] + '" (owner 2026-11-03: a bare filler word is noise, not an answer). Delete that token and send the reply again. -> wkappbot skill read harness-stop-guard' };
      }
    }
    return { pass: true, reason: '' };
  } catch (e) {
    return { pass: true, reason: '' };
  }
}

// Test-WkStopSectorMode (Test-WkStopSectorMode.ps1). Returns a boolean; any error means main session (false).
function stopSectorMode(transcriptPath, payload, lib) {
  wkLap('stopSectorMode');
  try {
    if (payload) {
      if (hasOwn(payload, 'agent_id') && !isBlank(payload.agent_id)) return true;
      if (hasOwn(payload, 'agent_transcript_path') && !isBlank(payload.agent_transcript_path)) return true;
    }
    if (isBlank(transcriptPath)) return false;
    const tp = String(transcriptPath);
    if (RX_SUBAGENT_PATH.test(tp)) return true;
    let st;
    try { st = fs.statSync(tp); } catch (_) { return false; }
    if (!st.isFile()) return false;
    const head = readFirstLines(tp, 3);
    return RX_SIDECHAIN.test(head.join('\n'));
  } catch (e) {
    return false;
  }
}

// Test-WkStopSectorReportOk (Test-WkStopSectorMode.ps1). readSet = { ids, paths }.
function stopSectorReportOk(text, readSet, lib) {
  wkLap('stopSectorReportOk');
  try {
    if (isBlank(text)) {
      return { pass: false, reason: "[sector-report-gate] Your report is empty. Add one evidence line and end with a Reflex-reinforce: paragraph.\nExample: wkappbot skill read harness-stop-guard --keep 'a sentence copied from that skill'" };
    }
    const t = String(text);
    const idSet = (readSet && readSet.ids) ? ciSet(readSet.ids) : null;
    let evidence = 0;
    const evRx = new RegExp(RX_SECTOR_EVIDENCE_G.source, 'g');
    let m;
    while ((m = evRx.exec(t)) !== null) {
      const kind = m[1];
      const item = m[2];
      if (kind === 'skill') {
        if (idSet && idSet.has(item.toLowerCase())) evidence++;
      } else {
        if (readSet && lib.resolveReadFullPath(item, readSet)) evidence++;
      }
    }
    const blocks = t.trim().split(/\r?\n\s*\r?\n/).filter((b) => b.trim() !== '');
    const last = blocks.length > 0 ? String(blocks[blocks.length - 1]) : '';
    const healing = RX_SECTOR_HEALING.test(last.trim());
    if (evidence >= 1 && healing) return { pass: true, reason: 'sector report: evidence line and Reflex-reinforce paragraph present' };
    const missing = [];
    if (evidence < 1) missing.push("an evidence line for an item you read, e.g. wkappbot skill read harness-stop-guard --keep 'a sentence copied from that skill'");
    if (!healing) missing.push('a final paragraph that starts with Reflex-reinforce:');
    return { pass: false, reason: '[sector-report-gate] Sector report is missing: ' + missing.join(' and ') + '.\nFIX: add the missing part(s) above, then stop again.' };
  } catch (e) {
    return { pass: true, reason: 'fail-open: ' + (e && e.message) };
  }
}

// Get-WkStopLoopNudge (Get-WkStopLoopNudge.ps1). lintPath = the wk-stop-lint.ps1 path the ps1 builds from $PSScriptRoot.
function loopNudge(count, minutes, reason, lintPath, opts) {
  wkLap('loopNudge');
  if (count < 3) return reason;
  // TIERED (owner 2026-12-03): counts 1 and 2 show the whole refusal; counts 3 and 4 show ONE line under 200 chars, never the wall of text again.
  if (opts && opts.tiered) {
    const one = '[stop-loop-breaker] The same refusal came back ' + count + ' times in ' + roundHalfEven(minutes) + ' min: fix its cause once (lint the draft, take a NEW quote from a different step), do not resend a reworded report.';
    return one.length < 200 ? one : one.slice(0, 199);
  }
  const nl = '\n';
  const body = reason === null || reason === undefined ? '' : String(reason);
  const head = '[stop-loop-breaker] This is citation refusal ' + count + ' in ' + roundHalfEven(minutes) + ' minutes. Resending a reworded report is the loop. Stop and do this once: (1) write the draft to .tmp/draft.md and run pwsh -NoProfile -File ' + lintPath + ' -DraftFile .tmp/draft.md -SessionId YOUR_SESSION_UUID (the printed path is this machine\'s, so it works on Windows, Linux and macOS and from every repo), it lists every paragraph failure at once; (2) per paragraph pick the quote sentence FIRST from the skill you used this turn and write that sentence itself in quotation marks inside a paragraph that stays in the owner\'s language (Korean haeyo-che for the owner; never switch the whole report to English); (3) one different core skill per paragraph and no other skill id in prose; (4) after a refusal take a NEW quote from a different step because the refused one is burned. -> wkappbot skill read sonnet-reflection --keep THE SONNET REPERTOIRE THAT RUINED THE REFLEX BODY' + nl + nl;
  return head + body;
}

module.exports = {
  stopSkillDistinct,
  reflexTwoLines,
  lastParagraphHealing,
  hasOrdinaryParagraph,
  quoteNotRecitedElsewhere,
  reflexEngraved,
  engraveAddedTexts,
  sharesRun,
  stopStrayFiller,
  stopSectorMode,
  stopSectorReportOk,
  loopNudge,
};
