// reflex-pulse-mod.txt -- JS port of tools/wkharness-reflex-pulse.ps1 (Test-WkReflexPulseGate and every helper of that file it reaches).
// Ported functions (ps1 name -> JS name):
//   Test-WkReflexPulseGate                  -> reflexPulseGate            (exported entry point)
//   Test-WkMissionCompletionSelfLike        -> missionCompletionSelfLike
//   Find-WkLastCompletionAndAfterLines      -> findLastCompletionAndAfterLines
//   Test-WkPulseNonCompletionLine           -> pulseNonCompletionLine
//   Test-WkPulseOriginIsNonDelegationShell  -> pulseOriginIsNonDelegationShell
//   Test-WkPulseLauncherMessageShell        -> pulseLauncherMessageShell
//   Get-WkPulseFreshCommand                 -> pulseFreshCommand
//   Get-WkReflexSlots (tools/wkharness-skill-policy.ps1:583, called by the picker) -> reflexSlots
//   $wkWords scriptblock (inside the ps1)   -> wkWords
// PORT RULES: PowerShell -match, -like and -eq are case-insensitive, so the port uses /i where the ps1 uses -match.
//   [regex]::Match and [regex]::Matches are case-sensitive, so the port uses no /i there. .NET \s \S \b are Unicode-aware,
//   and P() rewrites them to the .NET character classes so JS matches the same characters. .NET '.' excludes only newline,
//   so the port writes [^\n] wherever the ps1 writes '.'.
// FILE I/O, every path the ps1 touches:
//   READ   the transcript: windowed tail reads, plus a whole-file read for the history scan and the origin fallback.
//   READ   D:\GitHub\WKAppBot\bin\wkappbot.hq\skills (skill JSON for the READY COMMAND picker). It is absent off Windows,
//          so the picker returns '' here, the same as the ps1 on this host.
//   WRITE  NONE. The ps1 writes $env:TEMP\reflex-pulse-gate\after-<guid>.jsonl and reads it back. This port passes the same
//          lines in memory, so nothing is written under any path, os.tmpdir() included (spec item 5 is met by writing nothing).
// SHELL-OUTS: NONE. The ps1 runs no wkappbot, wkhippo or python. Its Select-String is an in-process read, ported as an fs read.
// NOT PORTED, provably inert on every candidate that reaches it (see the report): the Test-WkLikeFormatPolicy veto inside the
//   READY COMMAND picker. A candidate reaches that veto only when its fragment sits in exactly one step and that step has
//   4 slots, so the policy resolves to a compliant step and returns Block=false. The call is therefore omitted. The
//   'predicate not loaded' branch is omitted too, because reflexSlots is always present in this module.
// ASCII only. Zero npm dependencies. Node 22.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const path = require('path');

const SKILL_ROOT = 'D:\\GitHub\\WKAppBot\\bin\\wkappbot.hq\\skills';
// .NET \s (Unicode whitespace class), \S (its complement) and \b (boundary on the .NET \w class).
const WS_CLASS = '[\\f\\n\\r\\t\\v\\x85\\p{Z}]';
const NWS_CLASS = '[^\\f\\n\\r\\t\\v\\x85\\p{Z}]';
const WORD_CLASS = '[\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}]';
const WORD_B = '(?:(?<=' + WORD_CLASS + ')(?!' + WORD_CLASS + ')|(?<!' + WORD_CLASS + ')(?=' + WORD_CLASS + '))';

