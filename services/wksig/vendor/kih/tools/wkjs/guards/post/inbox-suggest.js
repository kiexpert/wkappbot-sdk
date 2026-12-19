'use strict';
// .tmp/post-ports/inbox-suggest.js -- PROTO (not wired). JS twin of the DECISION in two PostToolUse duties of
// tools/wkharness-claude-post.ps1, the duties that run on lines 814 and 815:
//   D1 live root inbox context  line 814 -> Get-WkRootLiveInboxContext, tools/wkroot-inbox-live.ps1 lines 2-54
//                                           (which calls Peek-WkRootInbox, tools/wkroot-send.ps1 lines 211-223)
//   D2 skill-like suggestion    line 815 -> Get-WkSkillLikeSuggestion, tools/Get-WkSkillLikeSuggestion.ps1 lines 1-134
// Event: post. Print-only: check() returns {context: string[]}; the caller joins the strings with ' | ' as the ps1 does.
// D1 is NOT read-only in the ps1. Despite its "peek-only" header, it creates the delivered folder, rewrites the
// announced-hash file and appends an audit line. This port decides only: the wired caller performs those writes,
// using announceRecord() after check() returns. D2 reads nothing but the payload and writes nothing.
// Every read goes through ctx: ctx.env, ctx.inboxDir, ctx.newline, ctx.peekInbox(sid), ctx.readAnnounced(sid).
// Fail-open: any throw inside one duty drops only that duty; check() never throws.
// .NET semantics ported (audit 1214, each pinned by inbox-suggest.selftest.js):
//   D1  Select-Object -Unique is CASE-SENSITIVE (the old port lower-cased); .Trim() and the blank-line test use the .NET
//       white-space set (U+0085 yes, U+FEFF no); the announced hash is compared with -eq, so case-insensitively; each inbox
//       file is read by [IO.File]::ReadAllText, which drops the UTF-8 BOM that Add-WkRootInbox writes when it creates the
//       file ([Text.Encoding]::UTF8 has a preamble), so a U+FEFF at the start of the text or of a line is dropped here;
//       announceRecord() pads a millisecond ISO time to the 7 fraction digits of DateTime.ToString('o').
//   D2  Get-wkharnessCommandText in full (CommandLine, command, prompt, content, file_path; input object tool_input, else
//       input, else arguments; top-level fallback; case-insensitive keys; [string] of an array joins with spaces);
//       tool_response keys case-insensitive, with member enumeration over an array response; -notmatch '\[SKILL\]' is
//       case-insensitive; (?m)^ matches only after \n; '.' in the step pattern matches \r (so CRLF output works); \s, \d,
//       \b are the Unicode .NET classes.
// KNOWN DIFFERENCES left (exotic only): Select-Object -Unique and String.IndexOf('//why:') compare with the current culture,
//   so canonically equal strings (composed vs decomposed accents, ignorable code points) collapse or match in .NET and not
//   here; ToLowerInvariant vs JS toLowerCase differ for final sigma and dotted I; case folding of non-ASCII look-alikes under
//   (?i); a U+FEFF typed at the very start of a message line is dropped (taken for the next file's BOM); a UTF-16 inbox file
//   is decoded by the runner's peek seam as UTF-8 (the ps1 writer always uses UTF-8); WKROOT_LIVE_MODULE_OVERRIDE (a ps1 test
//   hook that swaps the module) is not read.
// Outside this twin (runner and inbox-actions seams, reported, not changed here): the ps1 creates the delivered audit file
//   with a UTF-8 BOM (AppendAllText with [Text.Encoding]::UTF8) and the executor appends without one; the ps1 announces
//   nothing when its own writes throw, the runner prints first and writes after.
// order: placeholder 91. ROOT sets the real slot against the post-hook order table before wiring.

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const crypto = require('crypto');
const path = require('path');

const TAG = 'inbox-suggest';
// ps1 joins with [Environment]::NewLine (CRLF on Windows); the stored announced hashes were built with it.
const DEFAULT_NEWLINE = '\r\n';

