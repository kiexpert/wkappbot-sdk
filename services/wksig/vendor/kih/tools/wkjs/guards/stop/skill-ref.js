'use strict';
// skill-ref-mod.js -- CommonJS port of the skill-ref Stop guard. Zero npm deps. ASCII only.
// Ported from (PowerShell):
//   tools/wkharness-claude-stop/Test-WkStopGates.ps1 lines 760-944: function Test-WkStopSkillRef -> stopSkillRef
//   tools/wkharness-claude-stop.ps1 lines 690-727: the skill-ref SEAM and CIRCUIT BREAKER -> check, citeBreaker
// NOT PORTED (phase 3): Get-WkStopAllFailures, the all-failures append inside the breaker block.
// NOT PORTED: the stop-loop log lines (Add-Content to stopLogPath); this port has no log path.
// Protos used, required by resolver (never edited here):
//   skillref-lib  -- library half (lines 1-538 of Test-WkStopGates.ps1 + skill-root helpers)
//   stop-predicates -- paragraph predicates (Test-WkStopSkillDistinct .. loopNudge)
// Caches and breaker files carry the wkjs- prefix, never the ps1 names.
// FAIL OPEN: any throw returns pass true (stopSkillRef) or null (check, citeBreaker).

let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}

const fs = require('fs');
const os = require('os');
const path = require('path'); let LR = null; try { LR = require('./loop-release'); } catch (_) { LR = null; } let RL = null; try { RL = require('./reflex-light'); } catch (_) { RL = null; } // owner 2026-11-19: user-install light check

function resolveProto(base) {
  wkLap('resolveProto');
  const tries = [path.join(__dirname, base + '.js'), path.join(__dirname, base + '.js.txt')];
  for (const t of tries) { if (fs.existsSync(t)) return t; }
  return null;
}

let LIB = null;
let PRED = null;
let PROTO_ERR = '';
let NT = null; // notification-only turn verdict (owner 2026-11-16): a wake-up with no newer owner message skips every skill-ref gate
try { const ntPath = resolveProto('notification-turn'); if (ntPath) NT = require(ntPath); } catch (_) { NT = null; }
try {
  const libPath = resolveProto('skillref-lib');
  const predPath = resolveProto('stop-predicates');
  if (!libPath || !predPath) throw new Error('proto not found beside this module');
  LIB = require(libPath);
  PRED = require(predPath);
} catch (e) {
  PROTO_ERR = String(e && e.message);
}

function findRepoRoot() {
  wkLap('findRepoRoot');
  let d = __dirname;
  for (let i = 0; i < 12; i++) {
    if (fs.existsSync(path.join(d, 'tools'))) return d;
    const up = path.dirname(d);
    if (up === d) break;
    d = up;
  }
  return null;
}

// ADAPTER (inside this module only): the predicates read lib.repoRoot, which the library does not export.
// It is the same walk-up the library uses. No other field is adapted: the library shapes match the predicates.
const ADAPTED = LIB ? Object.assign({}, LIB, { repoRoot: findRepoRoot() }) : null;

function fileExists(p) {
  wkLap('fileExists');
  try { return !!p && fs.existsSync(p); } catch (_) { return false; }
}

function leafOf(p) {
  wkLap('leafOf');
  return String(p).split(/[\\/]/).pop();
}

function uniqCI(arr) {
  wkLap('uniqCI');
  const seen = new Set();
  const out = [];
  for (const x of (arr || [])) {
    const k = String(x).toLowerCase();
    if (seen.has(k)) continue;
    seen.add(k);
    out.push(x);
  }
  return out;
}

function fileHasLine(file, quote) {
  wkLap('fileHasLine');
  try {
    const q = String(quote).toLowerCase();
    const txt = fs.readFileSync(file, 'utf8');
    return txt.split(/\r?\n/).some((l) => l.toLowerCase().includes(q));
  } catch (_) {
    return false;
  }
}

