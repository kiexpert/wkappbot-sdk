'use strict';
// tools/wkjs/guards/pre/heart-v2/knowledge.js -- port of wkharness-knowledge-classifier.ps1 (Get-WkKnowledgeOpVerdict),
// wkharness-common-knowledgeop.ps1 (Test-WkKnowledgeOpViolation) and wkharness-freemd/Test-WkIsFreeMdEdit.ps1.
// The verdict is 'allow' (a clean knowledge op: TIER0 free pass), 'deny' (not a knowledge op, or benign) or 'block'.
const { wkLap } = require('../../../contract');
const { rx, ciEq, ciIn, escapeRe, trimEndChars, splitTokens } = require('./ps');
const { testWkAkCommand } = require('./antiknowledge');
const { getWkShellSegments } = require('./decompose');
const { segmentReadOnly } = require('./multiread');

const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const FREEMD_TOOLS = ['Edit', 'Write', 'Update'];

const SKILL_ANY_VERB = String.raw`(?i)wkappbot(?:-core)?\s+skill\s+(?:read|list|search|edit|add|contribute|contr|news)\b`;
const SKILL_SIMPLE_CLEAN = String.raw`(?i)^wkappbot(?:-core)?\s+skill\s+(?:list|search|news)(?:\s+[^\s;|&<>]+)*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
const SKILL_WRITE_CLEAN = String.raw`(?i)^wkappbot(?:-core)?\s+skill\s+(?:edit|add|contribute|contr)(?:\s+(?:'[^']*'|"[^"]*"|[^\s'";|&<>]+))*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
const SUGGEST_VERB = String.raw`(?i)wkappbot(?:-core)?\s+suggest\b`;
const SUGGEST_CLEAN = String.raw`(?i)^wkappbot(?:-core)?\s+suggest(?:\s+(?:'[^']*'|"[^"]*"|[^\s'";|&<>]+))*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
const FILE_READ_VERB = String.raw`(?i)wkappbot(?:-core)?\s+file\s+read\b`;
const FILE_READ_CLEAN = String.raw`(?i)^wkappbot(?:-core)?\s+file\s+read(?:\s+[^\s;|&<>]+)*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
// reflex (owner 2026-12-02, seat 1202): the hippocampus study is a knowledge op; CLEAN still refuses a pipe filter.
const HIPPO_VERB = String.raw`(?i)wkhippo\s+(?:recent|recall|export|search|show|studied|foresee|status|reflex)\b`;
const HIPPO_CLEAN = String.raw`(?i)^wkhippo\s+(?:recent|recall|export|search|show|studied|foresee|status|reflex)(?:\s+(?:'[^']*'|"[^"]*"|[^\s'";|&<>]+))*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
const DIAG_VERB = String.raw`(?i)(?:wkdoctor|wkpace)(?=\s|$)`;
const DIAG_CLEAN = String.raw`(?i)^!?\s*(?:wkdoctor|wkpace)(?:\s+[^\s;|&<>]+)*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;
const A11Y_CDP_VERB = String.raw`(?i)wkappbot(?:-core)?\s+(?:a11y\s+(?:find|read)\b|cdp\b)`;
const A11Y_CDP_CLEAN = String.raw`(?i)^wkappbot(?:-core)?\s+(?:a11y\s+(?:find|read)|cdp)(?:\s+(?:'[^']*'|"[^"]*"|[^\s'";|&<>]+))*\s*(?:\s*2>>?\s*(?:&[012]|[^\s;|&<>]+))?\s*$`;

const ANY_KNOWLEDGE_VERB = '(?:' + SKILL_ANY_VERB + '|' + SUGGEST_VERB + '|' + FILE_READ_VERB + '|' + HIPPO_VERB + '|' + DIAG_VERB + '|' + A11Y_CDP_VERB + ')';
const ANCHORED = rx('(?i)^!?\\s*' + ANY_KNOWLEDGE_VERB);

const RX = {
  skillRead: rx(String.raw`(?i)^wkappbot(?:-core)?\s+skill\s+read(?:\s+[^\s;|&<>]+)*\s*$`),
  skillSimpleClean: rx(SKILL_SIMPLE_CLEAN),
  skillWriteClean: rx(SKILL_WRITE_CLEAN),
  suggestClean: rx(SUGGEST_CLEAN),
  fileReadClean: rx(FILE_READ_CLEAN),
  hippoClean: rx(HIPPO_CLEAN),
  diagClean: rx(DIAG_CLEAN),
  a11yCdpClean: rx(A11Y_CDP_CLEAN),
  wkexe: rx(String.raw`wkappbot(?:-core)?\.exe\b`),
  skillWord: rx(String.raw`\bskill\b`),
  opPipeOrLt: /[|<]/,
  opGt: />/,
  opLtGt: /[<>]/,
  opPipeBare: /(?<!\|)\|(?!\|)/,
  opAmpBare: /(?<![&])&(?![&])/,
  opDollar: rx(String.raw`\$[\(\w]`),
  opBacktick: /`/,
  launcher: rx(String.raw`^\s*&?\s*["\x27]?(?:[\w.:/\\-]*[/\\])?(?:Agent\.cmd|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|wkagy|codex)\b`),
  mdFile: rx(String.raw`\.md$`),
  freeMdSkill: rx(String.raw`(^|[\\/])\.(claude|codex|agents)[\\/]skills[\\/][^\\/]+[\\/]SKILL\.md$`),
};

const OP_STRIP_SQ = /'[^']*'/g;
const OP_STRIP_DQ = /"[^"]*"/g;
const OP_STRIP_STDERR = rx(String.raw`\s*2>>?\s*(?:&[012]|[^\s;|&<>]+)`, 'g');