// .NET regex classes as JS u-mode class contents (wrap in [...]).
const WS = '\\t\\n\\v\\f\\r\\x85\\p{Z}';                 // .NET \s and Char.IsWhiteSpace
const WORD = '\\p{L}\\p{Mn}\\p{Nd}\\p{Pc}\\u200C\\u200D';      // .NET \b word chars (\w plus ZWNJ, ZWJ)
const S = '[' + WS + ']';
const NOT_WORD_AFTER = '(?![' + WORD + '])';                  // \b after a word char
const NOT_WORD_BEFORE = '(?<![' + WORD + '])';                // \b before a word char
const BOL = '(?<![^\\n])';                                     // .NET (?m)^ : start of input or after \n only
const WS_RUN_RE = new RegExp(S + '+', 'u');                    // -split '\s+'

// D2 patterns, one per ps1 line. Lines 12, 15, 27, 23/55, 76, 85, 113, 119 of Get-WkSkillLikeSuggestion.ps1.
const LIKE_CMD_RE = new RegExp('wkappbot(?:-core)?(?:\\.exe)?' + S + '+skill' + S + '+read' + NOT_WORD_AFTER, 'iu');
const LIKE_ID_RE = new RegExp('wkappbot(?:-core)?(?:\\.exe)?' + S + '+skill' + S + '+read' + S + '+([A-Za-z0-9_-]+)', 'iu');
const SKILL_MARK_RE = /\[SKILL\]/i;                            // -notmatch is case-insensitive
const STEP_HEAD_RE = new RegExp(BOL + S + '*(\\p{Nd}+)\\.' + S + '+', 'gu');
const KEEP_RE = new RegExp('--keep' + S + '+[\'"]?([^\'"' + WS + ']+)', 'giu');
const LABEL_RE = new RegExp(NOT_WORD_BEFORE + '(?:DECISION|ABSOLUTE' + S + '+RULE' + S + '+\\p{Nd}+|REFLEX|WHEN):' + S + '*', 'giu');
const TODO_RE = new RegExp('^(?:TODO|NOTE)' + NOT_WORD_AFTER, 'iu');
const SENTENCE_SPLIT_RE = new RegExp('(?<=[.!?])' + S + '+', 'u');
const PAREN_WORD_RE = /^[()[\]{}]+$/;
const TRIM_HEAD_RE = new RegExp('^' + S + '+', 'u');
const TRIM_TAIL_RE = new RegExp(S + '+$', 'u');
const BOM_RE = /(^|\n)\uFEFF/g;

// String.Trim(): the .NET white-space set, not the JS one.
function netTrim(text) {
  wkLap('inbox-suggest: netTrim');
  return String(text).replace(TRIM_HEAD_RE, '').replace(TRIM_TAIL_RE, '');
}

// -split '\s+' | Where-Object { $_ }
function netWords(text) {
  wkLap('inbox-suggest: netWords');
  return String(text).split(WS_RUN_RE).filter((w) => w !== '');
}

// Lines of the output the ps1 treats as one step: "N. text" up to the next numbered line or label.
// The ps1 matches it with IgnoreCase (RegexOptions value 1) and (?m); '.' is [^\n] in .NET, so a CR stays in the capture.
function stepText(out, n) {
  wkLap('inbox-suggest: stepText');
  const re = new RegExp(BOL + S + '*' + n + '\\.' + S + '+([^\\n]+?)(?=\\n' + S + '*(?:\\p{Nd}+\\.|Require:|Expect:|Author:|[^' + WS + ']))', 'iu');
  const m = re.exec(out);
  return m ? m[1] : null;
}

// Literal, case-sensitive count, as the ps1 [regex]::Matches over an escaped fragment.
function countOccurrences(text, needle) {
  wkLap('inbox-suggest: countOccurrences');
  if (!needle) return 0;
  return text.split(needle).length - 1;
}

// D1 helpers ------------------------------------------------------------------

// [IO.File]::ReadAllText drops the BOM of each inbox file; every file ends with a newline, so a BOM sits at a line start.
function stripBoms(text) {
  wkLap('inbox-suggest: stripBoms');
  return String(text || '').replace(BOM_RE, '$1');
}