function cmdFor(u) {
  wkLap('cmdFor');
  if (/\//.test(u) || /\.[A-Za-z0-9]{1,6}$/.test(u)) return 'wkappbot file read ' + u;
  return 'wkappbot skill read ' + u;
}

function firstLine80(body) {
  wkLap('firstLine80');
  const h = String(body).split('\n')[0];
  return h.length > 80 ? h.substring(0, 80) : h;
}

const RX_HEALING_BODY = /^\s*Reflex[- ](?:reinforce|healing|heal|improvement|strengthening|strengthen)\b/i;
const RX_TIER = /-(howto|ref(?:-t[0-9])?|ref-t[0-9])$/i;
const RX_REFLECTION_ID = /(^|-)(self-)?reflection($|-)/i;
const RX_SKILL_EDIT_ID = /wkappbot(?:-core)?(?:\.exe)?\s+skill\s+(?:edit|contribute)\s+([A-Za-z0-9][A-Za-z0-9_.-]*)/i;
const RX_EDIT_ARGS_G = /--(add-step|text|why|replace|find)\s+(?:"((?:[^"\\]|\\.)*)"|'([^']*)')/g;
const RX_TIER_STATUS = /(?<![A-Za-z0-9])(?:DONE|IN FLIGHT|BLOCKED)(?![A-Za-z0-9])/i;
// A -howto/-ref id is excused when its own line carries a status word. A status word on another line does not excuse the id.
function tierStatusLineExcuses(id, body) {
  wkLap('tierStatusLineExcuses');
  const esc = String(id).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const adjacent = new RegExp('(?:^|[^A-Za-z0-9-])' + esc + '\\s+(?:DONE|IN FLIGHT|BLOCKED)', 'i');
  if (adjacent.test(body)) return true;
  const idRx = new RegExp('(?:^|[^A-Za-z0-9-])' + esc + '(?![A-Za-z0-9-])', 'i');
  return String(body).split(/\r?\n/).some((ln) => idRx.test(ln) && RX_TIER_STATUS.test(ln));
}

// Refusal texts. Byte-identical to the ps1 strings; "\n" is PowerShell's `n.

function msgTier(id, coreId) {
  wkLap('msgTier');
  return "[skill-tier-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nCite the core skill, not its -howto or -ref tier.\nFIX: wkappbot skill read harness-stop-guard --keep 'cite the core T1 skill instead of tiers'\nMost common cause: you cited " + id + " when the core skill " + coreId + " exists.";
}

function msgMdNotOfficial() {
  wkLap('msgMdNotOfficial');
  return "[cite-refused:md-not-official] Only official docs count as evidence.\nFIX: wkappbot skill read harness-stop-guard --keep 'only official md files count as citations'\nMost common cause: you cited a personal notes file instead of an official document like CLAUDE.md, REFLEX.md, AGENTS.md, GEMINI.md, HANDOFF.md, README.md, SPOKESMAN.md, or ROOT.md.";
}

function msgNotRead(f) {
  wkLap('msgNotRead');
  return "[cite-refused:not-read] The cited item " + f + " was not read in this session. A bare file name in your prose is a citation too and resolves against the current folder: read that exact path with wkappbot file read, or drop the name from the prose.\nFIX: wkappbot skill read harness-stop-guard --keep 'what must be read and cited'\nMost common cause: you named a file or skill without running the read command first.\n\nReflex-reinforce: read the item with a tool call first.";
}

function msgSkillRef(head, cmdText) {
  wkLap('msgSkillRef');
  return "[skill-ref-gate] Uncited paragraph (first 80 chars): " + head + ".\nEvery paragraph needs a skill or md file you read.\nFIX: wkappbot skill read SKILL_ID --keep 'ONE SENTENCE COPIED FROM A STEP OF THAT SKILL' (run the bare read first and copy a printed sentence; a quote is spent once a gate reads it)\nA paragraph is every text block separated by a blank line, and each bullet line counts as its own paragraph. Easiest fix: write one plain paragraph PER OWNER INTENT (never bullets), each naming one skill id you read (the core id, not -howto or -ref) with its own evidence line directly under it.\nMost common cause: you wrote advice without first reading the skill that backs it." + cmdText + "\n\nReflex-reinforce: read the skill or official md file first.";
}

function msgReflectionInOrdinary(ids) {
  wkLap('msgReflectionInOrdinary');
  return "[skill-reflection-in-ordinary-gate] An ordinary paragraph cites a model reflection skill (" + ids + ").\nFIX: reflection skills belong to the Reflex-reinforce paragraph only; cite the skill that governs the work of this paragraph instead (wkappbot skill search with three or more words finds it), like it first, and keep the evidence line under that paragraph.\nMost common cause: copying a ready quote from the liked-reflex list, which is full of reflection-skill sentences.\n\nReflex-reinforce: cite the governing skill in ordinary paragraphs and keep reflection skills for the last paragraph.";
}

