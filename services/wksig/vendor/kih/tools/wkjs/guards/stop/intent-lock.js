// intent-lock-mod.txt -- node port of the intent lock as the Stop arm calls it (Get-WkIntentLockReason).
// Ported from tools/wkharness-claude-stop/Test-WkOwnerKeywordSearch.ps1, Get-WkIntentLockV2.ps1,
// Get-WkReflexLockState.ps1, tools/Get-WkSkillStoreRoots.ps1 and tools/wkharness-common-skillroots/Get-WkSiblingSkillRoots.ps1.
// NOT ported (warn-only, they never change the returned string): Test-WkIntentPlanStated.ps1 and Get-WkAssistantTextSince.ps1
// (they only feed a [harness:warn] stderr line), so the plan-sentence branch is omitted.
// Reader: the python reflex reader is NOT ported; it is run with the same command line as Get-WkReflexLockState.ps1
// (python reflex <transcript|sid8> --rows --since 48h, env PYTHONUTF8=1, PYTHONIOENCODING=utf-8) with a 900 ms timeout.
// Pure ASCII: every Hangul code point is written as a \u escape. Zero npm dependencies. CommonJS.
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');
const { performance } = require('perf_hooks');
const topic = require('../pre/intent-lock/topic-split');
const bodyCover = require('../pre/intent-lock/body-cover'); // owner 2026-11-13: same-order body phrase covers a chain