// Select-Object -Unique over the non-blank lines: case-SENSITIVE (PowerShell documents it; 7.4 added -CaseInsensitive);
// blank lines (by .NET Trim) are dropped first, and untrimmed lines are compared as they are.
function dedupLines(text) {
  wkLap('inbox-suggest: dedupLines');
  const seen = new Set();
  const out = [];
  for (const raw of stripBoms(text).split(/\r?\n/)) {
    if (!netTrim(raw)) continue;
    if (seen.has(raw)) continue;
    seen.add(raw);
    out.push(raw);
  }
  return out;
}

// Count, first line (cut to 77 chars plus '...' when longer than 80) and the joined text the ps1 hashes.
function inboxSummary(text, newline) {
  wkLap('inbox-suggest: inboxSummary');
  const lines = dedupLines(text);
  const joined = netTrim(lines.join(newline));
  let first = lines.length ? netTrim(lines[0]) : '';
  if (first.length > 80) first = first.substring(0, 77) + '...';
  return { count: lines.length, firstLine: first, joined: joined };
}

// SHA1 of the joined text, upper-case hex without dashes, as ps1 line 40 builds it.
function announceHash(text, newline) {
  wkLap('inbox-suggest: announceHash');
  const joined = inboxSummary(text, newline || DEFAULT_NEWLINE).joined;
  return crypto.createHash('sha1').update(Buffer.from(joined, 'utf8')).digest('hex').toUpperCase();
}

// What the wired caller must WRITE after check() returns (the ps1 does these writes inline at lines 33-47).
// Nothing here touches the disk. nowIso is passed in so the module reads no clock.
function announceRecord(sessionId, text, nowIso, newline) {
  wkLap('inbox-suggest: announceRecord');
  const nl = newline || DEFAULT_NEWLINE;
  const sum = inboxSummary(text, nl);
  return {
    seenFile: sessionId + '.announced',
    seenContent: announceHash(text, nl),
    deliveredFile: sessionId + '.txt',
    auditLine: '[' + roundTripIso(nowIso) + '] ' + sum.joined + nl,
  };
}

// [DateTime]::UtcNow.ToString('o') prints 7 fraction digits; a JS toISOString() time has 3, padded here with zeros.
function roundTripIso(iso) {
  wkLap('inbox-suggest: roundTripIso');
  return String(iso).replace(/\.(\d{3})Z$/, '.$10000Z');
}

// ps1 lines 814 candidates: WKROOT_SESSION_ID, WKROOT_RESUME_ID, then payload session_id; blanks and repeats dropped.
function sessionCandidates(payload, env) {
  wkLap('inbox-suggest: sessionCandidates');
  const e = env || {};
  const sk = ciKey(payload, 'session_id');
  const raw = [e.WKROOT_SESSION_ID, e.WKROOT_RESUME_ID, sk === undefined ? '' : psString(payload[sk])];
  const out = [];
  for (const v of raw) {
    const s = v == null ? '' : String(v);
    if (s && out.indexOf(s) < 0) out.push(s);
  }
  return out;
}

// One session: peek text, announce-once suppression, then the printed line. Returns '' when silent.
// The peek reader must return the ps1 Peek-WkRootInbox result: the full-id file and the 8-char-prefix file, concatenated.
function liveInboxFor(sessionId, ctx) {
  wkLap('inbox-suggest: liveInboxFor');
  if (!sessionId) return '';
  const raw = typeof ctx.peekInbox === 'function' ? String(ctx.peekInbox(sessionId) || '') : '';
  if (!netTrim(stripBoms(raw))) return '';
  const nl = ctx.newline || DEFAULT_NEWLINE;
  const hash = announceHash(raw, nl);
  const announced = typeof ctx.readAnnounced === 'function' ? String(ctx.readAnnounced(sessionId) || '') : '';
  if (netTrim(announced.replace(/^\uFEFF/, '')).toLowerCase() === hash.toLowerCase()) return '';   // ReadAllText(..).Trim() -eq
  const sum = inboxSummary(raw, nl);
  const inboxFile = path.join(ctx.inboxDir, sessionId + '.txt');
  return '[inbox] ' + sum.count + ' queued message(s) for you -- read ' + inboxFile + '; first: ' + sum.firstLine;
}

function liveInboxContext(payload, ctx) {
  wkLap('inbox-suggest: liveInboxContext');
  if (!payload) return '';
  for (const sid of sessionCandidates(payload, ctx.env)) {
    const t = liveInboxFor(sid, ctx);
    if (t) return t;
  }
  return '';
}