function msgKeepGate() {
  wkLap('msgKeepGate');
  return "[skill-keep-gate] Each citation needs a --keep quote from the item.\nFIX: wkappbot skill read harness-stop-guard --keep 'add directly under the paragraph a line --keep with a quote'\nThe evidence line must sit DIRECTLY under the paragraph that names the skill (no blank line or bullet in between), in this form: wkappbot skill read SKILL_ID --keep 'a sentence copied from that skill'. The skill id in the line must be the one named in the paragraph above it.\nMost common cause: you named the skill but forgot to add --keep with a real quote from it, or the evidence line sits under a different paragraph than the one that names the skill.\n\nReflex-reinforce: add the --keep line with a quote from the cited item.";
}

function msgQuoteNotInItem(leaves, selfDropped) {
  wkLap('msgQuoteNotInItem');
  const skipped = selfDropped.length > 0 ? " SKIPPED as written by this session, never a citation: " + selfDropped.join(', ') + " -- cite an official md you only read." : '';
  return "[cite-refused:quote-not-in-item] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nThe --keep quote is not in the cited item. Searched: " + leaves.join(', ') + "." + skipped + "\nFIX: wkappbot skill read harness-stop-guard --keep 'copy a sentence that really is in that skill or md'\nMost common cause: the skill output elided the step with '...' or '[Elided]' -- re-read with wkappbot skill read ID --keep '<keyword>' to see the full step. Or the quote was paraphrased instead of copied verbatim.\n\nReflex-reinforce: copy the exact text from the cited item.";
}

function msgRelevance(qwHint) {
  wkLap('msgRelevance');
  return "[skill-keep-relevance-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nThe --keep quote must relate to its paragraph.\nWords in your quote: " + qwHint + "\nOr pick another sentence of the cited skill that is about what the paragraph says.\nCommand to see the skill's sentences: wkappbot skill read harness-stop-guard --keep '<the sentence you want>'\n\nReflex-reinforce: choose the quote that names the road you learned this turn.";
}

function msgSimReply() {
  wkLap('msgSimReply');
  return "[skill-keep-similarity-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nQuote too similar to an earlier quote in this reply.\nFIX: wkappbot skill read harness-stop-guard --keep 'a quote too similar to a previous quote is refused'\nMost common cause: you reused the same sentence in two different paragraphs of this response.\n\nReflex-reinforce: pick a different sentence from the item.";
}

function msgSimEarlier(quote, prev) {
  wkLap('msgSimEarlier');
  return "[skill-keep-similarity-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nYour quote is too similar to an ALREADY ACCEPTED quote.\nYOURS: " + quote.substring(0, Math.min(120, quote.length)) + "\nACCEPTED EARLIER: " + prev.substring(0, Math.min(120, prev.length)) + "\nFIX: take a sentence from a DIFFERENT step of the item that says something else.\nKIND HELP: you are one sentence away. A quote is spent the moment the gate evaluates it, but only once a reply of an EARLIER user turn accepted it; inside the same turn you may resend your own quotes after any refusal. So: Read a cited file in THIS turn, copy a sentence no earlier turn quoted, and pay any owed pulse or like before you stop. 1) List the item's sentences: wkappbot skill read ITEM --keep '<the sentence you want>'. 2) Copy a sentence you have not quoted yet, from another step. 3) If that paragraph has nothing else to cite, cite another core skill that fits it and like it first: wkappbot skill edit ID --like '<verbatim fragment>' --why '<six new words>'.";
}

function msgSelfWritten(quote, prev) {
  wkLap('msgSelfWritten');
  return "[skill-keep-selfwritten-gate] What did you learn this turn? Write that one sentence first, then find the skill step that says it (or heal the step so it does) and quote it.\nOWNER RULE 2026-12-02: an ordinary paragraph never quotes text you wrote into a skill in this session; only the Reflex-reinforce paragraph may quote its own heal from THIS turn.\nYOURS: " + quote.substring(0, Math.min(120, quote.length)) + "\nWRITTEN BY THIS SESSION: " + prev.substring(0, Math.min(120, prev.length)) + "\nFIX: quote a sentence from a skill step you did not write (wkappbot skill read ID --keep '<sentence>'), or move that quote into the Reflex-reinforce paragraph.\n\nReflex-reinforce: cite a step you only read, never one you wrote.";
}