const KO = /[가-힣]/;
const NEED = 0.77;
const SECTOR_STOP = ['the', 'a', 'an', 'and', 'or', 'its', 'it', 'of', 'to', 'in', 'on', 'for', 'with', 'how', 'you', 'your', 'is', 'are', 'be', 'this', 'that', 'by', 'as', 'at'];
// Same as .NET [\p{P}\p{S}] on UTF-16 units: the lookahead keeps astral code points (surrogates) out, as .NET does.
const PUNCT_RE = /(?![\uD800-\uDFFF])[\p{P}\p{S}]/gu;
const PARTICLE_RE = /^([가-힣]{2,}?)(으로|에서|은|는|이|가|을|를|에|의|도|로|와|과)$/;
const FILL_HOW = 'replace EVERY <...> placeholder yourself: the corrected chain (typos and particles fixed), the intent-strengthening chain (a DIFFERENT phrase with the same meaning, never the same words plus a suffix) and the english chain (lowercase, dashes); a pasted placeholder or filler is refused. A typo-free word keeps its own spelling in the corrected slot, e.g. selftest=selftest=self-check=self-test';
// (2026-11-16 seat 1116: a compaction summary may open with one self-closing preamble tag)
const RELAY_RX = /^(?:<[a-z][a-z-]{0,60}\/>[^<]{0,400}?)?(#\s*AGENTS\.md instructions|<environment_context|<hook_prompt|<user_instructions|<permissions instructions|\[sector\]|\[stop-event\]|\[inbox\]|\[compact\]|\[telemetry-report\]|<task-notification|<cross-session-message|<other-session|\[SYSTEM NOTIFICATION|\[MESSAGE FROM NON-USER SOURCE|\[Request interrupted by user|Another Claude session sent a message|<system-reminder|<command-name>|<command-message>|<command-args>|<local-command-|Stop hook feedback|Stop hook blocking error|This session is being continued from a previous conversation|This session's worker process was restarted|<?agent-message\b|\[Subagent hand-back\]|INHERIT\b)|^[\s\S]{0,400}?(Another Claude session sent a message|<agent-message\b|\[Subagent hand-back\]|<cross-session-message|<task-notification)/i;
const UUID_RX = /[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/;

// Module-level state, the port of the $script:WkV2PlainOk flag (set per call by intentLockV2Reason).
let wkV2PlainOk = false;
let lastSpawnMsValue = 0;

function lastSpawnMs() {
  wkLap('lastSpawnMs');
  return lastSpawnMsValue;
}

// PowerShell [int][Math]::Round uses banker's rounding (MidpointRounding.ToEven); Math.round does not.
function roundHalfEven(x) {
  wkLap('roundHalfEven');
  const f = Math.floor(x);
  const d = x - f;
  if (d > 0.5) return f + 1;
  if (d < 0.5) return f;
  return (f % 2 === 0) ? f : f + 1;
}

function uniqueList(list) {
  wkLap('uniqueList');
  const out = [];
  for (const v of list) { if (!out.includes(v)) out.push(v); }
  return out;
}

function nonEmpty(list) {
  wkLap('nonEmpty');
  return list.filter((x) => x !== '');
}

function getIntentToolClass(toolName) {
  wkLap('getIntentToolClass');
  const t = String(toolName);
  if (/^(?:Bash|PowerShell|shell|shell_command|local_shell|exec_command|run_command|run_shell_command|run_terminal_command)$/i.test(t)) return 'Bash';
  if (/^(?:Edit|Write|MultiEdit|NotebookEdit|Update|apply_patch|edit_file|write_file|write_to_file|replace_file_content|multi_replace_file_content|create_file)$/i.test(t)) return 'Edit';
  if (/^(?:Agent|Task|spawn_agent|invoke_subagent)$/i.test(t)) return 'Agent';
  return '';
}

function getV2RawPieces(text) {
  wkLap('getV2RawPieces');
  const t = String(text).replace(/<pasted_content\b[^>]*>[\s\S]*?<\/pasted_content\b[^>]*>/g, ' ');
  const out = [];
  for (const raw of t.split(/\s+/)) {
    if (raw === '' || /[\/\\]/.test(raw) || /^-/.test(raw) || /^[a-z]+:\/\//i.test(raw)) continue;
    if (/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}/i.test(raw)) continue;
    for (const pc of raw.split(/[-_=]+/)) {
      const v = pc.replace(PUNCT_RE, '').toLowerCase();
      if (v !== '') out.push(v);
    }
  }
  return out;
}

function getV2OwnerWords(text) {
  wkLap('getV2OwnerWords');
  const out = [];
  for (const v of getV2RawPieces(text)) {
    if (v.length >= 2 && (KO.test(v) || /[a-z]/.test(v)) && !testV2JamoOnly(v) && !out.includes(v)) out.push(v);
  }
  return out;
}

function getV2Dist(a, b) {
  wkLap('getV2Dist');
  const n = a.length;
  const m = b.length;
  if (n === 0) return m;
  if (m === 0) return n;
  let prev = new Array(m + 1);
  let cur = new Array(m + 1);
  for (let j = 0; j <= m; j++) prev[j] = j;
  for (let i = 1; i <= n; i++) {
    cur[0] = i;
    for (let j = 1; j <= m; j++) {
      const c = (a[i - 1] === b[j - 1]) ? 0 : 1;
      cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + c);
    }
    const t = prev; prev = cur; cur = t;
  }
  return prev[m];
}

function testV2Near(piece, word) {
  wkLap('testV2Near');
  const p = String(piece).toLowerCase();
  const w = String(word).toLowerCase();
  // Korean spacing key (the pre twin's rule): spacing and hyphens never change a match, and an exact short piece matches.
  const kp = p.replace(/[\s\-_]+/g, ''); const kw = w.replace(/[\s\-_]+/g, '');
  if (kp.length > 0 && kp === kw) return true;
  if (p.length < 2 || w.length < 2) return false;
  if (p === w || p.includes(w) || w.includes(p)) return true;
  return (p.length >= 3) && (getV2Dist(p, w) <= 1);
}

function testV2OneSyllable(word) {
  wkLap('testV2OneSyllable');
  const w = String(word);
  return (w.length === 1) && KO.test(w);
}

function getV2Tokens(query) {
  wkLap('getV2Tokens');
  const out = [];
  let skip = 0;
  for (const t of String(query).split(/\s+/)) {
    if (t === '') continue;
    if (skip > 0) { skip--; continue; }
    if (/^--(budget|keep|timeout)$/i.test(t)) { skip = 1; continue; }
    if (/^--/.test(t)) continue;
    const v = t.replace(/^['"]+|['"]+$/g, '');
    if (v !== '') out.push(v);
  }
  return out;
}

function getV2OwnerSeqs(ownerTexts) {
  wkLap('getV2OwnerSeqs');
  return ownerTexts.map((tx) => getV2RawPieces(tx));
}

function getV2Corrected(left) {
  wkLap('getV2Corrected');
  const parts = nonEmpty(String(left).split('-')).map((p) => {
    let q = String(p);
    if (KO.test(q) && !q.endsWith(String.fromCharCode(0xB300, 0xB85C))) q = q.replace(PARTICLE_RE, '$1');
    return q;
  });
  return parts.join('-');
}

function getV2Ph(kind) {
  wkLap('getV2Ph');
  const sa = '사슬';
  if (kind === 'c') return '<교정-문장-' + sa + '>';
  if (kind === 's') return '<의도-강화-' + sa + '>';
  return '<영어-키워드-' + sa + '>';
}

function testV2FillerSlot(slot, others) {
  wkLap('testV2FillerSlot');
  const s = String(slot).toLowerCase();
  if (!s.endsWith(String.fromCharCode(0xB73B))) return false;
  const stem = s.slice(0, s.length - 1);
  for (const o of others) {
    const o1 = String(o).toLowerCase();
    if (o1 === stem || getV2Corrected(o1) === stem) return true;
  }
  return false;
}

// A strengthened slot that repeats the corrected slot, or repeats it plus a hyphen suffix, is pasted filler (owner order 2026-11-20).
// harden (owner order 2026-11-21): the strengthened slot also echoes the corrected slot when it STARTS WITH it with any suffix,
// or when every hyphen piece of it is a piece of the corrected slot.
function testV2EchoSlot(slot, corrected) {
  wkLap('testV2EchoSlot');
  const s = String(slot).toLowerCase();
  const c = String(corrected).toLowerCase();
  if (c === '') return false;
  if (s === c || s.startsWith(c)) return true;
  const cp = nonEmpty(c.split('-'));
  const sp = nonEmpty(s.split('-'));
  return sp.length > 0 && sp.every((p) => cp.includes(p));
}

// harden (owner order 2026-11-21): the last slot is an ASCII chain of two or more English keywords.
// Returns the refusal text to append to the token, or '' when the last slot is accepted.
function testV2LastSlotRefusal(slots) {
  wkLap('testV2LastSlotRefusal');
  const last = String(slots[slots.length - 1]);
  if (/[^\u0000-\u007F]/.test(last)) return ' (the last slot is an English keyword chain: ASCII words only, no Korean)';
  const exempt = /^wk/i.test(String(slots[0])) || /[0-9]/.test(String(slots[0]));
  if (!exempt && nonEmpty(last.split('-')).length < 2) return ' (the last slot is a chain of 2 or more English keywords joined by hyphens, never one bare word)';
  return '';
}

// harden (owner order 2026-11-21): owner words made only of Hangul compatibility jamo are never owner words.
// 2026-11-24 (owner order): a SOFT piece (jamo keystroke, one-syllable word, digits only, bare punctuation) is never an
// owner word; the neighbour, modifier-count and last-word checks look past it. Same rule as pre/intent-lock/core.js.
function isV2SoftPiece(p) {
  wkLap('isV2SoftPiece');
  const v = String(p).replace(/[\p{P}\p{S}]/gu, '').toLowerCase();
  return v === '' || /^[0-9]+$/.test(v) || testV2JamoOnly(v) || testV2OneSyllable(v);
}

function testV2JamoOnly(word) {
  wkLap('testV2JamoOnly');
  return /^[ㄱ-ㆎ]+$/.test(String(word));
}

function getV2Fill(left) {
  wkLap('getV2Fill');
  return [getV2Ph('c'), getV2Ph('s')];
}

function getV2Quad(left) {
  wkLap('getV2Quad');
  const f = getV2Fill(left);
  return left + '=' + f[0] + '=' + f[1] + '=' + getV2Ph('e');
}

function getV2TemplateChains(words, max) {
  wkLap('getV2TemplateChains');
  const lim = (max === undefined) ? 16 : max;
  const w = words.filter((x) => x);
  const out = [];
  if (w.length === 1) out.push(getV2Quad(String(w[0])));
  for (let i = 0; i + 1 < w.length && out.length < lim; i += 2) out.push(getV2Quad(w[i] + '-' + w[i + 1]));
  if (w.length >= 3 && (w.length % 2) === 1 && out.length < lim) out.push(getV2Quad(w[w.length - 2] + '-' + w[w.length - 1]));
  return out;
}

function getV2ChainTemplate(words) {
  wkLap('getV2ChainTemplate');
  return 'wkappbot skill search ' + getV2TemplateChains(words, 16).join(' ');
}

function getV2RetryLine(query, words, ownerTexts, priorQueries) {
  wkLap('getV2RetryLine');
  const seqs = getV2OwnerSeqs(ownerTexts || []);
  const prior = new Map();
  for (const pq of (priorQueries || [])) {
    for (const pt of getV2Tokens(pq)) { const k = pt.toLowerCase(); prior.set(k, (prior.get(k) || 0) + 1); }
  }
  const out = [];
  const lefts = [];
  for (const tok of getV2Tokens(query)) {
    if ((prior.get(tok.toLowerCase()) || 0) >= 2) continue;
    const slots = nonEmpty(tok.split('='));
    if (slots.length === 0) continue;
    const lp = nonEmpty(slots[0].toLowerCase().split('-'));
    if (lp.length === 0) continue;
    let owned = false;
    for (const w of words) { if (testV2Near(lp[lp.length - 1], w)) { owned = true; break; } }
    if (!owned) continue;
    let pre = '';
    let post = '';
    if (lp.length < 2 && words.length > 1) {
      for (const sq of seqs) {
        for (let j = 0; j < sq.length; j++) {
          if (testV2Near(lp[0], sq[j])) {
            if (j > 0) pre = sq[j - 1];
            else if (j + 1 < sq.length) post = sq[j + 1];
            break;
          }
        }
        if (pre || post) break;
      }
    }
    let left = lp.join('-');
    if (pre) left = pre + '-' + left;
    else if (post) left = post + '-' + left;
    const leftKo = KO.test(left);
    const nPieces = left.split('-').length;
    let midSrc = [];
    let eng = getV2Ph('e');
    if (slots.length >= 3) { midSrc = slots.slice(1, slots.length - 1); eng = slots[slots.length - 1]; }
    else if (slots.length === 2) { if (KO.test(slots[1])) midSrc = [slots[1]]; else eng = slots[1]; }
    const mid = [];
    for (const s0 of midSrc) {
      let s = String(s0);
      const sKo = KO.test(s);
      if (sKo === leftKo && nonEmpty(s.split('-')).length < nPieces) {
        if (pre) s = pre + '-' + s;
        else if (post) s = post + '-' + s;
        if (nonEmpty(s.split('-')).length < nPieces) s = 'FIXED-WORDS';
      }
      if (s.toLowerCase() === left) s = 'FIXED-WORDS';
      mid.push(s);
    }
    if (mid.length === 0) mid.push('FIXED-WORDS');
    const fill = getV2Fill(left);
    const two = [];
    for (let k = 0; k < 2; k++) {
      let v = fill[k];
      if (k < mid.length && !/^(FIXED|CORRECTED|SYNONYM)-WORDS$|[<>]/i.test(mid[k]) && !testV2FillerSlot(mid[k], [left].concat(mid))) v = mid[k];
      two.push(v);
    }
    const chain = left + '=' + two.join('=') + '=' + eng;
    if (!out.includes(chain)) out.push(chain);
    for (const p of left.split('-')) lefts.push(p);
  }
  const miss = [];
  for (const w of words) {
    let hit = false;
    for (const p of lefts) { if (testV2Near(p, w)) { hit = true; break; } }
    if (!hit) miss.push(w);
  }
  for (const c of getV2TemplateChains(miss, 16)) out.push(c);
  return 'wkappbot skill search ' + out.join(' ');
}

function testV2SearchLine(opts) {
  wkLap('testV2SearchLine');
  const query = opts.query;
  const ownerWords = opts.ownerWords || [];
  const ownerText = opts.ownerText || '';
  const sessionOwnerTexts = opts.sessionOwnerTexts || [];
  const priorQueries = opts.priorQueries || [];
  const need = (opts.need === undefined) ? NEED : opts.need;
  const sessionOwnerWords = opts.sessionOwnerWords || [];
  // WindowQueries: undefined = the parameter was not bound (PowerShell $PSBoundParameters test).
  const windowQueries = opts.windowQueries;
  const toks = getV2Tokens(query);
  const words = [];
  const optional = [];
  for (const w0 of ownerWords) {
    const w1 = String(w0).trim().toLowerCase();
    if (testV2JamoOnly(w1)) continue;
    if ((w1.length >= 2 || testV2OneSyllable(w1)) && !words.includes(w1) && !SECTOR_STOP.includes(w1)) {
      words.push(w1);
      if (testV2OneSyllable(w1)) optional.push(w1);
    }
  }
  const single = (words.filter((w) => !optional.includes(w)).length <= 1);
  const seqs = getV2OwnerSeqs(sessionOwnerTexts.concat([ownerText]));
  const prior = new Map();
  const reuseSrc = (windowQueries !== undefined) ? [] : priorQueries;
  for (const pq of reuseSrc) {
    for (const pt of getV2Tokens(pq)) { const k = pt.toLowerCase(); prior.set(k, (prior.get(k) || 0) + 1); }
  }
  const bad = [];
  const leftPieces = [];
  for (const tok of toks) {
    // harden (owner order 2026-11-21): a fullwidth equals sign is refused before the slot count.
    if (tok.indexOf('＝') >= 0) { bad.push(tok + ' (a fullwidth equals sign was typed: write the ASCII = between the slots)'); continue; }
    const slots = nonEmpty(tok.split('='));
    if (wkV2PlainOk) {
      if (slots.length < 4) { bad.push(tok + ' (write ORIGINAL=CORRECTED=STRENGTHENED=english, four slots are required)'); continue; }
      if (/[<>]/.test(tok)) { bad.push(tok + ' (a <...> placeholder was pasted as is: write the slot yourself)'); continue; }
      let sFiller = testV2EchoSlot(slots[2], slots[1]);
      for (let i = 1; i < slots.length - 1; i++) { if (testV2FillerSlot(slots[i], slots.slice(0, i))) { sFiller = true; break; } }
      if (sFiller) { bad.push(tok + ' (pasted filler: the intent-strengthening slot is another slot plus a suffix; write a DIFFERENT phrase with the same meaning)'); continue; }
      const lastMsg = testV2LastSlotRefusal(slots);
      if (lastMsg) { bad.push(tok + lastMsg); continue; }
      const sl = slots[0].toLowerCase();
      for (const p of nonEmpty(sl.split('-'))) leftPieces.push(p);
      const sLast = slots[slots.length - 1].toLowerCase();
      if (sLast === sl) { bad.push(tok + ' (the second slot repeats the brief word: write its English word or a synonym)'); continue; }
      if (KO.test(sl) && KO.test(sLast)) { bad.push(tok + ' (a Korean brief word takes an English last slot)'); continue; }
      continue;
    }
    if (!tok.includes('=') || slots.length < 4) { bad.push(tok + ' (write ORIGINAL=CORRECTED=STRENGTHENED=english, four slots are required)'); continue; }
    if (/FIXED-WORDS|CORRECTED-WORDS|SYNONYM-WORDS|ENGLISH-WORDS|[<>]/i.test(tok)) { bad.push(tok + ' (a <...> placeholder was pasted as is: write each slot yourself)'); continue; }
    let filler = false;
    for (let i = 1; i < slots.length - 1; i++) { if (testV2FillerSlot(slots[i], slots.slice(0, i)) || (i === 2 && testV2EchoSlot(slots[2], slots[1]))) { filler = true; break; } }
    if (filler) { bad.push(tok + ' (pasted filler: the intent-strengthening slot is another slot plus a suffix; write a DIFFERENT phrase with the same meaning)'); continue; }
    const lastMsg = testV2LastSlotRefusal(slots);
    if (lastMsg) { bad.push(tok + lastMsg); continue; }
    const left = slots[0].toLowerCase();
    const lp = nonEmpty(left.split('-'));
    if (lp.length === 0) { bad.push(tok + ' (empty original slot)'); continue; }
    for (const p of lp) leftPieces.push(p);
    if ((prior.get(tok.toLowerCase()) || 0) >= 2) { bad.push(tok + ' (chain already used in 2 searches)'); continue; }
    let lastOk = false;
    const lpHard = lp.filter((p) => !isV2SoftPiece(p));
    for (const w of words) { if (lpHard.length > 0 && testV2Near(lpHard[lpHard.length - 1], w)) { lastOk = true; break; } }
    if (lpHard.length === 0) lastOk = true;
    if (!lastOk) { bad.push(tok + ' (last original piece is not an owner word)'); continue; }
    if (!single && lp.length < 2 && !testV2OneSyllable(lp[0])) { bad.push(tok + ' (no modifier: write the word before it in my message, MODIFIER-' + lp[0] + '=...)'); continue; }
    const leftKo = KO.test(left);
    let copy = false;
    let lost = false;
    let copyFix = '';
    for (let i = 1; i < slots.length - 1; i++) {
      const s = slots[i].toLowerCase();
      if (s === left && leftKo && getV2Corrected(left) !== left) { copy = true; copyFix = getV2Corrected(left); }
      const sKo = KO.test(s);
      if (sKo === leftKo && nonEmpty(s.split('-')).length < lpHard.length) lost = true;
    }
    if (slots[slots.length - 1].toLowerCase() === left) copy = true;
    if (copy) {
      if (copyFix) bad.push(tok + ' (the corrected slot repeats the original with its particle or typo: write the corrected slot as ' + copyFix + ')');
      else bad.push(tok + ' (intent chain equals the original: the last slot is one different English word, e.g. in-order=in-order=sequence)');
      continue;
    }
    if (lost) { bad.push(tok + ' (same-language slot lost its modifier)'); continue; }
    if (lp.length >= 3) {
      let play = false;
      const lw = lp.filter((p) => !isV2SoftPiece(p));
      const sqw = seqs.map((sq) => sq.filter((p) => !isV2SoftPiece(p)));
      for (let i = 1; i < lw.length - 1; i++) {
        let adj = false;
        for (const sq of sqw) {
          for (let j = 0; j < sq.length - 1; j++) {
            if (testV2Near(lw[i], sq[j]) && testV2Near(lw[i + 1], sq[j + 1])) { adj = true; break; }
          }
          if (adj) break;
        }
        if (!adj) { play = true; break; }
      }
      if (play) { bad.push(tok + ' (gate wordplay: these pieces are not neighbours in any owner message)'); continue; }
    }
  }
  const winPieces = [];
  for (const wq of (windowQueries || [])) {
    for (const wt of getV2Tokens(wq)) {
      const wl = wt.split('=')[0].toLowerCase();
      for (const wp of wl.split('-')) { if (wp !== '') winPieces.push(wp); }
    }
  }
  const miss = [];
  const fresh = [];
  let selfHit = 0;
  for (const w of words) {
    if (optional.includes(w)) { selfHit++; continue; }
    let cHit = false;
    let wHit = false;
    for (const p of leftPieces) { if (testV2Near(p, w)) { cHit = true; break; } }
    for (const p of winPieces) { if (testV2Near(p, w)) { wHit = true; break; } }
    if (!(cHit || wHit)) miss.push(w);
    if (cHit) { selfHit++; if (!wHit) fresh.push(w); }
  }
  let cov = 1.0;
  if (words.length > 0) cov = (words.length - miss.length) / words.length;
  const pct = roundHalfEven(cov * 100);
  if ((windowQueries || []).length > 0 && fresh.length === 0 && !(bad.length === 0 && words.length > 0 && (selfHit / words.length) >= need) && miss.filter((w) => w !== '').length > 0) {
    let noNewMiss = miss.filter((w) => w !== '').slice(0, 12).join(' ');
    // an empty miss list never reaches this refusal: the condition above requires a non-empty name.
    return { Pass: false, Cov: cov, Reason: '[intent-lock] this search adds no new owner word -- name the words still missing: ' + noNewMiss + '.', Fresh: fresh.length };
  }
  const sessMiss = [];
  let sessCov = 1.0;
  const sessWords = [];
  for (const sw0 of sessionOwnerWords) {
    const sw1 = String(sw0).trim().toLowerCase();
    if (sw1.length >= 2 && !sessWords.includes(sw1)) sessWords.push(sw1);
  }
  if (sessWords.length > 0) {
    const allLeft = leftPieces.slice();
    for (const pq of priorQueries) {
      for (const pt of getV2Tokens(pq)) {
        if (pt.includes('=')) {
          for (const pp of nonEmpty(pt.split('=')[0].toLowerCase().split('-'))) allLeft.push(pp);
        }
      }
    }
    for (const w of sessWords) {
      let hit = false;
      for (const p of allLeft) { if (testV2Near(p, w)) { hit = true; break; } }
      if (!hit) sessMiss.push(w);
    }
    sessCov = (sessWords.length - sessMiss.length) / sessWords.length;
  }
  const sessPct = roundHalfEven(sessCov * 100);
  if (toks.length === 0 || bad.length > 0 || cov < need || sessCov < need) {
    let r = '[intent-lock] the search did not yet cover the owner\'s words.';
    if (miss.length > 0) r += ' Missing: ' + miss.slice(0, 12).join(' ') + '.';
    if (cov >= need && sessMiss.length > 0) r += ' Missing from earlier messages: ' + sessMiss.slice(0, 12).join(' ') + '.';
    if (bad.length > 0) r += ' Refused: ' + bad.slice(0, 4).join('; ') + '.';
    if (wkV2PlainOk) {
      const plainSet = [];
      for (const m of miss) { if (!plainSet.includes(String(m))) plainSet.push(String(m)); }
      for (const bt of bad) {
        const bl = String(String(bt).split(' ')[0].split('=')[0]).toLowerCase();
        for (const bp of bl.split('-')) { if (bp !== '' && !plainSet.includes(bp)) plainSet.push(bp); }
      }
      if (plainSet.length === 0) { for (const w of words) plainSet.push(String(w)); }
      r += ' RETRY LINE, ONE PER OWNER SENTENCE (a sector writes each word as ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN, four slots, the strengthened slot with at least as many pieces as the original, e.g. selftest=selftest=self-check=self-test; replace every <...> yourself, run it, read the top 3 skills it prints, then retry your call): wkappbot skill search ' + plainSet.slice(0, 16).map((x) => x + '=<corrected>=<strengthened>=<english-keyword-chain>').join(' ') + ' -> wkappbot skill read intent-lock';
    } else {
      r += ' RETRY LINE (copy this line, ' + FILL_HOW + ', run it, then read the top 3 skills it prints): ' + getV2RetryLine(query, words, sessionOwnerTexts.concat([ownerText]), priorQueries) + ' -> wkappbot skill read intent-lock';
    }
    return { Pass: false, Cov: cov, Reason: r, Fresh: fresh.length };
  }
  return { Pass: true, Cov: cov, Reason: 'search line covers the owner words', Fresh: fresh.length };
}

function getV2IntentTokens(query) {
  wkLap('getV2IntentTokens');
  const out = [];
  for (const tok of getV2Tokens(query)) {
    for (const s of tok.split('=')) {
      for (const p of s.split('-')) {
        const q = p.toLowerCase();
        if (q.length >= 2 && !out.includes(q)) out.push(q);
      }
    }
  }
  return out;
}

function testV2TagCover(query, tags, need) {
  wkLap('testV2TagCover');
  const nd = (need === undefined) ? NEED : need;
  const chains = getV2Tokens(query);
  const tb = bodyCover.splitTagsAndBodies(tags);
  const tl = [];
  for (const t0 of tb.tags) { const t1 = String(t0).trim().toLowerCase(); if (t1.length >= 2) tl.push(t1); }
  const miss = [];
  for (const tok of chains) {
    let hit = false;
    for (const s of tok.split('=')) {
      for (const p of s.split('-')) {
        const k = p.toLowerCase();
        if (k.length < 2) continue;
        for (const t of tl) { if (t === k || t.split(/[\s_=-]+/).includes(k) || (t.length >= 3 && k.includes(t))) { hit = true; break; } }  // 2026-11-24: whole-word, byte-parity with pre/intent-lock/core.js
        if (hit) break;
      }
      if (hit) break;
    }
    if (!hit) hit = bodyCover.phraseHit(tok, tb.bodies);
    if (!hit) {
      const sl = tok.split('=');
      if (sl.length >= 3) miss.push(sl[1] + '=' + sl[sl.length - 1]); else miss.push(sl[0]);
    }
  }
  let cov = 1.0;
  if (chains.length > 0) cov = (chains.length - miss.length) / chains.length;
  return { Pass: (cov >= nd), Cov: cov, Missing: miss };
}

function testV2TagEditShape(command, existingTags, searchQueries) {
  wkLap('testV2TagEditShape');
  const have = new Set();
  for (const t of (existingTags || [])) have.add(String(t).trim().toLowerCase());
  const allow = new Set();
  for (const q of (searchQueries || [])) {
    for (const tok of getV2Tokens(String(q))) {
      const sl = nonEmpty(String(tok).toLowerCase().split('='));
      if (sl.length >= 3) { for (let i = 1; i < sl.length - 1; i++) allow.add(sl[i] + '=' + sl[sl.length - 1]); }
    }
  }
  const given = [];
  const rx = /--(?:tags|add-tag)\s+(?:"([^"]*)"|'([^']*)'|(\S+))/gi;
  let m;
  while ((m = rx.exec(String(command))) !== null) {
    const v = (m[1] || '') + (m[2] || '') + (m[3] || '');
    for (const t of v.split(',')) { const s = t.trim(); if (s !== '') given.push(s); }
  }
  const bad = [];
  for (const s of given) {
    if (have.has(s.toLowerCase())) continue;
    const slots = s.split('=');
    if (slots.length !== 2 || slots[0].trim() === '' || !/^[a-z0-9]+(-[a-z0-9]+)*$/.test(slots[1])) bad.push(s);
    else if (allow.size > 0 && !allow.has(s.toLowerCase())) bad.push(s + ' (not a CORRECTED=ENGLISH pair of your search)');
  }
  if (bad.length === 0) return '';
  const ex = '의도락=intent-lock';
  return '[intent-lock] while the lock is active a NEW tag has exactly two slots, CORRECTED-CHAIN=ENGLISH-CHAIN: first the owner phrase with its typos and particles corrected, then its English in lowercase words joined by dashes; the original typo word is never part of a tag. Refused: ' + bad.slice(0, 6).join(', ') + '. Example tag: ' + ex + '. Keep every tag the skill already has and add only tags in this shape. -> wkappbot skill read intent-lock';
}

function scanAccepted(src) {
  wkLap('scanAccepted');
  let accepted = '';
  let candidate = '';
  for (const ln of src) {
    const m = /"type"\s*:\s*"(user|assistant)"/.exec(ln);
    if (!m) continue;
    const tm = /"timestamp"\s*:\s*"([^"]+)"/.exec(ln);
    const ts = tm ? tm[1] : '';
    if (m[1] === 'assistant') {
      candidate = '';
      if (/"type"\s*:\s*"text"/i.test(ln) && !/"type"\s*:\s*"tool_use"/i.test(ln)) candidate = ts;
      continue;
    }
    if (candidate !== '' && !/"(content|text)"\s*:\s*"Stop hook feedback/.test(ln)) { accepted = candidate; candidate = ''; }
  }
  return accepted;
}

function getV2LastAcceptedTs(jsonlPath, lines) {
  wkLap('getV2LastAcceptedTs');
  if (lines) return scanAccepted(lines);
  if (!jsonlPath || !fs.existsSync(jsonlPath)) return '';
  try {
    const size = fs.statSync(jsonlPath).size;
    const fd = fs.openSync(jsonlPath, 'r');
    try {
      for (const cap of [262144, 2097152, 8388608]) {
        const take = Math.min(size, cap);
        const buf = Buffer.alloc(take);
        const got = fs.readSync(fd, buf, 0, take, size - take);
        const acc = scanAccepted(buf.slice(0, got).toString('utf8').split('\n'));
        if (acc || take >= size) return String(acc);
      }
    } finally { fs.closeSync(fd); }
  } catch (_) { return ''; }
  return '';
}

function byTs(a, b) {
  wkLap('byTs');
  const x = String(a.Ts);
  const y = String(b.Ts);
  return x < y ? -1 : (x > y ? 1 : 0);
}

function getIntentPendingState(owners, queryRows, lastAcceptedTs) {
  wkLap('getIntentPendingState');
  const lastAcc = lastAcceptedTs || '';
  const ownSorted = owners.slice().sort(byTs);
  const qSorted = queryRows.slice().sort(byTs);
  let lastPassTs = '';
  let lastPassQuery = '';
  let lastFailQuery = '';
  let lastFailReason = '';
  const prevQueries = [];
  for (const q of qSorted) {
    const qTs = String(q.Ts);
    const pending = ownSorted.filter((o) => String(o.Ts) > lastPassTs && String(o.Ts) > lastAcc && String(o.Ts) < qTs);
    if (pending.length > 0) {
      const pendTexts = pending.map((o) => String(o.Text));
      const words = uniqueList([].concat(...pendTexts.map((t) => getV2OwnerWords(t))));
      const allBefore = ownSorted.filter((o) => String(o.Ts) < qTs).map((o) => String(o.Text));
      const sessW = uniqueList([].concat(...allBefore.map((t) => getV2OwnerWords(t))));
      const winQ = topic.windowSince(qSorted, topic.oldestPendingTs(pending), qTs);
      const v = testV2SearchLine({ query: String(q.Query), ownerWords: words, ownerText: pendTexts.join(' '), sessionOwnerTexts: allBefore, priorQueries: prevQueries.slice(), sessionOwnerWords: sessW, windowQueries: winQ });
      if (v.Pass) { lastPassTs = qTs; lastPassQuery = String(q.Query); lastFailQuery = ''; lastFailReason = ''; }
      else { lastFailQuery = String(q.Query); lastFailReason = String(v.Reason); }
    }
    prevQueries.push(String(q.Query));
  }
  const pendRows = ownSorted.filter((o) => String(o.Ts) > lastPassTs && String(o.Ts) > lastAcc), pendingNow = pendRows.map((o) => String(o.Text));
  return { PendingQueries: topic.windowSince(qSorted, topic.oldestPendingTs(pendRows), '~'), PendingTexts: pendingNow,LastPassQuery: lastPassQuery, LastPassTs: lastPassTs, LastFailQuery: lastFailQuery, LastFailReason: lastFailReason };
}

const SEARCH_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+search\s+(.+)$/is;
const EDIT_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+\S+\s+(.*)$/is;
const CREATE_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+(?:contribute|add|new|create)\b/i;
const FREE_RX = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+(?:skill|file\s+read)\b|wkhippo\b|wkroot(?:\.cmd)?\s+roots\b)/i;
const FREE_RX_NO_CD = FREE_RX;
const CD_RX = /^\s*cd\s+["']?[^\s;&|"']+["']?\s*$/;