// D2 helpers ------------------------------------------------------------------

// PowerShell truthiness: an array is false when empty, its element's truthiness when it has one element, else true.
function psTruthy(v) {
  wkLap('inbox-suggest: psTruthy');
  if (Array.isArray(v)) return v.length === 0 ? false : (v.length === 1 ? psTruthy(v[0]) : true);
  return Boolean(v);
}

// PowerShell [string] cast of a ConvertFrom-Json value: an array joins its elements with a space ($OFS).
function psString(v) {
  wkLap('inbox-suggest: psString');
  if (v === null || v === undefined) return '';
  if (typeof v === 'boolean') return v ? 'True' : 'False';
  if (Array.isArray(v)) return v.map((x) => (Array.isArray(x) ? 'System.Object[]' : psString(x))).join(' ');
  if (typeof v === 'object') {
    const keys = Object.keys(v);
    return keys.length ? '@{' + keys.map((k) => k + '=' + (Array.isArray(v[k]) ? 'System.Object[]' : psString(v[k]))).join('; ') + '}' : '';
  }
  return String(v);
}

// PSObject.Properties[name]: the key is matched case-insensitively (an exact key wins).
function ciKey(source, key) {
  wkLap('inbox-suggest: ciKey');
  if (!source || typeof source !== 'object' || Array.isArray(source)) return undefined;
  if (Object.prototype.hasOwnProperty.call(source, key)) return key;
  const low = String(key).toLowerCase();
  return Object.keys(source).find((k) => k.toLowerCase() === low);
}

// $obj.$name: a property of an object, or member enumeration over an array (values of the elements that have it).
function member(obj, name) {
  wkLap('inbox-suggest: member');
  if (Array.isArray(obj)) {
    const vals = [];
    for (const el of obj) { const k = ciKey(el, name); if (k !== undefined && el[k] !== null && el[k] !== undefined) vals.push(el[k]); }
    return vals.length === 0 ? undefined : (vals.length === 1 ? vals[0] : vals);
  }
  const k = ciKey(obj, name);
  return k === undefined ? undefined : obj[k];
}

// Get-wkharnessInputValue (tools/wkharness-common-utils.ps1:104-131).
function inputValue(payload, name) {
  wkLap('inbox-suggest: inputValue');
  let obj = null;
  for (const n of ['tool_input', 'input', 'arguments']) {
    const k = ciKey(payload, n);
    if (k !== undefined && psTruthy(payload[k])) { obj = payload[k]; break; }
  }
  const order = [[obj, name], [payload, name]];
  if (name === 'file_path' || name === 'path') {
    for (const alt of ['AbsolutePath', 'TargetFile', 'path', 'absolute_path', 'file_path']) order.push([obj, alt], [payload, alt]);
  }
  for (const [src, n] of order) {
    const k = ciKey(src, n);
    if (k === undefined) continue;
    const v = src[k];
    if (v !== null && v !== undefined && psString(v) !== '') return v;
  }
  return undefined;
}

// Get-wkharnessCommandText (tools/wkharness-common-utils.ps1:134-141): the first truthy of five names, as [string].
function commandText(payload) {
  wkLap('inbox-suggest: commandText');
  if (!payload || typeof payload !== 'object') return '';
  for (const name of ['CommandLine', 'command', 'prompt', 'content', 'file_path']) {
    const v = inputValue(payload, name);
    if (psTruthy(v)) return psString(v);
  }
  return '';
}