const KO_PREFIXES = ['wkappbot skill', 'wkappbot suggest', 'wkappbot-core skill', 'wkappbot-core suggest', 'wkhippo recall', 'wkhippo foresee', 'wkareyouready'];
const DISCARDING_FILTERS = ['head', 'tail', 'more', 'less', 'grep', 'egrep', 'fgrep', 'findstr', 'awk', 'sed', 'cut', 'tr', 'wc', 'sort', 'uniq',
  'sls', 'Select-String', 'Select-Object', 'Where-Object', 'Measure-Object', 'Out-String', 'Format-Table', 'Format-List', 'ConvertTo-Json'];
const KO_BLOCK_MESSAGE = "[anti-knowledge] A knowledge read is WHOLE or it does not run. This command DISCARDS part of the skill. FIX: re-run the BARE command with no pipe and no filter, for example wkappbot skill read the-id. Redirecting to a FILE is still allowed, because that keeps the artifact intact. -> wkappbot skill read wkharness-guards-howto";

const SEPARATOR_TOKENS = [';', '&&', '||', '|', '&'];

// Test-WkFreeMdEdit: a free .md edit by an Edit/Write/Update tool, not a SKILL.md under a skills folder.
function isFreeMdEdit(toolName, filePath) {
  wkLap('heart-v2: isFreeMdEdit');
  if (!ciIn(toolName, FREEMD_TOOLS)) return false;
  if (!filePath || !RX.mdFile.test(filePath)) return false;
  if (RX.freeMdSkill.test(filePath)) return false;
  return true;
}

// Test-WkKnowledgeOpViolation: a knowledge-op piped into a filter that discards output. '' when it is allowed.
function knowledgeOpViolation(cmd) {
  wkLap('heart-v2: knowledgeOpViolation');
  const c = String(cmd).trim();
  const segs = c.split(/\|\||&&|;/);
  for (const raw of segs) {
    const seg = raw.trim();
    if (seg === '') continue;
    let isKo = false;
    for (const p of KO_PREFIXES) {
      if (rx('^\\s*' + escapeRe(p) + '\\b').test(seg)) { isKo = true; break; }
    }
    if (isKo && seg.indexOf('|') >= 0) {
      const pipeIndex = seg.indexOf('|');
      if (pipeIndex > 0) {
        const afterPipe = seg.slice(pipeIndex + 1).replace(/^\s+/, '');
        for (const f of DISCARDING_FILTERS) {
          if (rx('^' + escapeRe(f) + '\\b').test(afterPipe)) return KO_BLOCK_MESSAGE;
        }
      }
    }
  }
  return '';
}

