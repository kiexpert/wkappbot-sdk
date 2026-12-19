'use strict';
// tools/wkjs/guards/pre/intent-lock/core.js -- the PURE intent-lock decision of the PreToolUse arm.
// Port 1:1 of tools/wkharness-claude-stop/Get-WkIntentLockV2.ps1 (Test-WkV2SearchLine, Get-WkV2LastAcceptedTs,
// Get-WkIntentPendingState, Get-WkIntentLockV3Decision, Get-WkIntentLockV2Decision) and of Get-WkIntentTags in
// tools/wkharness-claude-stop/Test-WkOwnerKeywordSearch.ps1. The body is the proven node port of the same functions
// (tools/wkjs/guards/stop/intent-lock.js, the stop arm), with every wkLap label renamed to the pre arm.
// NOTHING is read here: the caller passes owner texts, search rows, reads and tags in. Sector mode (the ps1
// $script:WkV2PlainOk) is set by setSectorMode() before a decision. Zero npm dependencies, node >= 18.
const fs = require('fs');
const path = require('path'); function judgedPath(p, root) { p = String(p || ''); if (!p || !root || !path.isAbsolute(p)) return p; const rel = path.relative(String(root), p); if (!rel || rel === '..' || rel.startsWith('..' + path.sep) || path.isAbsolute(rel)) return p; return '/' + rel.split(path.sep).join('/'); } // seat 1201: judge an in-repo path repo-relative, so a checkout under .tmp is no scratch exemption
const { wkLap } = require('../../../contract');
const skillAccess = require('./skill-access');
const topic = require('./topic-split'); const road = require('./road'); // 2026-11-19 bug 3
const bodyCover = require('./body-cover'); // owner 2026-11-13: a same-order phrase in a read skill's body covers a chain