function msgLike(id) {
  wkLap('msgLike');
  return "[skill-like-gate] You cited " + id + " without a like since the last compaction (before any compaction: since the session start). A like has no time limit.\nFIX: wkappbot skill read harness-stop-guard --keep 'wkappbot skill edit ID --like and --why are both required'\nMost common cause: you named the skill but never ran wkappbot skill edit with both --like and --why.\n\nReflex-reinforce: run wkappbot skill edit " + id + " --like '<verbatim fragment>' --why '<one line>' first.";
}

// Set by the seam when the notification verdict is 'full' (owner 2026-11-16); read by the stopSkillRef wrapper only.
let FULL_PENDING = false;

// stopSkillRefInner: Test-WkStopSkillRef body. Returns {pass, reason}. Order of checks is the ps1 order.
function stopSkillRefInner(replyText, transcriptPath, likedSkillIds, tailOverride, sessionId) {
  wkLap('stopSkillRefInner');
  try {
    if (!ADAPTED || !PRED) return { pass: true, reason: 'fail-open: protos not loaded ' + PROTO_ERR };
    const lib = ADAPTED;
    const text = replyText === null || replyText === undefined ? '' : String(replyText);
    const tOver = tailOverride === null || tailOverride === undefined ? '' : String(tailOverride);
    const tpath = transcriptPath === null || transcriptPath === undefined ? '' : String(transcriptPath);
    const sid = sessionId === null || sessionId === undefined ? '' : String(sessionId);
    if (text.trim() === '') return { pass: true, reason: 'Empty reply text' };

    // Stray filler token: PRED default word list (court) when words is undefined.
    const sf = PRED.stopStrayFiller(text, undefined, lib);
    if (sf && sf.pass === false) return sf;

    let tail = tOver;
    if (!tail) tail = lib.transcriptTail(tpath);
    // In-flight seam (owner 2026-11-16): a notification-only turn passes only while work is in flight; with nothing in flight it is refused.
    const NV = NT && typeof NT.notificationVerdict === 'function' ? NT.notificationVerdict(tail, text) : (NT && NT.notificationTurn(tail, text) ? 'skip' : 'owner');
    if (NV === 'skip') return { pass: true, reason: 'notification-only turn: skill-ref gates skipped' };
    if (NV === 'idle') return { pass: false, reason: '[nothing-in-flight] nothing is in flight: dispatch the next step before ending' };
    // 'full' (owner 2026-11-16): fall through to every normal gate; the wrapper applies completionProof to a pass.
    if (NV === 'full') FULL_PENDING = true;
    const haveFile = !tOver && tpath !== '' && fileExists(tpath);
    let readSet = null;
    if (haveFile) { try { readSet = lib.readSetCached(tpath); } catch (_) { readSet = null; } }
    if (!readSet) readSet = lib.readSet(tail);
    const readIdsLower = new Set(Array.from(readSet.ids || []).map((x) => String(x).toLowerCase()));

    // Sector-mode branch: a dispatched subagent's stop verdict is decided here and returns.
    if (PRED.stopSectorMode(tpath, null, lib)) return PRED.stopSectorReportOk(text, readSet, lib);

    // Likes: cached session set first, then the tail. Lookup is case-insensitive (PowerShell hashtable).
    let liked = new Set();
    if (haveFile) { try { liked = lib.likedIdsFromCache(lib.likeSetCached(tpath)); } catch (_) { liked = new Set(); } }
    if (liked.size === 0) liked = lib.likedIds(tail);
    if (likedSkillIds !== null && likedSkillIds !== undefined) { for (const x of likedSkillIds) liked.add(x); }
    const likedLower = new Set(Array.from(liked).map((x) => String(x).toLowerCase()));

    const paras = lib.replyParagraphs(text) || [];
    let selfTexts = [];
    if (!tOver) { try { selfTexts = lib.selfWrittenSkillTexts(tpath) || []; } catch (_) { selfTexts = []; } }
    // ENGRAVE r2 (owner 2026-11-16): a Reflex-reinforce paragraph may quote text THIS turn wrote into a skill (its heal).
    // Its own text from an EARLIER turn stays refused, so only the this-turn set is taken out of the self-text list.
    const thisTurnSet = thisTurnSelfTexts(tail);
    const earlierSelf = selfTexts.filter((st) => !thisTurnSet.has(String(st).replace(/\s+/g, ' ').trim()));

    // Turn key: the timestamp of the last real user line in the tail (PowerShell regex rules as in the ps1).
    const turnKey = lib.turnKeyOf(tail);   // order 3 (D): harness rows (cross-session message, SYSTEM NOTIFICATION, nudges) are no new turn; skillref-lib.js turnKeyOf

    const quotesSoFar = [];
    const allCited = [];
    let simOldRefusal = null;
    let freshOrdinary = 0;

    for (const p of paras) {
      let tolerated = false;
      const body = String(p.body || '');
      const keepText = String(p.keep || '');
      const tok = lib.citationTokens(body + '\n' + keepText);
      const validIds = [];
      const validFiles = [];
      const selfDropped = [];
      const unread = [];

      for (const i of uniqCI(tok.ids)) {
        const files = lib.getSkillFile(i);
        if (!files) continue;
        // CORE TIER CHECK: a -howto or -ref id is refused when its core id exists.
        if (RX_TIER.test(i) && !tierStatusLineExcuses(i, body)) {
          const coreId = i.replace(RX_TIER, '');
          if (lib.getSkillFile(coreId)) return { pass: false, reason: msgTier(i, coreId) };
        }
        if (readIdsLower.has(String(i).toLowerCase())) validIds.push(i); else unread.push(i);
      }

      // seat 1124 (owner 2026-11-24): only an evidence-line path is judged official; a non-official md named in prose is content.
      const keepPathsLower = new Set((lib.citationTokens(keepText).paths || []).map((x) => String(x).toLowerCase()));
      for (const f of uniqCI(tok.paths)) {
        if (/(^|\/)\.tmp\//i.test(f.replace(/\\/g, '/'))) continue;
        if (!lib.officialMdPath(f)) { if (!keepPathsLower.has(String(f).toLowerCase())) continue; return { pass: false, reason: msgMdNotOfficial() }; }
        const full = lib.resolveReadFullPath(f, readSet);
        if (full) {
          if (lib.selfWrittenPath(full)) { selfDropped.push(f); continue; }
          validFiles.push(full);
        } else {
          return { pass: false, reason: msgNotRead(f) };
        }
      }

      if (validIds.length === 0 && validFiles.length === 0) {
        const cmds = unread.slice(0, 3).map(cmdFor);
        const cmdText = cmds.length > 0 ? '\n' + 'if you have not read it yet run one of: ' + cmds.join('\n') : '';
        return { pass: false, reason: msgSkillRef(firstLine80(body), cmdText) };
      }

      // A model reflection skill belongs to the Reflex-reinforce paragraph only.
      if (!RX_HEALING_BODY.test(body)) {
        const refl = validIds.filter((x) => RX_REFLECTION_ID.test(x));
        if (refl.length > 0) return { pass: false, reason: msgReflectionInOrdinary(refl.join(', ')) };
      }

      // The --keep quote: first match, curly quotes normalised.
      const keepNorm = keepText.replace(/‘|’/g, "'").replace(/“|”/g, '"');
      const qm = /--keep\s+(['"])(.{8,}?)\1/.exec(keepNorm);
      if (!qm) return { pass: false, reason: msgKeepGate() };
      const quote = qm[2];
      // ENGRAVE r2: in a Reflex-reinforce paragraph EVERY --keep quote is checked against the earlier-turn self texts.
      // The first-quote check alone missed a skill quote that follows the paragraph's file-read evidence line.
      if (RX_HEALING_BODY.test(body) && sid !== '') {
        for (const mq of keepNorm.matchAll(/--keep\s+(['"])(.{8,}?)\1/g)) {
          const hp = lib.similarEarlierQuote(mq[2], sid, turnKey, earlierSelf);
          if (hp) return { pass: false, reason: msgSimEarlier(mq[2], String(hp)) };
        }
      }

      const targets = validFiles.slice();
      for (const i of validIds) { for (const sfile of (lib.getSkillFile(i) || [])) targets.push(sfile); }
      let found = false;
      for (const tf of targets) { if (fileHasLine(tf, quote)) { found = true; break; } }
      if (!found) return { pass: false, reason: msgQuoteNotInItem(targets.map(leafOf), selfDropped) };

      if (!lib.keepRelatesToParagraph(body, quote)) {
        const qwHint = (lib.contentWords(quote) || []).slice(0, 8).join(', ');
        return { pass: false, reason: msgRelevance(qwHint) };
      }

      for (const prior of quotesSoFar) {
        if (lib.quoteSimilarity(quote, prior)) return { pass: false, reason: msgSimReply() };
      }

      // REFLEX-REINFORCE REWARDS A HEALED STEP (r1): the Reflex-reinforce paragraph may quote text this turn wrote into
      // a skill (it is the heal it names). selfTexts stays for every ordinary paragraph, which still refuses self-written text.
      // OWNER RULE 2026-12-02: an ordinary paragraph never quotes text THIS session wrote into a skill (any turn); refused, not tolerated.
      if (!RX_HEALING_BODY.test(body)) {
        for (const st of selfTexts) {
          if (st && lib.quoteSimilarity(quote, st)) return { pass: false, reason: msgSelfWritten(quote, String(st)) };
        }
      }
      const simPrev = sid !== '' ? lib.similarEarlierQuote(quote, sid, turnKey, RX_HEALING_BODY.test(body) ? earlierSelf : selfTexts) : '';
      if (simPrev) {
        const simRefusal = msgSimEarlier(quote, String(simPrev));
        if (RX_HEALING_BODY.test(body)) return { pass: false, reason: simRefusal };
        tolerated = true;
        if (simOldRefusal === null) simOldRefusal = simRefusal;
      }

      if (!tolerated) {
        const rec = PRED.quoteNotRecitedElsewhere(quote, sid, undefined, lib);
        if (rec) return { pass: false, reason: rec };
        quotesSoFar.push(quote);
        if (!RX_HEALING_BODY.test(body)) freshOrdinary++;
      }

      for (const i of validIds) {
        if (!likedLower.has(String(i).toLowerCase())) return { pass: false, reason: msgLike(i) };
      }
      if (validIds.length > 0) allCited.push(validIds.slice());
    }

    // An old-quote ordinary paragraph stands only when one other ordinary paragraph has a fresh quote.
    if (simOldRefusal !== null && freshOrdinary < 1) return { pass: false, reason: simOldRefusal };
    const distinct = PRED.stopSkillDistinct(allCited, readSet, lib);
    if (distinct && distinct.pass === false) return distinct;
    const ordinary = PRED.hasOrdinaryParagraph(paras, lib);
    if (ordinary && ordinary.pass === false) return ordinary;
    const healing = PRED.lastParagraphHealing(text, lib);
    if (healing && healing.pass === false) return healing;
    const engraved = PRED.reflexEngraved(text, tail, liked, lib);
    if (engraved && engraved.pass === false) return engraved;

    if (sid !== '' && quotesSoFar.length > 0) lib.addAcceptedStopQuotes(sid, quotesSoFar.slice(), turnKey);
    return { pass: true, reason: 'Every paragraph cites something this session read' };
  } catch (e) {
    return { pass: true, reason: 'fail-open: ' + (e && e.message) };
  }
}

// stopSkillRef: the exported entry (names unchanged). Resets FULL_PENDING, runs the inner body, and when the seam marked the
// turn 'full' turns a pass into [nothing-in-flight] unless NT.completionProof(reply) holds. A throw in the proof check keeps the inner pass.
function stopSkillRef(replyText, transcriptPath, likedSkillIds, tailOverride, sessionId) {
  wkLap('stopSkillRef');
  FULL_PENDING = false;
  const r = stopSkillRefInner(replyText, transcriptPath, likedSkillIds, tailOverride, sessionId);
  try {
    if (FULL_PENDING && r && r.pass) {
      const text = replyText === null || replyText === undefined ? '' : String(replyText);
      const proven = !!(NT && typeof NT.completionProof === 'function' && NT.completionProof(text));
      if (!proven) return { pass: false, reason: '[nothing-in-flight] nothing is in flight: dispatch the next step before ending' };
    }
  } catch (_) { /* fail open: keep the inner verdict */ }
  return r;
}

// REFLEX-REINFORCE REWARDS A HEALED STEP (r1). healsThisTurn: the skill edits written after the last real user line
// of the tail, as [{id, text}]. text = the --add-step, --text, --why and --replace values minus their --find part.
// Normalised texts this turn's skill edits wrote (add-step, text, why, replace minus its find). ENGRAVE r2.
function thisTurnSelfTexts(tail) {
  wkLap('thisTurnSelfTexts');
  try {
    const L = ADAPTED;
    if (!L) return new Set();
    const lines = String(tail || '').split(/\r?\n/);
    let start = 0;
    for (let i = 0; i < lines.length; i++) { if (L.turnKeyOf(lines[i])) start = i + 1; }
    return new Set(PRED.engraveAddedTexts(lines, start, '', null).map((t) => String(t).replace(/\s+/g, ' ').trim()));
  } catch (_) {
    return new Set();
  }
}

function healsThisTurn(tail) {
  wkLap('healsThisTurn');
  const out = [];
  try {
    const L = ADAPTED;
    if (!L) return out;
    const lines = String(tail || '').split(/\r?\n/);
    let start = 0;
    for (let i = 0; i < lines.length; i++) { if (L.turnKeyOf(lines[i])) start = i + 1; }
    for (let i = start; i < lines.length; i++) {
      const ln = lines[i];
      if (!ln.includes('"tool_use"') || !(ln.includes('skill edit') || ln.includes('skill contribute'))) continue;
      let row;
      try { row = JSON.parse(ln); } catch (_) { continue; }
      const content = row && row.message ? row.message.content : null;
      const list = Array.isArray(content) ? content : (content == null ? [] : [content]);
      for (const c of list) {
        if (!c || c.type !== 'tool_use') continue;
        const cmd = String((c.input && c.input.command) || '');
        const idm = RX_SKILL_EDIT_ID.exec(cmd);
        if (!idm || /--like\b/.test(cmd)) continue;   // a like is a payment, not a heal
        const vals = new Map();
        for (const mm of cmd.matchAll(RX_EDIT_ARGS_G)) {
          const v = mm[2] !== undefined ? mm[2] : (mm[3] !== undefined ? mm[3] : '');
          if (!vals.has(mm[1])) vals.set(mm[1], []);
          vals.get(mm[1]).push(v);
        }
        const finds = vals.has('find') ? vals.get('find') : [];
        const texts = [];
        for (const k of ['add-step', 'text']) { if (vals.has(k)) for (const v of vals.get(k)) texts.push(v); }
        if (vals.has('replace')) {
          for (const r of vals.get('replace')) {
            let novel = r;
            for (const f of finds) { if (f && novel.includes(f)) novel = novel.split(f).join(' '); }
            texts.push(novel);
          }
        }
        for (const t of texts) { if (t && t.trim().length >= 12) out.push({ id: idm[1], text: t }); }
      }
    }
  } catch (_) {
    return [];
  }
  return out;
}

// healNudge: one ready evidence line when this turn healed a skill the Reflex-reinforce paragraph does not cite
// with two words of the new text. Context only, never a block. Returns '' when there is nothing to say.
function healNudge(replyText, transcriptPath) {
  wkLap('healNudge');
  try {
    const L = ADAPTED;
    if (!L || !PRED) return '';
    const heals = healsThisTurn(L.transcriptTail(String(transcriptPath || '')));
    if (heals.length === 0) return '';
    const paras = L.replyParagraphs(String(replyText || '')) || [];
    const reflex = paras.filter((p) => RX_HEALING_BODY.test(String(p.body || '')));
    const reflexText = reflex.map((p) => String(p.body || '') + '\n' + String(p.keep || '')).join('\n');
    const citedIds = new Set((L.citationTokens(reflexText).ids || []).map((x) => String(x).toLowerCase()));
    const reflexWords = new Set(reflexText.toLowerCase().match(/[a-z]{4,}/g) || []);
    for (const h of heals) {
      const shared = new Set((h.text.toLowerCase().match(/[a-z]{4,}/g) || []).filter((w) => reflexWords.has(w)));
      if (citedIds.has(h.id.toLowerCase()) && shared.size >= 2) continue;
      const first = h.text.replace(/['"]/g, '').trim().split(/\s+/).slice(0, 10).join(' ');
      return "[skill-reinforce-nudge] wkappbot skill read " + h.id + " --keep '" + first + "'";
    }
  } catch (_) {}
  return '';
}

// citeBreaker: ps1 lines 690-727. Six citation refusals in a row within 45 minutes allow ONE stop
// (a sector: four). Returns null (allow) or {deny: text}. Phase-3 gap: Get-WkStopAllFailures append.
function citeBreaker(ctx, result, opts) {
  wkLap('citeBreaker');
  try {
    const c = ctx || {};
    const o = opts || {};
    const isAgent = String(c.hook_event_name || '') === 'SubagentStop' && String(c.agent_id || '') !== '';
    const rawKey = isAgent ? 'agent-' + String(c.agent_id) : String(c.session_id || '');
    const key = rawKey.replace(/[^A-Za-z0-9_-]/g, '_');
    const max = isAgent ? 4 : 6;
    const dir = o.breakerDir || os.tmpdir();
    const file = path.join(dir, 'wkjs-wkstop-citebreaker-' + key + '.json');
    if (result && result.pass) {
      try { if (fs.existsSync(file)) fs.unlinkSync(file); } catch (_) {}
      return null;
    }
    const now = Date.now(); let count = 1; let firstMs = now; let prev = {};
    try {
      if (fs.existsSync(file)) {
        const b = JSON.parse(fs.readFileSync(file, 'utf8'));
        const f = Date.parse(String(b.firstUtc));
        if (!Number.isNaN(f) && (now - f) / 60000 <= 45) { count = (Number(b.count) || 0) + 1; firstMs = f; prev = b; }
      }
    } catch (_) {}
    let reason = result && result.reason !== undefined ? String(result.reason) : '';
    const root = o.repoRoot || (ADAPTED && ADAPTED.repoRoot) || '';
    const adv = LR ? LR.advance(prev, reason, o.reply) : null; // owner 2026-12-03: per-refusal count keyed on sha1(refusal)+sha1(reply)
    if (count >= max || (adv && adv.release)) {
      try { fs.unlinkSync(file); } catch (_) {}
      if (LR) LR.escalate(root, key, adv && adv.release ? adv.why : 'the session count reached ' + max, adv, reason);
      return null;
    }
    try { fs.writeFileSync(file, JSON.stringify({ count: count, firstUtc: new Date(firstMs).toISOString(), by: adv ? adv.by : {}, lastReply: adv ? adv.lastReply : '' })); } catch (_) {}
    if (!isAgent && PRED) {
      try {
        const lint = path.join(root, 'tools', 'wkharness-claude-stop', 'wk-stop-lint.ps1');
        reason = PRED.loopNudge(adv ? adv.n : count, (now - firstMs) / 60000, reason, lint, { tiered: !!adv });
      } catch (_) {}
    }
    return { deny: reason };
  } catch (_) {
    return null;
  }
}

// A user install is marked by .wk-user-install at the harness root (the folder that holds tools/).
function isUserInstall(ctx) {
  wkLap('isUserInstall');
  try {
    const root = (ctx && ctx.harnessRoot) || path.resolve(__dirname, '..', '..', '..', '..');
    return fs.existsSync(path.join(root, '.wk-user-install'));
  } catch (_) {
    return false;
  }
}

// check: the Stop-event entry point. ctx.input is the Stop payload; ctx.breakerDir and ctx.repoRoot are optional.
function check(ctx) {
  wkLap('check');
  try {
    const input = ctx && ctx.input ? ctx.input : null;
    if (!input || !input.last_assistant_message) return null;
    // fleet stop gates do not bind a user install (spokesman 2026-11-06); the lite harness owns the user-facing rules.
    const userInst = isUserInstall(ctx); // owner 2026-11-19 (spokesman 1119): the FULL gate runs on a user install too; a failing reply is refused once (RL.onceFor), then passes
    const r = stopSkillRef(String(input.last_assistant_message), input.transcript_path, null, '', input.session_id); if (userInst && r && !r.pass && RL && RL.onceFor(ctx, String(input.last_assistant_message))) return null;
    // Parity judges the gate itself; the breaker is per-session runtime state, so it is skipped here.
    if (ctx && ctx.parity) return r && !r.pass ? { deny: String(r.reason === undefined ? '' : r.reason) } : null;
    const br = citeBreaker(input, r, { breakerDir: ctx.breakerDir, repoRoot: ctx.repoRoot, reply: input.last_assistant_message });
    // A passing reply whose turn healed a skill it does not reinforce gets one context line, never a block.
    if (br === null && r && r.pass) {
      const nudge = healNudge(String(input.last_assistant_message), input.transcript_path);
      if (nudge) return { context: nudge };
    }
    return br;
  } catch (_) {
    return null;
  }
}

module.exports = { name: 'skill-ref', event: 'stop', tag: 'skill-ref-gate', order: 50, check, stopSkillRef, citeBreaker, healsThisTurn, healNudge };