// _WkKc_Tokens: quote-aware; separators come out as their own tokens; quoted content collapses to one token.
function kcTokens(cmd) {
  wkLap('heart-v2: kcTokens');
  const tokens = [];
  let cur = '';
  let inS = false;
  let inD = false;
  const flush = () => { if (cur.length > 0) { tokens.push(cur); cur = ''; } };
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; continue; }
    if (ch === '"' && !inS) { inD = !inD; continue; }
    if (!inS && !inD) {
      if (ch === ' ' || ch === '\t') { flush(); continue; }
      if (ch === '\n' || ch === '\r') { flush(); tokens.push(';'); continue; }
      if (ch === ';') { flush(); tokens.push(';'); continue; }
      if (ch === '&' && i + 1 < cmd.length && cmd[i + 1] === '&') { flush(); tokens.push('&&'); i++; continue; }
      if (ch === '|' && i + 1 < cmd.length && cmd[i + 1] === '|') { flush(); tokens.push('||'); i++; continue; }
      if (ch === '|') { flush(); tokens.push('|'); continue; }
      if (ch === '&') { flush(); tokens.push('&'); continue; }
    }
    cur += ch;
  }
  flush();
  return tokens;
}

// Test-WkKcCommandPositionVerb: a knowledge verb at the head of a command (not inside a quoted argument).
function commandPositionVerb(cmd, toks) {
  wkLap('heart-v2: commandPositionVerb');
  const t = toks || kcTokens(cmd);
  if (t.length === 0) return false;
  let atCmdStart = true;
  for (let i = 0; i < t.length; i++) {
    if (SEPARATOR_TOKENS.indexOf(t[i]) >= 0) { atCmdStart = true; continue; }
    if (atCmdStart) {
      const parts = [];
      for (let j = i; j < t.length && SEPARATOR_TOKENS.indexOf(t[j]) < 0; j++) parts.push(t[j]);
      const head = parts.join(' ');
      if (ANCHORED.test(head)) return true;
      atCmdStart = false;
    }
  }
  return false;
}

// Test-WkKcSingleSegmentClean: returns the verb class ('' when the segment is not a clean knowledge op).
function singleSegmentClass(seg) {
  wkLap('heart-v2: singleSegmentClass');
  const bare = seg.replace(OP_STRIP_STDERR, '').trim();
  const stripped = bare.replace(OP_STRIP_SQ, '').replace(OP_STRIP_DQ, '').trim();
  if (RX.skillRead.test(stripped)) return 'skill-read';
  if (RX.skillSimpleClean.test(stripped)) return 'skill-single';
  if (RX.skillWriteClean.test(bare)) return 'skill-single';
  if (RX.suggestClean.test(bare)) return 'suggest';
  if (RX.fileReadClean.test(stripped)) return 'file-read';
  if (RX.hippoClean.test(stripped)) return 'hippo';
  if (RX.diagClean.test(stripped)) return 'diag';
  if (RX.a11yCdpClean.test(bare)) return 'a11y-cdp';
  return '';
}

// Test-WkKcIsSingleKnowledgeCommand: no command-position separator and a knowledge verb at the head.
function isSingleKnowledgeCommand(cmd, toks) {
  wkLap('heart-v2: isSingleKnowledgeCommand');
  const t = toks || kcTokens(cmd);
  for (const x of t) { if (SEPARATOR_TOKENS.indexOf(x) >= 0) return false; }
  return commandPositionVerb(cmd, t);
}