// Returns the two-line suggestion (like line, then read line), or '' when the duty stays silent.
function skillLikeSuggestion(command, output) {
  wkLap('inbox-suggest: skillLikeSuggestion');
  const cmd = String(command || '');
  const out = String(output || '');
  if (!cmd || !out) return '';
  if (!LIKE_CMD_RE.test(cmd)) return '';
  const idm = LIKE_ID_RE.exec(cmd);
  if (!idm) return '';
  const skillId = idm[1];
  if (!SKILL_MARK_RE.test(out)) return '';
  const stepNums = [...out.matchAll(STEP_HEAD_RE)].map((m) => m[1]);
  if (stepNums.length < 3) return '';
  const keepWords = [...cmd.matchAll(KEEP_RE)].map((m) => m[1].toLowerCase());
  let stepNumber = '1';
  if (keepWords.length > 0) {
    let best = -1;
    for (const n of stepNums) {
      const st = stepText(out, n);
      if (st === null) continue;
      const low = st.toLowerCase();
      let score = 0;
      for (const kw of keepWords) if (low.indexOf(kw) >= 0) score++;
      if (score > best) { best = score; stepNumber = n; }
    }
  }
  const raw = stepText(out, stepNumber);
  if (raw === null) return '';
  let text = netTrim(raw);
  if (!text) return '';
  const whyIdx = text.indexOf('//why:');
  if (whyIdx >= 0) {
    const before = netTrim(text.substring(0, whyIdx));
    if (netWords(before).length < 10) return '';
    text = before;
  }
  if (stepNumber === '1' && TODO_RE.test(text)) return '';
  let fragStart = 0;
  const labels = [...text.matchAll(LABEL_RE)];
  if (labels.length > 0) fragStart = labels[0].index + labels[0][0].length;
  const sentence = netTrim(text.substring(fragStart).split(SENTENCE_SPLIT_RE)[0]);
  const words = netWords(sentence).filter((w) => !PAREN_WORD_RE.test(w));
  let frag = '';
  if (words.length >= 6 && words.length <= 12) {
    frag = words.join(' ');
  } else if (words.length > 12) {
    let first = words.slice(0, 12);
    let cut = -1;
    for (let wi = 3; wi < 12; wi++) if (/[,;:]$/.test(first[wi])) cut = wi;
    if (cut >= 0) first = first.slice(0, cut + 1);
    frag = first.join(' ').replace(/[,;:]+$/, '');
  } else if (words.length > 0) {
    frag = words.join(' ');
  }
  if (!frag) return '';
  if (frag.indexOf('"') >= 0 || frag.indexOf('`') >= 0 || frag.indexOf("'") >= 0) return '';
  if (/^['"]/.test(frag)) return '';
  if (countOccurrences(out, frag) !== 1) return '';
  const firstFour = String(frag).split(WS_RUN_RE).slice(0, 4).join(' ').toLowerCase();
  const why = 'will follow: ' + firstFour;
  const like = 'wkappbot skill edit ' + skillId + ' --like "' + frag + '" --why "' + why + '"' +
    '  # no sentence helped? then correct the stale step of ' + skillId +
    ' for those who come after (skill edit with find and replace)';
  const read = "wkappbot skill read " + skillId + " --keep '" + frag + "'";
  return like + '\n' + read;
}

// ps1 lines 815: output comes from tool_response.output, .stdout or .content, else a bare string response.
function suggestionFromPayload(payload) {
  wkLap('inbox-suggest: suggestionFromPayload');
  const p = payload || {};
  const rk = ciKey(p, 'tool_response');
  const resp = rk === undefined ? undefined : p[rk];
  let out = '';
  for (const f of ['output', 'stdout', 'content']) {
    if (!out && psTruthy(resp) && resp && typeof resp === 'object') {
      const v = member(resp, f);
      if (psTruthy(v)) out = psString(v);
    }
  }
  if (!out && typeof resp === 'string') out = resp;
  return skillLikeSuggestion(commandText(p), out);
}

module.exports = {
  name: TAG,
  event: 'post',
  tag: TAG,
  order: 91,
  check(payload, ctx) {
    wkLap('inbox-suggest: check');
    if (!payload) return { context: [] };
    const out = [];
    const c = ctx || {};
    const run = (fn) => {
      wkLap('inbox-suggest: run');
      try { const t = fn(); if (t) out.push(String(t)); } catch (_) { /* fail-open per duty */ }
    };
    run(() => liveInboxContext(payload, c));
    run(() => suggestionFromPayload(payload));
    return { context: out };
  },
  _internals: { dedupLines, inboxSummary, announceHash, announceRecord, roundTripIso, sessionCandidates, liveInboxFor,
    liveInboxContext, stepText, countOccurrences, commandText, inputValue, member, ciKey, psString, psTruthy, netTrim, netWords,
    stripBoms, skillLikeSuggestion, suggestionFromPayload },
};