const WK_STOP = ['the', 'and', 'for', 'that', 'this', 'with', 'was', 'are', 'not', 'but', 'from', 'you', 'your', 'its', 'has', 'had', 'have', 'been', 'will', 'would', 'could', 'when', 'what', 'which', 'their', 'them', 'then', 'than', 'into', 'any', 'all', 'one', 'out', 'who', 'how', 'why', 'can', 'may', 'too', 'also', 'each', 'such', 'only', 'over', 'more', 'most', 'never', 'always', 'before', 'after', 'because', 'while', 'where', 'there', 'these', 'those', 'does', 'did', 'just', 'still', 'about'];
const WHEN_CUES = ['when', 'whenever', 'if', 'the moment', 'about to', 'before you'];
const HOW_CUES = ['do', 'run', 'use', 'switch to', 'stop', 'never', 'always', 'instead', 'convert', 'check'];
const CAND_RE = /(?<![A-Za-z0-9'-])[A-Za-z][A-Za-z0-9]*(?:-[A-Za-z0-9]+)*[,.:]?(?: [A-Za-z0-9]+(?:-[A-Za-z0-9]+)*[,.:]?){7}(?![A-Za-z0-9-])/g;

function strOf(s) {
  wkLap('strOf');
  return s === null || s === undefined ? '' : String(s);
}

function escRe(s) {
  wkLap('escRe');
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// Builds a Unicode-mode RegExp from a PowerShell-style source: \s \S \b become .NET-equivalent classes.
function P(src, flags) {
  wkLap('P');
  const body = src.replace(/\\s/g, WS_CLASS).replace(/\\S/g, NWS_CLASS).replace(/\\b/g, WORD_B);
  return new RegExp(body, (flags || '') + 'u');
}

const RX = {
  stateTag: P('^\\s*(TODO|WIP|EXPECT|RESULT|DECISION|VERIFIED|INCIDENT|DEPRECATED|BUG|NAVIGATION):'),
  whenHeader: P('\\b(WHEN|TRIGGER)\\s*:', 'i'),
  howHeader: P('\\b(HOW|ACTION|DO INSTEAD|DO)\\s*:', 'i'),
  whyHeader: P('\\b(WHY|BECAUSE)\\s*:', 'i'),
  becauseWord: P('\\bbecause\\b', 'i'),
  trimEdges: P('^\\s+|\\s+$', 'g'),
  taskNotif: P('task-notification', 'i'),
  completedStatus: P('<status>\\s*(?:completed|finished)\\b', 'i'),
  queueOp: P('"type"\\s*:\\s*"queue-operation"', 'i'),
  opRemove: P('"operation"\\s*:\\s*"remove"', 'i'),
  progress: P('"type"\\s*:\\s*"progress"', 'i'),
  hookAttach: P('"attachment"\\s*:\\s*\\{\\s*"type"\\s*:\\s*"hook_', 'i'),
  waiting: P('waiting on (?:its|their) own background work', 'i'),
  toolUseId: P('<tool-use-id>\\s*(toolu_[A-Za-z0-9]+)\\s*</tool-use-id>', 'i'),
  toolUse: P('"type"\\s*:\\s*"tool_use"', 'i'),
  nameShell: P('"name"\\s*:\\s*"(?:Bash|PowerShell)"', 'i'),
  deleg: P('\\b(?:Agent\\.cmd|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|codex\\s+exec)\\b|\\bwkroot(?:\\.cmd)?\\s+(?!roots\\b|list\\b|status\\b|help\\b|tell\\b|send\\b|-)\\S', 'i'),
  launcherCmd: P('"command"\\s*:\\s*"((?:\\\\[^\\n]|[^"\\\\])*)"'),
  launcherCheck: P('^\\s*wkroot(?:\\.cmd)?\\s+(?:send|roots|tell)\\b', 'i'),
  histSkill: P('skill\\s+edit\\s+[A-Za-z0-9_.-]*reflection[A-Za-z0-9_.-]*\\s', 'i'),
  whyCap: P('--why\\s+\\\\?["\']([^\\n]*?)\\\\?["\']'),
  likeCap: P('--like\\s+\\\\?["\']([^\\n]*?)\\\\?["\']'),
  likeRe: P('wkappbot(?:-core(?:\\.exe)?)?\\s+skill\\s+edit\\s+([A-Za-z0-9_.-]+)\\b[^\\r\\n]*--like\\b', 'gi'),
  noStep: P('--like [^\\r\\n]{0,300}?: no step matched this text -- check spelling or use a step number instead', 'i'),
  isErr: /"is_error"\s*:\s*true/i,
  resultId: /"tool_use_id"\s*:\s*"(toolu_[A-Za-z0-9_]+)"/,
  likeId: /"id"\s*:\s*"(toolu_[A-Za-z0-9_]+)"/,
  likeWhy: /wk-likewhy/i,
  reflection: /reflection/i,
};

const WHEN_CUE_RE = WHEN_CUES.map(function (c) { return P('^' + escRe(c) + '\\b', 'i'); });
const HOW_CUE_RE = HOW_CUES.map(function (c) { return P('^' + escRe(c) + '\\b', 'i'); });

// Module-level scratch for one reflexPulseGate call: the parsed transcript lines, read at most once.
let CTX = null;

function netTrim(s) {
  wkLap('netTrim');
  return strOf(s).replace(RX.trimEdges, '');
}

function wkWords(s) {
  wkLap('wkWords');
  const toks = strOf(s).toLowerCase().match(/[a-z0-9]{3,}/g) || [];
  const out = [];
  for (const t of toks) {
    if (WK_STOP.indexOf(t) < 0 && out.indexOf(t) < 0) out.push(t);
  }
  return out;
}

function clauseCueHit(clauses, cueRes) {
  wkLap('clauseCueHit');
  for (const clause of clauses) {
    const trimmed = netTrim(clause);
    if (trimmed === '') continue;
    for (const re of cueRes) {
      if (re.test(trimmed)) return true;
    }
  }
  return false;
}

// Get-WkReflexSlots (tools/wkharness-skill-policy.ps1:583). Fail-closed: any exception gives all-false.
function reflexSlots(text) {
  wkLap('reflexSlots');
  const result = { hasState: false, stateTag: '', hasWhen: false, hasHow: false, hasWhy: false, slotCount: 0 };
  try {
    if (text === null || text === undefined || String(text) === '') return result;
    const t = String(text);
    const sm = RX.stateTag.exec(t);
    if (sm) { result.hasState = true; result.stateTag = sm[1]; }
    const clauses = t.split(/[.,;:!?\r\n]+/);
    result.hasWhen = RX.whenHeader.test(t) || clauseCueHit(clauses, WHEN_CUE_RE);
    result.hasHow = RX.howHeader.test(t) || clauseCueHit(clauses, HOW_CUE_RE);
    result.hasWhy = RX.whyHeader.test(t) || RX.becauseWord.test(t);
    let count = 0;
    if (result.hasState) count++;
    if (result.hasWhen) count++;
    if (result.hasHow) count++;
    if (result.hasWhy) count++;
    result.slotCount = count;
    return result;
  } catch (_) {
    return { hasState: false, stateTag: '', hasWhen: false, hasHow: false, hasWhy: false, slotCount: 0 };
  }
}

function sampleWithoutReplacement(arr, k) {
  wkLap('sampleWithoutReplacement');
  const a = arr.slice();
  for (let i = 0; i < k; i++) {
    const j = i + Math.floor(Math.random() * (a.length - i));
    const tmp = a[i]; a[i] = a[j]; a[j] = tmp;
  }
  return a.slice(0, k);
}

function findSkillJsonFile(root, fileName) {
  wkLap('findSkillJsonFile');
  try {
    if (!fs.existsSync(root)) return null;
    const want = fileName.toLowerCase();
    const stack = [root];
    while (stack.length > 0) {
      const dir = stack.pop();
      for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, ent.name);
        if (ent.isDirectory()) stack.push(full);
        else if (ent.name.toLowerCase() === want) return full;
      }
    }
  } catch (_) {}
  return null;
}

// Get-WkPulseFreshCommand. Returns a READY COMMAND string, a NO READY COMMAND message, or ''.
function pulseFreshCommand(actingModel, avoidLike, words, id, stepsOverride) {
  wkLap('pulseFreshCommand');
  const compliantNos = [];
  try {
    const am = strOf(actingModel);
    let skillId = strOf(id);
    if (!skillId) skillId = /opus/i.test(am) ? 'opus-self-reflection' : (/sonnet/i.test(am) ? 'sonnet-reflection' : 'haiku-reflection');
    let steps;
    if (stepsOverride !== undefined && stepsOverride !== null) {
      steps = stepsOverride;
    } else {
      const hit = require('../common/skill-roots').resolveSkillFile(skillId, { cwdRepo: process.cwd() }); const f = hit ? hit.file : findSkillJsonFile(SKILL_ROOT, skillId + '.skill.json');
      if (!f) return '';
      const parsed = JSON.parse(fs.readFileSync(f, 'utf8'));
      const st = parsed.steps;
      steps = Array.isArray(st) ? st : [st === undefined ? null : st];
    }
    const pool = [];
    let stepNo = 0;
    for (const s of steps) {
      stepNo++;
      if (stepNo <= 3) continue;
      if (reflexSlots(strOf(s)).slotCount < 4) continue;
      compliantNos.push(stepNo);
      const t = strOf(s).split('//why:')[0];
      for (const m of t.matchAll(CAND_RE)) pool.push(m[0]);
    }
    let cands = [];
    if (pool.length > 0) cands = sampleWithoutReplacement(pool, Math.min(60, pool.length));
    for (const cand of cands) {
      const cw = words(cand);
      if (cw.length < 4) continue;
      const cl = cand.toLowerCase();
      let hits = 0;
      for (const s of steps) { if (strOf(s).toLowerCase().includes(cl)) hits++; }
      if (hits !== 1) continue;
      let clash = false;
      for (const av of avoidLike) {
        if (av && av.length > 0 && (cw.filter(function (w) { return av.indexOf(w) >= 0; }).length * 2) >= cw.length) { clash = true; break; }
      }
      if (!clash) return 'wkappbot skill edit ' + skillId + ' --like "' + cand + '" --why "<six or more NEW words about what you just did>"';
    }
    if (compliantNos.length === 0) return 'NO READY COMMAND: ' + skillId + ' has no 4-slot step yet, so the likeformat gate is not armed and any step may be liked; read it with wkappbot skill read ' + skillId + ' and pick one.';
    return 'NO READY COMMAND: no fresh fragment from the 4-slot steps of ' + skillId + '; quote one of these compliant step numbers instead: ' + Array.from(new Set(compliantNos)).join(', ') + '.';
  } catch (_) {}
  return '';
}

// Test-WkPulseNonCompletionLine
function pulseNonCompletionLine(line) {
  wkLap('pulseNonCompletionLine');
  if (!line) return true;
  if (RX.queueOp.test(line) && RX.opRemove.test(line)) return true;
  if (RX.progress.test(line)) return true;
  if (RX.hookAttach.test(line)) return true;
  if (RX.waiting.test(line)) return true;
  return false;
}

// Test-WkPulseLauncherMessageShell
function pulseLauncherMessageShell(line) {
  wkLap('pulseLauncherMessageShell');
  try {
    const m = RX.launcherCmd.exec(strOf(line));
    if (!m) return false;
    return RX.launcherCheck.test(m[1]);
  } catch (_) {
    return false;
  }
}

// readAllLines semantics of [System.IO.File]::ReadAllLines: BOM stripped, CR, LF and CRLF terminate, no trailing empty line.
function readAllLinesNet(p) {
  wkLap('readAllLinesNet');
  if (CTX && CTX.lines && CTX.lines.path === p) return CTX.lines.arr;
  let text = fs.readFileSync(p, 'utf8');
  if (text.charCodeAt(0) === 0xFEFF) text = text.slice(1);
  const arr = text.split(/\r\n|\n|\r/);
  if (arr.length > 0 && arr[arr.length - 1] === '') arr.pop();
  if (CTX) CTX.lines = { path: p, arr: arr };
  return arr;
}

// Select-String -LiteralPath $p -SimpleMatch -Pattern $tid | Where-Object { type tool_use } | Select-Object -First 1
function firstToolUseLineContaining(p, tid) {
  wkLap('firstToolUseLineContaining');
  const needle = tid.toLowerCase();
  const all = readAllLinesNet(p);
  for (const l of all) {
    if (l && l.toLowerCase().indexOf(needle) >= 0 && RX.toolUse.test(l)) return l;
  }
  return null;
}

// Test-WkPulseOriginIsNonDelegationShell
function pulseOriginIsNonDelegationShell(lines, notificationIndex, notificationLine, transcriptPath) {
  wkLap('pulseOriginIsNonDelegationShell');
  try {
    const m = RX.toolUseId.exec(strOf(notificationLine));
    if (!m) return false;
    const tid = m[1];
    for (let j = notificationIndex - 1; j >= 0; j--) {
      const o = lines[j];
      if (!o || o.indexOf(tid) < 0 || !RX.toolUse.test(o)) continue;
      if (!RX.nameShell.test(o)) return false;
      return pulseLauncherMessageShell(o) || !RX.deleg.test(o);
    }
    if (transcriptPath && fs.existsSync(transcriptPath)) {
      const hit = firstToolUseLineContaining(transcriptPath, tid);
      if (hit !== null) {
        if (!RX.nameShell.test(hit)) return false;
        return pulseLauncherMessageShell(hit) || !RX.deleg.test(hit);
      }
    }
    return false;
  } catch (_) {
    return false;
  }
}

// Rows the ps1 never counts as commands (its Write/Edit/MultiEdit/Agent and prose-text skip).
function isSkippedRow(l) {
  wkLap('isSkippedRow');
  return l.indexOf('"name":"Write"') >= 0 || l.indexOf('"name":"Edit"') >= 0 || l.indexOf('"name":"MultiEdit"') >= 0 ||
    l.indexOf('"name":"Agent"') >= 0 || (l.indexOf('"type":"text"') >= 0 && l.indexOf('"type":"tool_use"') < 0);
}

// Find-WkLastCompletionAndAfterLines. Windowed reverse scan: 128 KB, then x4 up to 8192 KB.
// Windowing reproduces the ps1 exactly: \r is removed, a partial first line is dropped unless the window reaches the
// file start, and a trailing empty line is dropped. The ps1 one-line-window PowerShell range quirks are kept.
function findLastCompletionAndAfterLines(p, initialWindowKb, maxWindowKb) {
  wkLap('findLastCompletionAndAfterLines');
  const notFound = { found: false, afterLines: [] };
  const startKb = initialWindowKb || 128;
  const capKb = maxWindowKb || 8192;
  try {
    if (!fs.existsSync(p)) return notFound;
    const fd = fs.openSync(p, 'r');
    try {
      let windowKb = startKb;
      while (true) {
        const size = fs.fstatSync(fd).size;
        if (size === 0) return notFound;
        const readBytes = Math.min(windowKb * 1024, size);
        const reachedStart = readBytes >= size;
        const buf = Buffer.alloc(readBytes);
        let got = 0;
        while (got < readBytes) {
          const n = fs.readSync(fd, buf, got, readBytes - got, size - readBytes + got);
          if (n <= 0) break;
          got += n;
        }
        const text = buf.toString('utf8', 0, got);
        let lines = text.replace(/\r/g, '').split('\n');
        if (!reachedStart) {
          // PowerShell $lines[1..($lines.Count - 1)]: for a single line, the range 1..0 yields $null, then the line.
          lines = lines.length === 1 ? [null, lines[0]] : lines.slice(1);
        }
        if (lines.length > 0 && lines[lines.length - 1] === '') {
          // PowerShell $lines[0..($lines.Count - 2)]: for a single line, the range 0..-1 yields that line twice.
          lines = lines.length === 1 ? [lines[0], lines[0]] : lines.slice(0, lines.length - 1);
        }
        let foundIdx = -1;
        for (let i = lines.length - 1; i >= 0; i--) {
          const ln = lines[i];
          if (ln && RX.taskNotif.test(ln) && RX.completedStatus.test(ln)) {
            if (pulseNonCompletionLine(ln)) continue;
            if (pulseOriginIsNonDelegationShell(lines, i, ln, p)) continue;
            foundIdx = i;
            break;
          }
        }
        if (foundIdx >= 0) {
          let afterLines = [];
          if (foundIdx + 1 <= lines.length - 1) afterLines = lines.slice(foundIdx + 1);
          return { found: true, afterLines: afterLines };
        }
        if (reachedStart) return notFound;
        if (windowKb >= capKb) return notFound;
        windowKb = windowKb * 4;
      }
    } finally {
      fs.closeSync(fd);
    }
  } catch (_) {
    return notFound;
  }
}

// Test-WkMissionCompletionSelfLike. lines = the after-completion lines (the ps1 scratch file, held in memory).
// historyPath = the full transcript, scanned for likes and whys before the after-lines (historySkipTail lines are skipped).
// state carries the ps1 $script:WkPulseReject and $script:WkPulseSuggest values for this one call.
// A tool_result line that is a hook REFUSAL: the attempt it answers never ran. Ported from Test-WkPulseRefusedResult.
function pulseRefusedResult(line) {
  wkLap('pulseRefusedResult');
  if (RX.isErr.test(line)) return true;
  if (line.indexOf('PreToolUse') >= 0 && line.indexOf('hook error') >= 0) return true;
  return line.indexOf('[heart-v2] block') >= 0;
}

function missionCompletionSelfLike(lines, actingModel, historyPath, historySkipTail, state) {
  wkLap('missionCompletionSelfLike');
  try {
    let histWhy = [];
    let histLike = [];
    if (historyPath && fs.existsSync(historyPath)) {
      try {
        const allL = readAllLinesNet(historyPath);
        const nL = Math.max(0, allL.length - historySkipTail);
        // PAIR RESULTS WITH ATTEMPTS: the tool_use ids whose tool_result is a hook refusal (2026-11-06 noise fix).
        const refIds = new Set();
        for (let ri = 0; ri < nL; ri++) {
          const rl = allL[ri];
          if (rl.indexOf('"tool_result"') >= 0 && pulseRefusedResult(rl)) {
            const rid = RX.resultId.exec(rl);
            if (rid) refIds.add(rid[1]);
          }
        }
        for (let hi = 0; hi < nL; hi++) {
          const hl = allL[hi];
          if (hl.indexOf('"subtype":"compact_boundary"') >= 0) { histWhy = []; histLike = []; continue; }
          if (hl.indexOf('--like') < 0 || hl.indexOf('--why') < 0 || hl.indexOf('"tool_result"') >= 0) continue;
          if (isSkippedRow(hl)) continue;
          if (!RX.histSkill.test(hl)) continue;
          // a refused like never ran, so it is no earlier like of this session
          const hid = RX.likeId.exec(hl);
          if (hid && refIds.has(hid[1])) continue;
          const hw = RX.whyCap.exec(hl);
          const hq = RX.likeCap.exec(hl);
          if (hw) histWhy.push(wkWords(hw[1]));
          if (hq) histLike.push(wkWords(hq[1]));
        }
      } catch (_) {}
    }
    let paid = false;
    let lastLikeRefl = false;
    let prevWords = null;
    let prevLike = null;
    let undoWords = null;
    let undoLike = null;
    let undoPaid = false;
    let lastLikeId = '';
    state.reject = '';
    for (const line of lines) {
      if (!line) continue;
      const isResult = line.indexOf('"tool_result"') >= 0;
      if (isResult && lastLikeRefl && RX.noStep.test(line)) {
        paid = false;
        prevWords = undoWords;
        prevLike = undoLike;
        state.reject = 'your last --like matched no step, so no vote landed';
        continue;
      }
      if (RX.likeWhy.test(line) && RX.reflection.test(line)) paid = true;
      if (isResult) {
        // PAIR THE RESULT WITH ITS ATTEMPT (2026-11-06): a hook refusal of the last --like means that like never ran, so the
        // state before it stands and it pays nothing. Only the result carrying that like's own tool_use id can undo it.
        const rid = RX.resultId.exec(line);
        if (lastLikeId && rid && rid[1] === lastLikeId) {
          if (pulseRefusedResult(line)) {
            paid = undoPaid;
            prevWords = undoWords;
            prevLike = undoLike;
            state.reject = 'your last --like was refused by a hook, so it never ran and counts as no payment';
          }
          lastLikeId = '';
        }
        continue;
      }
      if (isSkippedRow(line)) continue;
      for (const m of line.matchAll(RX.likeRe)) {
        lastLikeRefl = RX.reflection.test(m[1]);
        if (!lastLikeRefl) continue;
        const lid = RX.likeId.exec(line);
        lastLikeId = lid ? lid[1] : '';
        const tail = line.slice(m.index);
        const wm = RX.whyCap.exec(tail);
        const lm = RX.likeCap.exec(tail);
        const why = wm ? wm[1] : '';
        const lk = lm ? lm[1] : '';
        const words = wkWords(why);
        const lwords = wkWords(lk);
        let real = true;
        state.reject = '';
        if (words.length < 6) { real = false; state.reject = 'your --why has fewer than 6 distinct words'; }
        if (real && prevWords) {
          const same = words.filter(function (w) { return prevWords.indexOf(w) >= 0; }).length;
          if (same * 2 >= words.length) { real = false; state.reject = 'your --why repeats at least half of the words of your previous --why'; }
        }
        if (real && prevLike && lwords.length > 0) {
          const lsame = lwords.filter(function (w) { return prevLike.indexOf(w) >= 0; }).length;
          if (lsame * 2 >= lwords.length) { real = false; state.reject = 'your --like quote repeats at least half of the words of your previous --like quote'; }
        }
        if (real) {
          for (const hw2 of histWhy) {
            if (hw2.length > 0 && (words.filter(function (w) { return hw2.indexOf(w) >= 0; }).length * 2) >= words.length) {
              real = false; state.reject = 'your --why repeats at least half of the words of an EARLIER --why in this session'; break;
            }
          }
        }
        if (real && lwords.length > 0) {
          for (const hq2 of histLike) {
            if (hq2.length > 0 && (lwords.filter(function (w) { return hq2.indexOf(w) >= 0; }).length * 2) >= lwords.length) {
              real = false; state.reject = 'your --like quote repeats at least half of the words of an EARLIER --like quote in this session'; break;
            }
          }
        }
        undoWords = prevWords;
        undoLike = prevLike;
        undoPaid = paid;
        if (words.length > 0) prevWords = words;
        if (lwords.length > 0) prevLike = lwords;
        paid = real;
      }
    }
    state.suggest = '';
    if (!paid) {
      const avoid = histLike.concat([prevLike]);
      state.suggest = pulseFreshCommand(actingModel, avoid, wkWords, '', null);
    }
    return paid;
  } catch (_) {
    return false;
  }
}

function startsWithCI(s, prefix) {
  wkLap('startsWithCI');
  return strOf(s).toLowerCase().indexOf(prefix) === 0;
}

// Test-WkReflexPulseGate. Returns { block, reason }. Fail open on every error.
function reflexPulseGate(transcriptPath, actingModel) {
  wkLap('reflexPulseGate');
  CTX = { lines: null };
  const state = { reject: '', suggest: '' };
  try {
    if (!transcriptPath || !actingModel) return { block: false, reason: 'fail-open: missing TranscriptPath/ActingModel' };
    if (!fs.existsSync(transcriptPath)) return { block: false, reason: 'fail-open: transcript not found' };
    const split = findLastCompletionAndAfterLines(transcriptPath, 128, 8192);
    if (!split.found) return { block: false, reason: 'no prior delegation completion this session' };
    const after = split.afterLines;
    if (after.length === 0) {
      let fresh = '';
      try { fresh = pulseFreshCommand(actingModel, [], wkWords, '', null); } catch (_) {}
      let rj = '';
      if (startsWithCI(fresh, 'wkappbot skill edit ')) rj = 'READY COMMAND (a fresh verbatim fragment from a 4-slot step, run it as is after replacing the why placeholder with your own new words): ' + fresh + ' -- ';
      else if (fresh) rj = fresh + ' -- ';
      return { block: true, reason: rj + 'pulse owed: prior delegation completed, no lines recorded since (no self-like paid) -- PAY WITH: wkappbot skill edit <model>-reflection --like "<verbatim fragment of a step BELOW step 1>" --why "<one-line English takeaway>" (a like that prints already at the top still pays; only a like that matched no step pays nothing)' };
    }
    const paid = missionCompletionSelfLike(after, actingModel, transcriptPath, after.length, state);
    if (paid) return { block: false, reason: 'pulse paid: self-like recorded after last completion' };
    let rj = '';
    if (state.reject) rj = 'NOISE BLOCKED (anti-knowledge, owner 2026-10-02): ' + state.reject + '. HOW TO PAY: run wkappbot skill read <your-model-reflection> (sonnet-reflection, haiku-reflection, opus-self-reflection), pick a step you have NOT quoted before, copy 5 or more words from it as --like, and write a --why of 6 or more distinct words describing the concrete thing you just did or learned this turn (a file, a number, a refusal) in new words. ';
    if (startsWithCI(state.suggest, 'wkappbot skill edit ')) rj = rj + 'READY COMMAND (a fresh verbatim fragment from a 4-slot step, run it as is after replacing the why placeholder with your own new words): ' + state.suggest + ' -- ';
    else if (state.suggest) rj = rj + state.suggest + ' -- ';
    return { block: true, reason: rj + 'pulse owed: prior delegation completed, no self-like recorded since -- PAY WITH: wkappbot skill edit <model>-reflection --like "<verbatim step fragment>" --why "<one-line English takeaway>". Replace <model> with your current model name (sonnet, opus, haiku, etc). This form pays the pulse immediately. The why flag stores your takeaway as a comment on the affected step. Any step may be liked: a like that prints already at the top still pays; only a like that matched no step pays nothing.' };
  } catch (_) {
    return { block: false, reason: '' };
  } finally {
    CTX = null;
  }
}

module.exports = {
  reflexPulseGate: reflexPulseGate,
  missionCompletionSelfLike: missionCompletionSelfLike,
  findLastCompletionAndAfterLines: findLastCompletionAndAfterLines,
  pulseNonCompletionLine: pulseNonCompletionLine,
  pulseOriginIsNonDelegationShell: pulseOriginIsNonDelegationShell,
  pulseLauncherMessageShell: pulseLauncherMessageShell,
  pulseFreshCommand: pulseFreshCommand,
  reflexSlots: reflexSlots,
  wkWords: wkWords,
};