// Test-WkKcDquoteHasActiveExpansion: $( or a backtick inside double quotes is still shell-expanded.
function dquoteActiveExpansion(cmd) {
  wkLap('heart-v2: dquoteActiveExpansion');
  let inS = false;
  let inD = false;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "'" && !inD) { inS = !inS; continue; }
    if (ch === '"' && !inS) { inD = !inD; continue; }
    if (inD) {
      if (ch === '`') return true;
      if (ch === '$' && i + 1 < cmd.length && cmd[i + 1] === '(') return true;
    }
  }
  return false;
}

// The quote-blanked, stderr-stripped operator view of a command.
function opView(cmd) {
  wkLap('heart-v2: opView');
  return cmd.replace(OP_STRIP_SQ, 'Q').replace(OP_STRIP_DQ, 'Q').replace(OP_STRIP_STDERR, '');
}

// Get-WkKnowledgeOpVerdict -ToolName -Cmd -FilePath -> 'allow' | 'deny' | 'block'
function getWkKnowledgeOpVerdict(toolName, cmd, filePath) {
  wkLap('heart-v2: getWkKnowledgeOpVerdict');
  try {
    const c = cmd === undefined || cmd === null ? '' : String(cmd);
    if (ciEq(toolName, 'Skill')) return 'allow';
    if (isFreeMdEdit(toolName, filePath)) return 'allow';
    if (!ciIn(toolName, SHELL_TOOLS)) return 'deny';

    const quoteBlank = c.replace(OP_STRIP_SQ, 'Q').replace(OP_STRIP_DQ, 'Q');
    if (RX.wkexe.test(quoteBlank) && RX.skillWord.test(quoteBlank)) return 'block';

    const toks = kcTokens(c);
    if (!commandPositionVerb(c, toks)) return 'deny';

    if (isSingleKnowledgeCommand(c, toks)) {
      if (dquoteActiveExpansion(c)) return 'block';
      const opCheck = opView(c);
      if (RX.opPipeOrLt.test(opCheck)) return 'block';
      if (RX.opGt.test(opCheck)) {
        if (knowledgeOpViolation(c) !== '') return 'block';
      }
      if (RX.opAmpBare.test(opCheck)) return 'block';
      if (RX.opDollar.test(opCheck)) return 'block';
      if (RX.opBacktick.test(opCheck)) return 'block';
      return 'allow';
    }

    const opCheck2 = opView(c);
    if (RX.opLtGt.test(opCheck2)) return 'block';
    if (RX.opPipeBare.test(opCheck2)) return 'block';
    if (RX.opAmpBare.test(opCheck2)) return 'block';
    if (RX.opDollar.test(opCheck2)) return 'block';
    if (RX.opBacktick.test(opCheck2)) return 'block';

    if (testWkAkCommand(c)) return 'block';

    const seg = getWkShellSegments(c);
    if (!seg.ok) return 'block';
    const segments = seg.segments.filter((s) => s.trim() !== '');
    if (segments.length === 0) return 'deny';

    const allClasses = [];
    const readOnlyPending = [];
    for (const s of segments) {
      const cls = singleSegmentClass(s);
      if (cls === '') {
        if (segmentReadOnly(s)) {
          readOnlyPending.push(s);
          allClasses.push('read-only');
          continue;
        }
        return 'block';
      }
      allClasses.push(cls);
    }

    if (segments.length === 1) return 'allow';
    const knowledgeClasses = allClasses.filter((x) => x !== 'read-only');
    if (readOnlyPending.length === 0) return 'allow';
    const hasNonSkillReadKnowledge = knowledgeClasses.filter((x) => x !== 'skill-read').length > 0;
    if (hasNonSkillReadKnowledge) return 'block';
    if (allClasses.length > 0 && allClasses[0] === 'read-only') return 'block';
    return 'allow';
  } catch (e) {
    return 'deny';
  }
}

module.exports = { getWkKnowledgeOpVerdict, knowledgeOpViolation, isFreeMdEdit, kcTokens, commandPositionVerb };