function getIntentLockV3Decision(o) {
  wkLap('getIntentLockV3Decision');
  const toolName = o.toolName;
  const command = String(o.command || '');
  const filePath = String(o.filePath || '');
  const tags = o.tags || [];
  const windowQueries = o.windowQueries || [];
  const lastPassQuery = String(o.lastPassQuery || '');
  let pendWords = uniqueList([].concat(...(o.pendingTexts || []).map((t) => getV2OwnerWords(t))));
  pendWords = pendWords.filter((w) => !SECTOR_STOP.includes(String(w).toLowerCase())); // 2026-11-19 bug 2: full mode too, as the pre arm
  const isShell = /^(Bash|PowerShell)$/i.test(toolName);
  const sm = SEARCH_RX.exec(command);
  if (isShell && CREATE_RX.test(command) && ((pendWords.length > 0) || (lastPassQuery && !testV2TagCover(lastPassQuery, tags).Pass))) {
    return '[intent-lock] skill creation is refused while the intent lock is unpassed (owner 2026-10-25). Leave a TODO step on the nearest existing skill or on intent-lock now (wkappbot skill edit ID --add-step "TODO: create skill X for ..."), then try to pass the lock with a search and reads, and create the skill only after it passes. -> wkappbot skill read intent-lock';
  }
  let free = (isShell && FREE_RX.test(command));
  if (!free && isShell && CD_RX.test(command)) {
    const target = command.replace(/^\s*cd\s+["']?|["']?\s*$/g, '');
    if (fs.existsSync(path.join(target, '.git'))) free = true;
  }
  if (!free && /^(Edit|Write|MultiEdit)$/i.test(toolName) && /[\/\\]\.tmp[\/\\]/i.test(filePath + ' ' + command)) free = true;
  if (!free && /^(Edit|Write|MultiEdit)$/i.test(toolName) && /\.md$/i.test(String(filePath || '').trim())) free = true;
  if (!free && /^(Agent|Task|SendMessage|mcp__claude-code-remote__create_session|mcp__claude-code-remote__send_message)$/i.test(toolName)) free = true;
  const te = EDIT_RX.exec(command);
  if (isShell && te && /--(?:tags|add-tag)\b/i.test(te[1])) {
    let active = (pendWords.length > 0);
    if (!active && lastPassQuery) active = !testV2TagCover(lastPassQuery, tags).Pass;
    if (active) {
      const tw = testV2TagEditShape(te[1], o.editExistingTags || [], [lastPassQuery].concat(windowQueries));
      if (tw) return tw;
    }
  }
  if (pendWords.length > 0) {
    if (isShell && sm) {
      const sessW = uniqueList([].concat(...(o.allOwnerTexts || []).map((t) => getV2OwnerWords(t))));
      const q = sm[1];
      const v = testV2SearchLine({ query: q, ownerWords: pendWords, ownerText: (o.pendingTexts || []).join(' '), sessionOwnerTexts: o.allOwnerTexts || [], priorQueries: o.allQueries || [], sessionOwnerWords: sessW, windowQueries: windowQueries.filter((x) => String(x).toLowerCase() !== q.toLowerCase()) });
      if (v.Pass) return '';
      if (v.Fresh > 0 && !/ refused: /i.test(v.Reason)) return '';
      return String(v.Reason);
    }
    if (free) return '';
    if (wkV2PlainOk) {
      const why = o.lastFailReason ? 'Your last search was refused because: ' + o.lastFailReason + ' ' : '';
      return '[intent-lock] sector: no skill search yet for the Goal line of your brief. ' + why + 'RETRY LINE, ONE PER OWNER SENTENCE (a sector writes each Goal word as ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN, four slots, the strengthened slot with at least as many pieces as the original, e.g. selftest=selftest=self-check=self-test; replace every <...> yourself, run it, read the top 3 skills it prints, then retry your call): wkappbot skill search ' + pendWords.slice(0, 16).map((w) => w + '=<corrected>=<strengthened>=<english-keyword-chain>').join(' ') + ' -> wkappbot skill read intent-lock';
    }
    const sp = topic.splitRefusal({ pendingTexts: o.pendingTexts || [], queries: o.pendingQueries || o.allQueries || [], fillHow: FILL_HOW });
    // 2026-11-14 spokesman 1114: say WHY the last search failed; five reruns of the same retry line failed silently on a short slot.
    // seat 1125: the Stop brief keeps ~300 chars; the STILL MISSING sentence goes first, the last-fail reason after it.
    if (sp) {
      const k = sp.indexOf('. ');
      if (k <= 0) return sp;
      const i = sp.indexOf(' STILL MISSING, BY SENTENCE:', k);
      const j = (i > 0) ? sp.indexOf(' READY LINES', i) : -1;
      const miss = (i > 0 && j > i) ? sp.slice(i, j) : '';
      const rest = miss ? sp.slice(k + 1, i) + sp.slice(j) : sp.slice(k + 1);
      return sp.slice(0, k + 1) + miss + (o.lastFailReason ? ' Your last search was refused because: ' + o.lastFailReason : '') + rest;
    }
    let lastTry = '';
    const all = o.allQueries || [];
    if (all.length > 0) { const lq = String(all[all.length - 1]); if (lq.toLowerCase() !== lastPassQuery.toLowerCase()) lastTry = lq; }
    return '[intent-lock] no passing skill search yet for the owner sentences typed since the last pass; one skill search must cover the words of: ' + pendWords.slice(0, 16).join(' ') + '.' + (o.lastFailReason ? ' Your last search was refused because: ' + o.lastFailReason : '') + ' RETRY LINE (works for a sector too; built from your last search words when you tried one): copy this line, ' + FILL_HOW + ', run it, then read the top 3 skills it prints: ' + getV2RetryLine(lastTry, pendWords, o.pendingTexts || [], []) + ' -> wkappbot skill read intent-lock';
  }
  if (lastPassQuery) {
    const tc = testV2TagCover(lastPassQuery, tags);
    if (!tc.Pass && !free) {
      let who = 'the skills read this session';
      if (o.compacted) who = 'the skills read since the newest compaction (reads before it no longer count)';
      const fmt = ' do not yet cover the intent tokens of your last passing search. NEXT STEP: run wkappbot skill read ID for the top skills that search printed; if no skill honestly carries a token, tag the governing skill with it in the shape CORRECTED-CHAIN=ENGLISH-CHAIN (a tag matching ANY slot after the first covers the chain), by wkappbot skill edit ID --add-tag CORRECTED=ENGLISH (--add-tag keeps the existing tags): ' + tc.Missing.slice(0, 12).join(' ') + ' NEVER create a new skill to pass this gate (owner 2026-10-25: a tag-only skill is junk); if the tag edit on the governing skill is refused, tell the owner that refusal in one line and keep working on what the gate allows. -> wkappbot skill read intent-lock';
      return '[intent-lock] ' + who + fmt;
    }
  }
  return '';
}

function getIntentLockV2Decision(o) {
  wkLap('getIntentLockV2Decision');
  const toolName = o.toolName;
  const command = String(o.command || '');
  const filePath = String(o.filePath || '');
  const ownerWords = o.ownerWords || [];
  const ownerText = o.ownerText || '';
  const priorOwnerTexts = o.priorOwnerTexts || [];
  const all = o.allQueries || [];
  const afterCount = o.afterCount || 0;
  const tags = o.tags || [];
  if (ownerWords.filter((w) => w).length === 0) return '';
  const sessW = uniqueList([].concat(...priorOwnerTexts.concat([ownerText]).map((t) => getV2OwnerWords(t))));
  const start = Math.max(0, all.length - afterCount);
  let passQ = '';
  for (let i = all.length - 1; i >= start; i--) {
    const pri = (i > 0) ? all.slice(0, i) : [];
    if (testV2SearchLine({ query: all[i], ownerWords, ownerText, sessionOwnerTexts: priorOwnerTexts, priorQueries: pri, sessionOwnerWords: sessW }).Pass) { passQ = String(all[i]); break; }
  }
  let tc = null;
  if (passQ) { tc = testV2TagCover(passQ, tags); if (tc.Pass) return ''; }
  const isShell = /^(Bash|PowerShell)$/i.test(toolName);
  const sm = SEARCH_RX.exec(command);
  if (isShell && sm) {
    const v = testV2SearchLine({ query: sm[1], ownerWords, ownerText, sessionOwnerTexts: priorOwnerTexts, priorQueries: all, sessionOwnerWords: sessW });
    if (v.Pass) return '';
    return String(v.Reason);
  }
  if (isShell && /^\s*(?:wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+(?:skill|file\s+read)\b|wkhippo\b|wkroot(?:\.cmd)?\s+roots\b)/i.test(command)) return '';
  if (/^(Edit|Write|MultiEdit)$/i.test(toolName) && /[\/\\]\.tmp[\/\\]/i.test(filePath + ' ' + command)) return '';
  if (/^(Edit|Write|MultiEdit)$/i.test(toolName) && /\.md$/i.test(String(filePath || '').trim())) return '';
  if (/^(Agent|Task|SendMessage|mcp__claude-code-remote__create_session|mcp__claude-code-remote__send_message)$/i.test(toolName)) return '';
  if (!passQ) {
    return "[intent-lock] no skill search since the owner's newest message covers his words. FILL-IN LINE: copy this line, " + FILL_HOW + ', run it, then read the top 3 skills it prints: ' + getV2ChainTemplate(ownerWords) + ' -> wkappbot skill read intent-lock';
  }
  return '[intent-lock] the skills read this session' + " do not yet cover your search's tokens. Read the skills it found, or tag the governing skill honestly with: " + tc.Missing.slice(0, 12).join(' ') + ' NEVER create a new skill to pass this gate (owner 2026-10-25: a tag-only skill is junk); if the tag edit on the governing skill is refused, tell the owner that refusal in one line and keep working on what the gate allows. -> wkappbot skill read intent-lock';
}

function getIntentTags(ids, skillRoots) {
  wkLap('getIntentTags');
  const tags = [];
  for (const id of ids) {
    for (const root of skillRoots) {
      if (!root || !fs.existsSync(root)) continue;
      let subs = [];
      try { subs = fs.readdirSync(root, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name).sort(); } catch (_) { subs = []; }
      for (const sub of subs) {
        const f = path.join(root, sub, id + '.skill.json');
        if (!fs.existsSync(f)) continue;
        try {
          const j = JSON.parse(fs.readFileSync(f, 'utf8'));
          const t = j && j.tags;
          const arr = Array.isArray(t) ? t : (t === null || t === undefined ? [] : [t]);
          for (const x of arr) { const s = String(x === null || x === undefined ? '' : x).trim(); if (s.length >= 1) tags.push(s); }
          tags.push(...bodyCover.bodyEntriesOf(j));
        } catch (_) { /* a broken skill file adds no tags */ }
        break;
      }
    }
  }
  return tags;
}

function onPath(name) {
  wkLap('onPath');
  const dirs = String(process.env.PATH || '').split(path.delimiter).filter((d) => d !== '');
  const names = (process.platform === 'win32') ? [name + '.exe', name + '.cmd', name] : [name];
  for (const d of dirs) {
    for (const n of names) { if (fs.existsSync(path.join(d, n))) return path.join(d, n); }
  }
  return '';
}

function findRepoRoot() {
  wkLap('findRepoRoot');
  let dir = __dirname;
  for (let i = 0; i < 12; i++) {
    if (fs.existsSync(path.join(dir, 'tools'))) return dir;
    const up = path.dirname(dir);
    if (up === dir) break;
    dir = up;
  }
  return '';
}

function getPythonCmd() {
  wkLap('getPythonCmd');
  if (process.env.PYTHON_CMD) return process.env.PYTHON_CMD;
  for (const n of ['python', 'python3']) { if (onPath(n)) return n; }
  return 'python';
}

// True when the last runReflexReader call was killed by its 900 ms cap (ETIMEDOUT or a signal), so getReflexLockState knows
// the reader's silence is a timeout and not "no rows" or a missing python.
let lastReaderTimedOut = false;

// Same command line as Get-WkReflexLockState.ps1: python <wkhippo-reflex.py> reflex <target> --rows --since <since>.
function runReflexReader(target, since) {
  wkLap('runReflexReader');
  lastReaderTimedOut = false;
  const repo = findRepoRoot();
  if (!repo) return null;
  const reader = path.join(repo, 'bin', 'wkhippo-reflex.py');
  if (!fs.existsSync(reader)) return null;
  const py = getPythonCmd();
  const env = Object.assign({}, process.env, { PYTHONUTF8: '1', PYTHONIOENCODING: 'utf-8' });
  wkLap('runReflexReader: spawn');
  const t0 = performance.now();
  const r = spawnSync(py, [reader, 'reflex', target, '--rows', '--since', since, '--cache'], { timeout: 900, env: env, encoding: 'utf8', windowsHide: true, maxBuffer: 64 * 1024 * 1024 });
  lastSpawnMsValue = performance.now() - t0;
  wkLap('runReflexReader: parse');
  if (r.error && r.error.code === 'ETIMEDOUT') lastReaderTimedOut = true;
  if (r.signal) lastReaderTimedOut = true;
  if (r.error || r.signal || r.status !== 0) return null;
  return nonEmpty(String(r.stdout || '').split(/\r?\n/));
}

// TIMEOUT FALLBACK (owner 1123d): when the python reader hits its cap it returns nothing, and the stop lock must not fail open
// on that. The same owner, query and read rows are taken from the transcript in JS (gather.js rowsFromTranscript, the pre
// arm's own parser) and derived by gather.js deriveState(). Raw owner rows are kept, never the owed-filtered set, so the
// fallback is never looser than the reader. Any failure here returns null, which is the old behaviour.
function fallbackReflexState(jsonlPath, agentId) {
  wkLap('fallbackReflexState');
  try {
    const gather = require('../pre/intent-lock/gather');
    const jp = String(jsonlPath || '');
    if (!jp || !fs.existsSync(jp)) return null;
    wkLap('fallbackReflexState: read');
    const text = fs.readFileSync(jp, 'utf8');
    wkLap('fallbackReflexState: rows');
    const rows = gather.rowsFromTranscript(text, Date.now() - 48 * 3600 * 1000);
    wkLap('fallbackReflexState: derive');
    return gather.deriveState({
      // seat 1202b: an enqueue row never delivered is no demand at Stop (the reader path holds it in queuedOpen); the raw rows counted it,
      // so a slow reader that hit its cap (Windows python start) turned the fallback into the looser parse and owed "echo foxtrot golf".
      owners: gather.dedupeQueued(rows.owners).filter((e) => e.delivered).map((o) => ({ ts: o.ts, text: o.text, queued: false })),
      queries: rows.queries,
      reads: rows.reads,
      compactTs: rows.compactTs,
      refusals: rows.refusals,
      lastStopTs: '',
      agentId: String(agentId || ''),
      sectorPath: jp,
    });
  } catch (_) {
    return null;
  }
}

function getReflexLockState(jsonlPath, sessionId, since, agentId) {
  wkLap('getReflexLockState');
  const sinceV = since || '48h';
  let sid = '';
  let m = UUID_RX.exec(String(sessionId || ''));
  if (m) sid = m[0];
  else {
    const base = path.basename(String(jsonlPath || ''), path.extname(String(jsonlPath || '')));
    m = UUID_RX.exec(base);
    if (m) sid = m[0];
  }
  if (sid.length < 8) return null;
  let jp = String(jsonlPath || '');
  const isAgentSector = (agentId || '') !== '';
  if (isAgentSector) {
    let agDirect = '';
    if (jp) agDirect = path.join(path.dirname(jp), sid, 'subagents', 'agent-' + agentId + '.jsonl');
    if (agDirect && fs.existsSync(agDirect)) jp = agDirect;
    else {
      try {
        const homeDir = process.env.USERPROFILE || process.env.HOME || os.homedir();
        const convDir = path.join(homeDir, '.claude', 'projects');
        const hit = findJsonlContaining(convDir, String(agentId).toLowerCase());
        if (hit) jp = hit;
      } catch (_) { /* keep the given path */ }
    }
  }
  const target = (jp && fs.existsSync(jp)) ? jp : sid.slice(0, 8);
  wkLap('getReflexLockState: reader');
  const lines = runReflexReader(target, sinceV);
  if (!lines || lines.length === 0) {
    if (lastReaderTimedOut) return fallbackReflexState(jp, agentId);
    return null;
  }
  wkLap('getReflexLockState: rows');
  const owners = [];
  const reads = [];
  const searches = [];
  let compactTs = '';
  let lastStopTs = '';
  const queuedOpen = new Map();
  for (const ln of lines) {
    const parts = ln.split('|');
    if (parts.length < 6) continue;
    const p = parts.slice(0, 5).concat([parts.slice(5).join('|')]);
    const kind = String(p[2]).toLowerCase();
    if (kind === 'user' && p[5].trim() !== '' && !RELAY_RX.test(p[5])) {
      let qk = p[5].replace(/\\\|/g, '|').replace(/\s+/g, ' ').trim();
      if (qk.length > 1000) qk = qk.slice(0, 1000);
      const qkey = qk.toLowerCase();
      // A QUEUED ROW IS OWED ONLY WHEN DELIVERED (owner 2026-12-02; twin of Get-WkReflexLockState.ps1 queuedOpen and gather.js
      // dedupeQueued): an enqueue row is held per key and joins the owners at its own time when its real user row arrives; one
      // never delivered opens no demand at Stop.
      if (String(p[4]).toLowerCase() === 'queued') {
        if (!queuedOpen.has(qkey)) queuedOpen.set(qkey, []);
        queuedOpen.get(qkey).push({ Ts: p[0], Text: p[5] });
        continue;
      }
      const heldList = queuedOpen.get(qkey);
      if (heldList && heldList.length > 0) {
        const held = heldList.shift();
        owners.push({ Ts: held.Ts, Text: held.Text });
        continue;
      }
      owners.push({ Ts: p[0], Text: p[5] });
    } else if (kind === 'reflex' && /^skill search\s+(\S.*)$/i.test(p[5])) {
      searches.push({ Ts: p[0], Query: /^skill search\s+(\S.*)$/i.exec(p[5])[1].trim() });
    } else if (kind === 'reflex' && /^skill read ([a-z0-9][a-z0-9-]*)/i.test(p[5])) {
      reads.push({ Ts: p[0], Id: /^skill read ([a-z0-9][a-z0-9-]*)/i.exec(p[5])[1] });
    } else if (kind === 'compaction') {
      compactTs = p[0];
    } else if (kind === 'stop' && String(p[0]) > lastStopTs) {
      lastStopTs = String(p[0]);
    }
  }
  let newestTs = '';
  for (const o of owners) { if (String(o.Ts) > newestTs) newestTs = String(o.Ts); }
  const sorted = searches.slice().sort(byTs);
  const after = sorted.filter((s) => String(s.Ts) > newestTs);
  const newestSearched = after.length > 0;
  const newestQuery = after.length > 0 ? after[after.length - 1].Query : '';
  const allReads = uniqueList(reads.map((r) => r.Id));
  const newestReads = uniqueList(reads.filter((r) => String(r.Ts) > newestTs).map((r) => r.Id));
  let compactReads = allReads;
  if (compactTs) compactReads = uniqueList(reads.filter((r) => String(r.Ts) > compactTs).map((r) => r.Id));
  let owners3 = owners.slice().sort(byTs).slice(-3);
  if (lastStopTs && owners3.length > 1) {
    const nw = owners3[owners3.length - 1];
    owners3 = owners3.slice(0, owners3.length - 1).filter((o) => String(o.Ts) > lastStopTs).concat([nw]);
  }
  if (isAgentSector || /[\\/]subagents[\\/]/i.test(String(jp))) {
    owners3 = owners3.map((o) => {
      let tx = String(o.Text);
      const koGoal = '목표:';
      const koFiles = '파일:';
      let gi = tx.toLowerCase().indexOf('goal:');
      if (gi === -1) gi = tx.toLowerCase().indexOf('task:');
      if (gi === -1) gi = tx.indexOf(koGoal);
      if (gi > 0) tx = tx.slice(gi);
      let fi = tx.toLowerCase().indexOf('files:');
      if (fi <= 0) fi = tx.indexOf(koFiles);
      if (fi > 0) tx = tx.slice(0, fi);
      const pe = tx.indexOf('.', 5);
      const startsGoal = tx.slice(0, 5).toLowerCase() === 'goal:' || tx.startsWith(koGoal);
      if (startsGoal && pe > 0) tx = tx.slice(0, pe + 1);
      return { Ts: o.Ts, Text: tx };
    });
  }
  return {
    Owners: owners3, NewestTs: newestTs, AllReads: allReads, NewestReads: newestReads,
    CompactReads: compactReads, CompactTs: compactTs, CompactFound: compactTs !== '',
    NewestSearched: newestSearched, NewestQuery: newestQuery,
    Queries: sorted.map((s) => s.Query), AfterQueries: after.map((s) => s.Query), QueryRows: sorted
  };
}

function findJsonlContaining(dir, needleLower) {
  wkLap('findJsonlContaining');
  if (!fs.existsSync(dir)) return '';
  const stack = [dir];
  while (stack.length > 0) {
    const d = stack.shift();
    let ents = [];
    try { ents = fs.readdirSync(d, { withFileTypes: true }); } catch (_) { continue; }
    for (const e of ents) {
      const full = path.join(d, e.name);
      if (e.isDirectory()) stack.push(full);
      else if (e.name.endsWith('.jsonl') && full.toLowerCase().includes(needleLower)) return full;
    }
  }
  return '';
}

function getSkillStoreRoots(repo) {
  wkLap('getSkillStoreRoots');
  const roots = [];
  if (repo) {
    roots.push(path.join(repo, 'skills'));
    roots.push(path.join(repo, 'bin', 'wkappbot.hq', 'skills'));
  }
  let liveHq = process.env.WKAPPBOT_HQ || '';
  if (!liveHq) {
    const wk = onPath('wkappbot');
    if (wk) {
      let exe = wk;
      try { if (fs.lstatSync(wk).isSymbolicLink()) exe = path.resolve(path.dirname(wk), fs.readlinkSync(wk)); } catch (_) { exe = wk; }
      liveHq = path.join(path.dirname(exe), 'wkappbot.hq');
    }
  }
  if (liveHq) roots.push(path.join(liveHq, 'skills'));
  return uniqueList(roots.filter((r) => fs.existsSync(r)));
}

function getSiblingSkillRoots() {
  wkLap('getSiblingSkillRoots');
  const out = [];
  const parent = path.join(os.homedir(), 'GitHub');
  try {
    if (fs.existsSync(parent)) {
      for (const d of fs.readdirSync(parent, { withFileTypes: true }).filter((x) => x.isDirectory()).map((x) => x.name).sort()) {
        const s = path.join(parent, d, 'skills');
        if (fs.existsSync(s)) out.push(s);
      }
    }
    const envRepos = String(process.env.WKAPPBOT_SKILL_REPOS || '').trim();
    if (envRepos) {
      for (const r0 of envRepos.split(/[;,:]/)) {
        const r = r0.trim();
        if (!r) continue;
        const s = (path.basename(r) === 'skills') ? r : path.join(r, 'skills');
        if (fs.existsSync(s)) out.push(s);
      }
    }
  } catch (_) { /* never throws */ }
  return uniqueList(out);
}

function intentLockV2Reason(o) {
  wkLap('intentLockV2Reason');
  wkV2PlainOk = (/[\\/]subagents[\\/]/i.test(String(o.jsonlPath || ''))) || ((o.agentId || '') !== '');
  wkLap('intentLockV2Reason: state');
  const rs = getReflexLockState(o.jsonlPath, o.sessionId, '48h', o.agentId);
  if (!rs || rs.Owners.length === 0 || rs.Queries === null || rs.Queries === undefined) return null;
  wkLap('intentLockV2Reason: decide');
  const roots = o.skillRoots || [];
  if (rs.QueryRows !== null && rs.QueryRows !== undefined) {
    const lastAcc = getV2LastAcceptedTs(o.jsonlPath);
    const st = getIntentPendingState(rs.Owners, rs.QueryRows, lastAcc);
    const all = rs.Owners.slice().sort(byTs).map((x) => String(x.Text));
    let tags3 = getIntentTags(rs.CompactReads, roots);
    let exist = [];
    const em = /\bskill\s+edit\s+([a-z0-9][a-z0-9-]*)/is.exec(String(o.command || ''));
    if (em) exist = getIntentTags([em[1]], roots);
    let curQ = '';
    const cm = SEARCH_RX.exec(String(o.command || ''));
    if (cm) curQ = cm[1];
    const win = rs.AfterQueries.filter((q) => String(q).toLowerCase() !== curQ.toLowerCase());
    const lastPass = String(st.LastPassQuery);
    if (wkV2PlainOk && lastPass) tags3 = tags3.concat(getV2Tokens(lastPass));
    return getIntentLockV3Decision({
      toolName: o.toolName, command: o.command, filePath: o.filePath,
      pendingTexts: st.PendingTexts, pendingQueries: st.PendingQueries, allOwnerTexts: all, allQueries: rs.Queries,
      lastPassQuery: lastPass, tags: tags3, editExistingTags: exist,
      compacted: rs.CompactFound, windowQueries: win, lastFailReason: st.LastFailReason
    });
  }
  const own = rs.Owners.slice().sort(byTs);
  const newest = String(own[own.length - 1].Text);
  const prior = own.slice(0, own.length - 1).map((x) => String(x.Text));
  const words = getV2OwnerWords(newest);
  const tags = getIntentTags(rs.AllReads, roots);
  return getIntentLockV2Decision({
    toolName: o.toolName, command: o.command, filePath: o.filePath, ownerText: newest,
    ownerWords: words, priorOwnerTexts: prior, allQueries: rs.Queries,
    afterCount: rs.AfterQueries.length, tags: tags
  });
}

function intentLockReason(opts) {
  wkLap('intentLockReason');
  try {
    const o = opts || {};
    const toolName = String(o.toolName || '');
    const command = String(o.command || '');
    const jsonlPath = String(o.jsonlPath || '');
    const agentId = String(o.agentId || '');
    const sessionId = String(o.sessionId || '');
    const filePath = String(o.filePath || '');
    if (process.env.WK_INTENT_LOCK === '0') return '';
    if (!onPath('wkappbot')) return '';
    if (process.env.WK_INTENT_SECTOR_EXEMPT === '1' && (agentId !== '' || /[\\/]subagents[\\/]/i.test(jsonlPath) || (process.env.wkharness_AGENT_MODEL || '') !== '')) return '';
    const cls = getIntentToolClass(toolName);
    if (cls === '') return '';
    wkLap('intentLockReason: roots');
    const repo = findRepoRoot();
    const store = getSkillStoreRoots(repo);
    const sib = getSiblingSkillRoots();
    const roots = uniqueList([].concat(o.skillRoots || [], sib, store));
    wkLap('intentLockReason: v2');
    const r = intentLockV2Reason({ toolName: cls, command: command, filePath: filePath, jsonlPath: jsonlPath, sessionId: sessionId, skillRoots: roots, agentId: agentId });
    if (r === null || r === undefined) return '';
    return String(r);
  } catch (_) {
    return '';
  }
}

module.exports = { RELAY_RX: RELAY_RX,
  intentLockReason: intentLockReason,
  lastSpawnMs: lastSpawnMs,
  getIntentToolClass: getIntentToolClass,
  getV2RawPieces: getV2RawPieces,
  getV2OwnerWords: getV2OwnerWords,
  testV2Near: testV2Near,
  getV2Tokens: getV2Tokens,
  getV2Corrected: getV2Corrected,
  getV2RetryLine: getV2RetryLine,
  testV2SearchLine: testV2SearchLine,
  testV2TagCover: testV2TagCover,
  testV2TagEditShape: testV2TagEditShape,
  getV2LastAcceptedTs: getV2LastAcceptedTs,
  getIntentPendingState: getIntentPendingState,
  getIntentLockV3Decision: getIntentLockV3Decision,
  getIntentLockV2Decision: getIntentLockV2Decision,
  getIntentLockV2Reason: intentLockV2Reason,
  getIntentTags: getIntentTags,
  getReflexLockState: getReflexLockState,
  fallbackReflexState: fallbackReflexState,
  getSkillStoreRoots: getSkillStoreRoots,
  getSiblingSkillRoots: getSiblingSkillRoots,
  runReflexReader: runReflexReader,
  getPythonCmd: getPythonCmd,
  roundHalfEven: roundHalfEven
};