const KO = /[가-힣]/;
const NEED = 0.77;
const SECTOR_STOP = ['the', 'a', 'an', 'and', 'or', 'its', 'it', 'of', 'to', 'in', 'on', 'for', 'with', 'how', 'you', 'your', 'is', 'are', 'be', 'this', 'that', 'by', 'as', 'at'];
// Same as .NET [\p{P}\p{S}] on UTF-16 units: the lookahead keeps astral code points (surrogates) out, as .NET does.
const PUNCT_RE = /(?![\uD800-\uDFFF])[\p{P}\p{S}]/gu;
const PARTICLE_RE = /^([가-힣]{2,}?)(으로|에서|은|는|이|가|을|를|에|의|도|로|와|과)$/;
const FILL_HOW = 'replace EVERY <...> placeholder yourself: the corrected chain (typos and particles fixed), the intent-strengthening chain (a DIFFERENT phrase with the same meaning, never the same words plus a suffix) and the ENGLISH-KEYWORD-CHAIN (lowercase English keywords joined by hyphens, never a sentence); a pasted placeholder or filler is refused. A typo-free word keeps its own spelling in the corrected slot, e.g. selftest=selftest=self-check=self-test. The ENGLISH slot carries the domain words of the title and body content of the skill that owns the chain, e.g. token-optimization, reflex-healing, forced-like, intent-lock, never a paraphrase sentence: skill search scores the English slot against id, title and description, while Korean can score 0';
const RELAY_RX = /^(#\s*AGENTS\.md instructions|<environment_context|<hook_prompt|<user_instructions|<permissions instructions|\[sector\]|\[stop-event\]|\[inbox\]|\[compact\]|\[telemetry-report\]|<task-notification|<cross-session-message|<other-session|\[SYSTEM NOTIFICATION|\[MESSAGE FROM NON-USER SOURCE|\[Request interrupted by user|Another Claude session sent a message|<system-reminder|<command-name>|<command-message>|<command-args>|<local-command-|Stop hook feedback|Stop hook blocking error|This session is being continued from a previous conversation|This session's worker process was restarted|<?agent-message\b|\[Subagent hand-back\]|(?:PostToolUse|PreToolUse|UserPromptSubmit|SessionStart)(?::[\w.-]+)? hook (?:success|error|additional context|blocking)|INHERIT\b)|^[\s\S]{0,400}?(Another Claude session sent a message|<agent-message\b|\[Subagent hand-back\]|<cross-session-message|<task-notification)/i;
const UUID_RX = /[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/;
// Owner 2026-11-17 (owner-words-skip): number words a goal may carry that are never a skill keyword.
const NUMBER_WORDS = ['zero', 'one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten', 'eleven', 'twelve', 'thirteen', 'fourteen', 'fifteen', 'sixteen', 'seventeen', 'eighteen', 'nineteen', 'twenty', 'hundred', 'thousand'];

// Module-level state, the port of the $script:WkV2PlainOk flag (set per call by intentLockV2Reason).
let wkV2PlainOk = false;
let lastSpawnMsValue = 0; let lastSearchNote = '';

function lastSpawnMs() {
  wkLap('intent-lock: lastSpawnMs');
  return lastSpawnMsValue;
}

// PowerShell [int][Math]::Round uses banker's rounding (MidpointRounding.ToEven); Math.round does not.
function roundHalfEven(x) {
  wkLap('intent-lock: roundHalfEven');
  const f = Math.floor(x);
  const d = x - f;
  if (d > 0.5) return f + 1;
  if (d < 0.5) return f;
  return (f % 2 === 0) ? f : f + 1;
}

function uniqueList(list) {
  wkLap('intent-lock: uniqueList');
  const out = [];
  for (const v of list) { if (!out.includes(v)) out.push(v); }
  return out;
}

function nonEmpty(list) {
  wkLap('intent-lock: nonEmpty');
  return list.filter((x) => x !== '');
}

function getIntentToolClass(toolName) {
  wkLap('intent-lock: getIntentToolClass');
  const t = String(toolName);
  if (/^(?:Bash|PowerShell|shell|shell_command|local_shell|exec_command|run_command|run_shell_command|run_terminal_command)$/i.test(t)) return 'Bash';
  if (/^(?:Edit|Write|MultiEdit|NotebookEdit|Update|apply_patch|edit_file|write_file|write_to_file|replace_file_content|multi_replace_file_content|create_file)$/i.test(t)) return 'Edit';
  if (/^(?:Agent|Task|spawn_agent|invoke_subagent)$/i.test(t)) return 'Agent';
  return '';
}

function getV2RawPieces(text) {
  wkLap('intent-lock: getV2RawPieces');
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

// Owner 2026-11-17 (owner-words-skip): a git sha (7 to 40 hex characters with at least one digit and one a-f letter),
// a digit-only token and a number word are never owner words. gpt5, utf8, 7z and a 7-hex word with no digit stay words.
function isV2NonWordToken(v) {
  wkLap('intent-lock: isV2NonWordToken');
  if (/^[0-9]+$/.test(v)) return true;
  if (NUMBER_WORDS.includes(v)) return true;
  return (v.length >= 7 && /^[0-9a-f]+$/.test(v) && /[0-9]/.test(v) && /[a-f]/.test(v));
}

function getV2OwnerWords(text) {
  wkLap('intent-lock: getV2OwnerWords');
  const out = [];
  for (const v of getV2RawPieces(text)) {
    if (v.length >= 2 && (KO.test(v) || /[a-z]/.test(v)) && !isV2NonWordToken(v) && !testV2JamoOnly(v) && !out.includes(v)) out.push(v);
  }
  return out;
}

function getV2Dist(a, b) {
  wkLap('intent-lock: getV2Dist');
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
  wkLap('intent-lock: testV2Near');
  const p = String(piece).toLowerCase();
  const w = String(word).toLowerCase();
  // Korean spacing key (inlined from proto ko-spacing.js): spacing and hyphens never change a match.
  const kp = p.replace(/[\s\-_]+/g, ''); const kw = w.replace(/[\s\-_]+/g, '');
  if (kp.length > 0 && kp === kw) return true;
  if (p.length < 2 || w.length < 2) return false;
  if (p === w || p.includes(w) || w.includes(p)) return true;
  return (p.length >= 3) && (getV2Dist(p, w) <= 1);
}

function testV2OneSyllable(word) {
  wkLap('intent-lock: testV2OneSyllable');
  const w = String(word);
  return (w.length === 1) && KO.test(w);
}

function getV2Tokens(query) {
  wkLap('intent-lock: getV2Tokens');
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
  wkLap('intent-lock: getV2OwnerSeqs');
  return ownerTexts.map((tx) => getV2RawPieces(tx));
}

function getV2Corrected(left) {
  wkLap('intent-lock: getV2Corrected');
  const parts = nonEmpty(String(left).split('-')).map((p) => {
    let q = String(p);
    if (KO.test(q) && !q.endsWith(String.fromCharCode(0xB300, 0xB85C))) q = q.replace(PARTICLE_RE, '$1');
    return q;
  });
  return parts.join('-');
}

function getV2Ph(kind) {
  wkLap('intent-lock: getV2Ph');
  const sa = '사슬';
  if (kind === 'c') return '<교정-문장-' + sa + '>';
  if (kind === 's') return '<의도-강화-' + sa + '>';
  return '<영어-키워드-' + sa + '>';
}

function testV2FillerSlot(slot, others) {
  wkLap('intent-lock: testV2FillerSlot');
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
// 2026-11-21 (owner order): the echo covers any suffix, hyphen or not (root-cause-x starts with root-cause), and a strengthened slot
// whose every hyphen piece is also a piece of the corrected slot (four-slots-enforce against rigid-enforce-four-slots).
function testV2EchoSlot(slot, corrected) {
  wkLap('intent-lock: testV2EchoSlot');
  const s = String(slot).toLowerCase();
  const c = String(corrected).toLowerCase();
  if (c === '') return false;
  if (s === c || s.startsWith(c)) return true;
  const cp = nonEmpty(c.split('-'));
  const sp = nonEmpty(s.split('-'));
  return sp.length > 0 && sp.every((p) => cp.includes(p));
}

// 2026-11-21 (owner order): the last slot is an English keyword chain -- ASCII only, and two or more hyphen pieces unless the
// original slot is a wk product name or carries a digit (no synonym exists for those). Returns the refusal suffix, or ''.
function testV2LastSlotMsg(origSlot, lastSlot) {
  wkLap('intent-lock: testV2LastSlotMsg');
  const last = String(lastSlot).toLowerCase();
  if (/[^\x00-\x7F]/.test(last)) return ' (the last slot is an English keyword chain: ASCII words only, no Korean)';
  const orig = String(origSlot).toLowerCase();
  if (nonEmpty(last.split('-')).length < 2 && !/^wk|\d/.test(orig)) return ' (the last slot is a chain of 2 or more English keywords joined by hyphens, never one bare word)';
  return '';
}

// 2026-11-21 (owner order): a word made only of Hangul compatibility jamo (U+3131 to U+318E) is a keystroke, never an owner keyword.
function testV2JamoOnly(word) {
  wkLap('intent-lock: testV2JamoOnly');
  return /^[ㄱ-ㆎ]+$/.test(String(word));
}

// 2026-11-24 (owner order: jamo and one-syllable pieces are handled normally): a SOFT piece of a pasted sentence can never
// be an owner word -- a jamo keystroke (ㄱ, ㅋㅋ, ㅠ), a one-syllable word (다), a number or sha, or bare punctuation.
// It stays in the pasted slot, but the neighbour, modifier-count and last-word checks look past it.
function isV2SoftPiece(p) {
  wkLap('intent-lock: isV2SoftPiece');
  const v = String(p).replace(PUNCT_RE, '').toLowerCase();
  return v === '' || isV2NonWordToken(v) || testV2JamoOnly(v) || testV2OneSyllable(v);
}

function getV2Fill(left) {
  wkLap('intent-lock: getV2Fill');
  return [getV2Ph('c'), getV2Ph('s')];
}

function getV2Quad(left) {
  wkLap('intent-lock: getV2Quad');
  const f = getV2Fill(left);
  return left + '=' + f[0] + '=' + f[1] + '=' + getV2Ph('e');
}

// Owner 2026-11-15 (item 7): a joined Korean word of 6 or more syllables starts its own chain and is never paired with a neighbour.
function testV2LongKo(word) {
  wkLap('intent-lock: testV2LongKo');
  return (String(word).match(/[가-힣]/g) || []).length >= 6;
}

function getV2TemplateChains(words, max) {
  wkLap('intent-lock: getV2TemplateChains');
  const lim = (max === undefined) ? 16 : max;
  const w = words.filter((x) => x);
  const out = [];
  let run = [];
  // A run of short words pairs two by two exactly as before; a lone short word between long words stands alone.
  const pairRun = () => {
    if (run.length === 1) out.push(getV2Quad(String(run[0])));
    for (let i = 0; i + 1 < run.length && out.length < lim; i += 2) out.push(getV2Quad(run[i] + '-' + run[i + 1]));
    if (run.length >= 3 && (run.length % 2) === 1 && out.length < lim) out.push(getV2Quad(run[run.length - 2] + '-' + run[run.length - 1]));
    run = [];
  };
  for (const x of w) {
    if (testV2LongKo(x)) { pairRun(); if (out.length < lim) out.push(getV2Quad(String(x))); }
    else run.push(x);
  }
  pairRun();
  return out;
}

function getV2ChainTemplate(words) {
  wkLap('intent-lock: getV2ChainTemplate');
  return 'wkappbot skill search ' + getV2TemplateChains(words, 16).join(' ');
}

function getV2RetryLine(query, words, ownerTexts, priorQueries) {
  wkLap('intent-lock: getV2RetryLine');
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
  wkLap('intent-lock: testV2SearchLine');
  const query = opts.query;
  const ownerWords = opts.ownerWords || [];
  const ownerText = opts.ownerText || '';
  const sessionOwnerTexts = opts.sessionOwnerTexts || [];
  const priorQueries = opts.priorQueries || [];
  const need = (opts.need === undefined) ? NEED : opts.need;
  const sessionOwnerWords = opts.sessionOwnerWords || [];
  // 2026-11-23 (owner): slot one is the owner sentence whole -- whitespace as hyphens, every other character kept. No tolerance applies.
  // 2026-11-24: slot one may be the whole owner message OR one of its sentences (road.sentencesOf): every refusal tells the seat
  // to run ONE search PER OWNER SENTENCE, and comparing with the whole message only refused that very road.
  const ownerVerbatim = [];
  for (const t0 of (opts.ownerTexts || [])) {
    for (const t of [String(t0)].concat(road.sentencesOf(String(t0)))) {
      const v = t.trim().replace(/\s+/g, '-').toLowerCase();
      if (v !== '' && !ownerVerbatim.includes(v)) ownerVerbatim.push(v);
    }
  }
  // WindowQueries: undefined = the parameter was not bound (PowerShell $PSBoundParameters test).
  const windowQueries = opts.windowQueries;
  const toks = getV2Tokens(query);
  const words = [];
  const optional = [];
  for (const w0 of ownerWords) {
    const w1 = String(w0).trim().toLowerCase();
    if ((w1.length >= 2 || testV2OneSyllable(w1)) && !testV2JamoOnly(w1) && !words.includes(w1) && !SECTOR_STOP.includes(w1)) {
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
    // 2026-11-21 (owner order): a fullwidth equals sign is a typo for the ASCII = between slots; refused before the slot count.
    if (tok.includes('＝')) { bad.push(tok + ' (a fullwidth equals sign was typed: write the ASCII = between the slots)'); continue; }
    const slots = nonEmpty(tok.split('='));
    if (wkV2PlainOk) {
      if (slots.length < 4) { bad.push(tok + ' (write ORIGINAL=CORRECTED=STRENGTHENED=english, four slots are required)'); continue; }
      if (/[<>]/.test(tok)) { bad.push(tok + ' (a <...> placeholder was pasted as is: write the slot yourself)'); continue; }
      if (testV2EchoSlot(slots[2], slots[1])) { bad.push(tok + ' (pasted filler: the strengthened slot is the corrected slot, or the corrected slot plus a suffix; write a DIFFERENT phrase with the same meaning)'); continue; }
      const sl = slots[0].toLowerCase();
      for (const p of nonEmpty(sl.split('-'))) leftPieces.push(p);
      // 2026-11-12 (kih ROOT 3): a haiku sector wrote its pairs backwards (execute=run for the brief word run) and the lock found 0 to 18 percent, then
      // refused the next search as adding no new owner word. In a sector the owner word counts from ANY slot of its pair, so either order covers it.
      for (const sx of slots.slice(1)) for (const p of nonEmpty(sx.toLowerCase().split('-'))) leftPieces.push(p);
      const sLast = slots[slots.length - 1].toLowerCase();
      const lastMsgSec = testV2LastSlotMsg(slots[0], slots[slots.length - 1]);
      if (lastMsgSec) { bad.push(tok + lastMsgSec); continue; }
      // 2026-11-12 (kih ROOT 3): a product name (wk prefix) or a version (digit) has no synonym, so it may repeat itself; a plain English word may not.
      if (sLast === sl && !/^wk|\d/.test(sl)) { bad.push(tok + ' (the second slot repeats the brief word: write its English word or a synonym)'); continue; }
      if (KO.test(sl) && KO.test(sLast)) { bad.push(tok + ' (a Korean brief word takes an English last slot)'); continue; }
      continue;
    }
    if (!tok.includes('=') || slots.length < 4) { bad.push(tok + ' (write ORIGINAL=CORRECTED=STRENGTHENED=english, four slots are required)'); continue; }
    if (/FIXED-WORDS|CORRECTED-WORDS|SYNONYM-WORDS|ENGLISH-WORDS|[<>]/i.test(tok)) { bad.push(tok + ' (a <...> placeholder was pasted as is: write each slot yourself)'); continue; }
    if (ownerVerbatim.length > 0 && !ownerVerbatim.includes(slots[0].toLowerCase().replace(/-{2,}/g, '-'))) { bad.push(tok + ' (paste the owner sentence whole: the first slot is the owner sentence with every whitespace turned into a hyphen and every other character kept)'); continue; }
    const lastMsgRoot = testV2LastSlotMsg(slots[0], slots[slots.length - 1]);
    if (lastMsgRoot) { bad.push(tok + lastMsgRoot); continue; }
    let filler = false;
    for (let i = 1; i < slots.length - 1; i++) { if (testV2FillerSlot(slots[i], slots.slice(0, i)) || (i === 2 && testV2EchoSlot(slots[2], slots[1]))) { filler = true; break; } }
    if (filler) { bad.push(tok + ' (pasted filler: the intent-strengthening slot is another slot plus a suffix; write a DIFFERENT phrase with the same meaning)'); continue; }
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
    // Korean spacing: an identical last slot refuses only when the word has a known typo correction (English branch unchanged).
    if (slots[slots.length - 1].toLowerCase() === left && (!leftKo || getV2Corrected(left) !== left)) copy = true;
    if (copy) {
      if (copyFix) bad.push(tok + ' (the corrected slot repeats the original with its particle or typo: write the corrected slot as ' + copyFix + ')');
      else bad.push(tok + ' (intent chain equals the original: the last slot is one different English word, e.g. in-order=in-order=sequence)');
      continue;
    }
    if (lost) { bad.push(tok + ' (same-language slot lost its modifier)'); continue; }
    if (lp.length >= 3) {
      let play = false;
      // 2026-11-22 (root 1122a): a digit-only piece (seat 1121) is never an owner word, so the ready line the lock prints omits it,
      // yet the owner sequence kept it and refused the lock's own line as wordplay. Neighbours are judged on word pieces only.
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
  // 2026-11-22 (C19): windowQueries also holds earlier REFUSED searches, so a clean search (no bad slot) must never hit this
  // branch -- it would refuse a search whose slots are all fine and leave no exit. Only a search with bad slots is judged here.
  if (bad.length > 0 && (windowQueries || []).length > 0 && fresh.length === 0 && !(bad.length === 0 && words.length > 0 && (selfHit / words.length) >= need) && miss.filter((w) => w !== '').length > 0) {
    let noNewMiss = miss.filter((w) => w !== '').slice(0, 12).join(' ');
    // an empty miss list never reaches this refusal: the condition above requires a non-empty name.
    return { Pass: false, Cov: cov, Reason: '[intent-lock] this search adds no new owner word -- name the words still missing: ' + noNewMiss + '.', Fresh: fresh.length };
  }
  const sessMiss = [];
  let sessCov = 1.0;
  const sessWords = [];
  for (const sw0 of sessionOwnerWords) {
    const sw1 = String(sw0).trim().toLowerCase();
    // The session side drops the sector function words exactly as the newest-message side does (ROOT F 2026-11-06,
    // Get-WkIntentLockV2.ps1 Test-WkV2SearchLine: a complete brief search was refused as Missing from earlier messages: on).
    if (sw1.length >= 2 && !sessWords.includes(sw1) && !SECTOR_STOP.includes(sw1)) sessWords.push(sw1);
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
    let r = "[intent-lock] the search did not yet cover the owner's words: the newest owner message and all his words are not yet named.";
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
      r += ' RETRY LINE, ONE PER OWNER SENTENCE (a sector writes each word as ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN, four slots, the strengthened slot with at least as many pieces as the original, e.g. selftest=selftest=self-check=self-test; replace every <...> yourself, the english slot carries the domain nouns a skill id or title would carry, e.g. token-optimization, reflex-healing, forced-like, intent-lock, never a paraphrase sentence, run it, read the top 3 skills it prints, then retry your call): wkappbot skill search ' + plainSet.slice(0, 16).map((x) => x + '=<corrected>=<strengthened>=<english-keyword-chain>').join(' ') + ' -> wkappbot skill read intent-lock';
    } else {
      r += ' RETRY LINE (copy this line, ' + FILL_HOW + ', run it, then read the top 3 skills it prints): ' + getV2RetryLine(query, words, sessionOwnerTexts.concat([ownerText]), priorQueries) + ' -> wkappbot skill read intent-lock';
    }
    return { Pass: false, Cov: cov, Reason: r, Fresh: fresh.length };
  }
  return { Pass: true, Cov: cov, Reason: 'search line covers the owner words', Fresh: fresh.length };
}

function getV2IntentTokens(query) {
  wkLap('intent-lock: getV2IntentTokens');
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
  wkLap('intent-lock: testV2TagCover');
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
        for (const t of tl) { if (t === k || t.split(/[\s_=-]+/).includes(k) || (t.length >= 3 && k.includes(t))) { hit = true; break; } }  // 2026-11-24: whole-word, a 2-letter piece no longer matches inside another word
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
  wkLap('intent-lock: testV2TagEditShape');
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
    for (const t of v.split(',')) { const s = t.trim().replace(/^[+]/, ''); if (s !== '') given.push(s); }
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
  wkLap('intent-lock: scanAccepted');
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
  wkLap('intent-lock: getV2LastAcceptedTs');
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
  wkLap('intent-lock: byTs');
  const x = String(a.Ts);
  const y = String(b.Ts);
  return x < y ? -1 : (x > y ? 1 : 0);
}

function getIntentPendingState(owners, queryRows, lastAcceptedTs) {
  wkLap('intent-lock: getIntentPendingState');
  const lastAcc = lastAcceptedTs || '';
  // Turn start = the newest real (non-queued) owner row. A queued row stamped after it arrived mid-turn
  // and waits for the next turn; queued rows before it stay pending (back-to-back turn-start rows all count).
  const ownAll = owners.slice().sort(byTs);
  const realRows = ownAll.filter((o) => !o.Queued);
  const turnStartTs = realRows.length ? String(realRows[realRows.length - 1].Ts) : '';
  const ownSorted = ownAll.filter((o) => !(o.Queued && turnStartTs && String(o.Ts) > turnStartTs));
  const qSorted = queryRows.slice().sort(byTs);
  // Texts already covered by a passing search: a re-delivered copy of one of them is not pending again.
  const coveredTexts = new Set();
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
      if (v.Pass) {
        lastPassTs = qTs; lastPassQuery = String(q.Query); lastFailQuery = ''; lastFailReason = '';
        for (const t of pendTexts) coveredTexts.add(t.trim());
      }
      else { lastFailQuery = String(q.Query); lastFailReason = String(v.Reason); }
    }
    prevQueries.push(String(q.Query));
  }
  const pendRows = ownSorted.filter((o) => String(o.Ts) > lastPassTs && String(o.Ts) > lastAcc && !coveredTexts.has(String(o.Text).trim())), pendingNow = pendRows.map((o) => String(o.Text));
  return { PendingQueries: topic.windowSince(qSorted, topic.oldestPendingTs(pendRows), '~'), PendingTexts: pendingNow,LastPassQuery: lastPassQuery, LastPassTs: lastPassTs, LastFailQuery: lastFailQuery, LastFailReason: lastFailReason };
}

const SEARCH_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+search\s+(.+)$/is;
const EDIT_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+edit\s+\S+\s+(.*)$/is;
const CREATE_RX = /^\s*wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+skill\s+(?:contribute|add|new|create)\b/i;
const FREE_RX = /^\s*(?:wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+(?:skill|file\s+read)\b|wkhippo\b|wkroot(?:\.cmd)?\s+roots\b|(?:pwsh|powershell)\s+-NoProfile\s+-File\s+\S*wk-stop-lint\.ps1(?:\s[^;&|<>]*)?$)/i; // ps1 twin: Get-WkIntentLockV2.ps1 $free carries the same wk-stop-lint branch
const FREE_RX_NO_CD = FREE_RX;
const CD_RX = /^\s*cd\s+["']?[^\s;&|"']+["']?\s*$/;
// The base directory the cd-free rule resolves from: the payload cwd, else the repo root, else process.cwd() (the last fallback).
function cdBaseDir(o) {
  wkLap('core: cdBaseDir');
  for (const c of [o.cwd, o.repoRoot]) {
    if (!c) continue;
    try { if (fs.statSync(String(c)).isDirectory()) return String(c); } catch (_) { /* not a directory: try the next */ }
  }
  return process.cwd();
}

// 2026-11-17 (intent-diet): a refusal the lock already printed since the newest owner message is repeated as ONE line,
// and a first refusal is short. The verdict is unchanged: both forms are refusals. repeatCount comes from gather.js.
// 2026-11-17 (repeat-fix): the repeat line names only the words no earlier search gave a WORD= slot, and quotes the
// last refusal clause so a sector sees why its search failed. Text only: the verdict is decided before this runs.
// 2026-11-17 (first-fix): the first refusal carries the getV2RetryLine chain line again (a ROOT fills it and runs it), and
// both refusal forms carry ONE fixed shape line after the search. Text only: the verdict is decided before this runs.
function shapeLine() {
  wkLap('intent-lock: shapeLine');
  // The English slot is scored against skill id, title and description, so it carries their domain nouns, never a sentence.
  const engSlot = '; the english slot carries the domain nouns a skill id or title would carry, e.g. token-optimization, reflex-healing, forced-like, intent-lock, never a paraphrase sentence (skill search scores the english slot; korean can score 0)';
  return wkV2PlainOk
    ? 'shape: ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN, a modifier paired with its next word' + engSlot
    : 'shape: ORIGINAL=CORRECTED=STRENGTHENED=ENGLISH-KEYWORD-CHAIN, a modifier paired with its next word' + engSlot;
}

function repeatRefusalLine(o, pendWords) {
  wkLap('core: repeatRefusalLine');
  if (!(Number(o.repeatCount) >= 1)) return '';
  const qs = (o.pendingQueries || o.allQueries || []).map(String);
  const slotted = (w) => qs.some((q) => new RegExp('(^|\\s)' + String(w).replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '=', 'i').test(q));
  let unc = pendWords.filter((w) => !slotted(w));
  if (unc.length === 0) unc = pendWords;
  const shape = 'ORIGINAL=CORRECTED=STRENGTHENED=english';
  let line = '[intent-lock] still missing: ' + unc.slice(0, 14).join(' ') + '. Write each keyword of ONE owner sentence as ' + shape + ', ONE wkappbot skill search per owner sentence (intent-lock step 1). ' + shapeLine();
  const fr = String(o.lastFailReason || '').replace(/[\r\n]+/g, ' ');
  const at = fr.indexOf('Refused:');
  if (at >= 0) line += '. Last search refused: ' + fr.slice(at, at + 160); else if (fr) line += '. ' + road.failNote(fr).replace(/^\[intent-lock\] /, '').replace(/ -> wkappbot skill read intent-lock$/, '');
  return line + road.roadLine(o.pendingTexts, SECTOR_STOP) + ' -> wkappbot skill read intent-lock';
}

function firstRefusalLine(o, pendWords) {
  wkLap('core: firstRefusalLine');
  const tail = ' -> wkappbot skill read intent-lock';
  if (wkV2PlainOk) {
    // 2026-11-23 (owner, seat 1123): a sector gets the same one-token-per-sentence READY LINE as a ROOT, built from its Goal text.
    const ready = road.roadLine(o.pendingTexts, SECTOR_STOP);
    if (ready) return '[intent-lock] no skill search yet.' + ready + '. ' + shapeLine() + tail;
    return '[intent-lock] no skill search yet. Search once, replacing each <syn> (a corrected word, a strengthened phrase, then an English chain): wkappbot skill search ' + pendWords.slice(0, 14).map((w) => w + '=<syn>=<syn>=<syn>').join(' ') + '. ' + shapeLine() + tail;
  }
  const all = o.allQueries || [];
  let lastTry = '';
  if (all.length > 0) { const lq = String(all[all.length - 1]); if (lq.toLowerCase() !== String(o.lastPassQuery || '').toLowerCase()) lastTry = lq; }
  const line = getV2RetryLine(lastTry, pendWords, o.pendingTexts || [], []);
  return '[intent-lock] no passing search yet. Fill every <...> and run: ' + line + '. ' + shapeLine() + road.roadLine(o.pendingTexts, SECTOR_STOP) + tail;
}

function getIntentLockV3Decision(o) {
  wkLap('intent-lock: getIntentLockV3Decision'); lastSearchNote = '';
  const toolName = o.toolName;
  const command = String(o.command || '');
  const filePath = String(o.filePath || '');
  const tags = o.tags || [];
  const windowQueries = o.windowQueries || [];
  const lastPassQuery = String(o.lastPassQuery || '');
  let pendWords = uniqueList([].concat(...(o.pendingTexts || []).map((t) => getV2OwnerWords(t))));
  pendWords = pendWords.filter((w) => !SECTOR_STOP.includes(String(w).toLowerCase())); // 2026-11-19 bug 2: the stop list applies in full mode too
  const isShell = /^(Bash|PowerShell)$/i.test(toolName);
  const sm = SEARCH_RX.exec(command);
  if (isShell && CREATE_RX.test(command) && ((pendWords.length > 0) || (lastPassQuery && !testV2TagCover(lastPassQuery, tags).Pass))) {
    return '[intent-lock] skill creation is refused while the intent lock is unpassed (owner 2026-10-25). Leave a TODO step on the nearest existing skill or on intent-lock now (wkappbot skill edit ID --add-step "TODO: create skill X for ..."), then try to pass the lock with a search and reads, and create the skill only after it passes. -> wkappbot skill read intent-lock';
  }
  if (isShell && pendWords.length > 0) { const mvRefusal = road.moveRefusal(command); if (mvRefusal) return mvRefusal; } // 2026-11-19 review order: a skill step move waits for the lock
  let free = (isShell && (FREE_RX.test(command) || skillAccess.isFamilySkillRead(command)));
  if (!free && isShell && CD_RX.test(command)) {
    const target = command.replace(/^\s*cd\s+["']?|["']?\s*$/g, '');
    if (fs.existsSync(path.join(path.resolve(cdBaseDir(o), target), '.git'))) free = true;
  }
  if (!free && /^(Edit|Write|MultiEdit)$/i.test(toolName) && /[\/\\]\.tmp[\/\\]/i.test(judgedPath(filePath, o.repoRoot) + ' ' + command)) free = true;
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
      const v = testV2SearchLine({ query: q, ownerWords: pendWords, ownerText: (o.pendingTexts || []).join(' '), ownerTexts: o.pendingTexts || [], sessionOwnerTexts: o.allOwnerTexts || [], priorQueries: o.allQueries || [], sessionOwnerWords: sessW, windowQueries: windowQueries.filter((x) => String(x).toLowerCase() !== q.toLowerCase()) });
      if (v.Pass) return '';
      lastSearchNote = road.failNote(v.Reason); if (v.Fresh > 0 && !/ refused: /i.test(v.Reason)) return '';
      // 2026-11-12 (ROOT 3, spokesman-approved): the lock must never refuse its own remedy. A search that does not cover
      // 77 percent still RUNS (it prints the top skills); the pass is judged from the transcript, not by refusing the call.
      return '';
    }
    if (free) return '';
    const rep = repeatRefusalLine(o, pendWords);
    if (rep) return rep;
    if (wkV2PlainOk) return firstRefusalLine(o, pendWords);
    const sp = topic.splitRefusal({ pendingTexts: o.pendingTexts || [], queries: o.pendingQueries || o.allQueries || [], fillHow: FILL_HOW });
    if (sp) return /-> wkappbot skill read intent-lock\s*$/.test(sp) ? sp.replace(/( -> wkappbot skill read intent-lock)\s*$/, (m0, a1) => road.roadLine(o.pendingTexts, SECTOR_STOP) + a1) : sp + road.roadLine(o.pendingTexts, SECTOR_STOP);
    return firstRefusalLine(o, pendWords);
  }
  if (lastPassQuery) {
    const tc = testV2TagCover(lastPassQuery, tags);
    // 2026-11-14 spokesman 1114 (item H): a sector's goal words are task words no skill carries, so after its one passing search the read-coverage arm refused every later call; for a sector the passing search is the whole gate.
    if (!tc.Pass && !free && !wkV2PlainOk) {
      let who = 'the skills read this session';
      if (o.compacted) who = 'the skills read since the newest compaction (reads before it no longer count)';
      // Read arm (owner 2026-11-19): when the passing search printed its top seven, the refusal names them: only those reads count.
      const topNames = (o.readTop7 && o.readTop7.length) ? ' (' + o.readTop7.join(', ') + '; a read of any other skill does not count)' : '';
      const fmt = ' the search did not yet cover the intent tokens of your last passing search. NEXT STEP: run wkappbot skill read ID for the top skills that search printed' + topNames + '; if no skill honestly carries a token, tag the governing skill with it in the shape CORRECTED-CHAIN=ENGLISH-CHAIN (a tag matching ANY slot after the first covers the chain), by wkappbot skill edit ID --add-tag CORRECTED=ENGLISH (--add-tag keeps the existing tags): ' + tc.Missing.slice(0, 12).join(' ') + ' NEVER create a new skill to pass this gate (owner 2026-10-25: a tag-only skill is junk); if the tag edit on the governing skill is refused, tell the owner that refusal in one line and keep working on what the gate allows. -> wkappbot skill read intent-lock';
      return '[intent-lock] ' + who + fmt;
    }
  }
  return '';
}

function getIntentLockV2Decision(o) {
  wkLap('intent-lock: getIntentLockV2Decision');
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
    if (testV2SearchLine({ query: all[i], ownerWords, ownerText, ownerTexts: [ownerText], sessionOwnerTexts: priorOwnerTexts, priorQueries: pri, sessionOwnerWords: sessW }).Pass) { passQ = String(all[i]); break; }
  }
  let tc = null;
  if (passQ) { tc = testV2TagCover(passQ, tags); if (tc.Pass) return ''; }
  const isShell = /^(Bash|PowerShell)$/i.test(toolName);
  const sm = SEARCH_RX.exec(command);
  if (isShell && sm) {
    const v = testV2SearchLine({ query: sm[1], ownerWords, ownerText, ownerTexts: [ownerText], sessionOwnerTexts: priorOwnerTexts, priorQueries: all, sessionOwnerWords: sessW });
    if (v.Pass) return '';
    return String(v.Reason);
  }
  if (isShell && /^\s*(?:wkappbot(?:-core)?(?:\.exe)?(?:\s+--\S+(?:\s+\S+)?)*\s+(?:skill|file\s+read)\b|wkhippo\b|wkroot(?:\.cmd)?\s+roots\b|(?:pwsh|powershell)\s+-NoProfile\s+-File\s+\S*wk-stop-lint\.ps1(?:\s[^;&|<>]*)?$)/i.test(command)) return '';
  if (/^(Edit|Write|MultiEdit)$/i.test(toolName) && /[\/\\]\.tmp[\/\\]/i.test(judgedPath(filePath, o.repoRoot) + ' ' + command)) return '';
  if (/^(Edit|Write|MultiEdit)$/i.test(toolName) && /\.md$/i.test(String(filePath || '').trim())) return '';
  if (/^(Agent|Task|SendMessage|mcp__claude-code-remote__create_session|mcp__claude-code-remote__send_message)$/i.test(toolName)) return '';
  if (!passQ) {
    return "[intent-lock] no skill search since the owner's newest message yet covers his words. " + (o.lastFailReason ? 'Your last search was refused because: ' + String(o.lastFailReason).replace(/[\r\n]+/g, ' ') + ' ' : '') + "FILL-IN LINE: copy this line, " + FILL_HOW + ', run it, then read the top 3 skills it prints: ' + getV2ChainTemplate(ownerWords) + ' -> wkappbot skill read intent-lock';
  }
  return "[intent-lock] the skills read this session do not yet cover your search's tokens. Read the skills it found, or tag the governing skill honestly with: " + tc.Missing.slice(0, 12).join(' ') + ' NEVER create a new skill to pass this gate (owner 2026-10-25: a tag-only skill is junk); if the tag edit on the governing skill is refused, tell the owner that refusal in one line and keep working on what the gate allows. -> wkappbot skill read intent-lock';
}

function getIntentTags(ids, skillRoots) {
  wkLap('intent-lock: getIntentTags');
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

function setSectorMode(flag) {
  wkLap('intent-lock: setSectorMode');
  wkV2PlainOk = !!flag;
  return wkV2PlainOk;
}

module.exports = { RELAY_RX,
  setSectorMode,
  getIntentToolClass,
  getV2RawPieces,
  getV2OwnerWords,
  getV2Tokens,
  getV2Near: testV2Near,
  getV2Corrected,
  getV2RetryLine,
  testV2SearchLine,
  testV2TagCover,
  testV2TagEditShape,
  getV2LastAcceptedTs,
  getIntentPendingState,
  getIntentLockV3Decision, getSearchNote: () => lastSearchNote, resetSearchNote: () => { lastSearchNote = ''; },
  getIntentLockV2Decision,
  getIntentTags,
  roundHalfEven,
  uniqueList,
  SEARCH_RX,
  EDIT_RX,
  CREATE_RX,
  FREE_RX,
  CD_RX,
};
