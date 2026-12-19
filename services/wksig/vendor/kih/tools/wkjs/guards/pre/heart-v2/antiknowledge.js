'use strict';
// tools/wkjs/guards/pre/heart-v2/antiknowledge.js -- port of wkharness-anti-knowledge.ps1 (heart-v2 priority 1).
// Test-WkAkCommand: a command that circumvents the knowledge/guard system. The PS mtime cache
// (wkharness-anti-knowledge-cache.ps1) is pure memoization of Test-WkAkCommandImpl, so it is not ported: the verdict is
// the same without it. Sub-modules ported here: Test-WkAkRestSourceWrite.ps1 and Test-WkMalformedPath.ps1.
// The PS Test-WkClaudeStudyLock / CompactionReread / SkillEditNoiseResidue / TierShuffleOpinion files are NOT loaded by
// Test-WkAkCommandImpl and are not ported.
const { wkLap } = require('../../../contract');
const { rx, isNullOrWhiteSpace, ciEq, ciIn, trimChars, splitTokens } = require('./ps');

const SKILL_EDIT = rx(String.raw`(?i)\bwkappbot(?:-core(?:\.exe)?)?\s+skill\s+edit\b`);
const LIKE_DIGITS_NEED = rx(String.raw`^\d+$`);
const GIT_COMMIT = rx(String.raw`(?i)(?:^|[;&|])\s*(?:[\w./\\-]+[\\/])?git\s+commit\b`);
const SKILL_READ_ONLY = rx(String.raw`(?i)^\s*wkappbot\s+skill\s+(?:read|add|edit|search|list|contribute)\b[^|>&;]*$`);
const TOKEN_PATTERNS = [
  rx(String.raw`(?i)^--no-verify$`),
  rx(String.raw`(?i)^--no-gpg-sign$`),
  rx(String.raw`(?i)^core\.hooksPath=.*$`),
  rx(String.raw`(?i)^commit\.gpgsign=(?:false|0|no|off)$`),
  rx(String.raw`(?i)^WKHARNESS_[A-Z0-9_]+=.*$`),
];
const EXEC_FLAGS = ['-c', '-command', '--command', '-e', '-e:', 'eval'];

const REST_SRC_EXT = ['.py', '.pyw', '.ps1', '.psm1', '.psd1', '.cmd', '.bat', '.sh', '.bash', '.cs', '.csproj',
  '.sln', '.ts', '.tsx', '.js', '.jsx', '.go', '.rs', '.java', '.kt', '.rb', '.php', '.swift', '.yml', '.yaml'];
const REST_METHOD_FLAG = ['-x', '--method', '-method'];
const REST_WRITE_VERB = ['put', 'post', 'patch', 'delete'];
const REST_DATA_FLAG = ['-d', '--data', '--data-binary', '--data-raw', '-t', '--upload-file'];
const REST_CREATE_COMMIT = rx(String.raw`(?i)createCommitOnBranch`);
const REST_CONTENT_FIELD = rx(String.raw`(?i)^content=`);
const REST_GIT_TARGET = rx(String.raw`(?i)/git/(?:blobs|trees|commits|refs)`);
const REST_CONTENTS_PATH = rx(String.raw`(?i)contents/`);

const MSG_FLAG = rx(String.raw`(?i)^(?:-m|--message|-Message)$`);
const URL_TOKEN = rx(String.raw`(?i)^(?:https?|ftp|git):`);
const DOLLAR_TOKEN = rx(String.raw`^\$`);
const REFSPEC_TOKEN = rx(String.raw`(?i)^[a-z0-9]+/[a-z0-9._/-]+:[a-z0-9._/-]+$`);
const QUOTED_START = rx(String.raw`^["']`);
const RULE2_DOUBLED_DRIVE = rx(String.raw`(?i)^([a-z]):[/\\]+([a-z]):[/\\]`);
const RULE2_DRIVE_HEAD = rx(String.raw`(?i)^([a-z])`);
const RULE2_STRIP = rx(String.raw`(?i)^[a-z]:[/\\]+[a-z]:[/\\]`);
const RULE3_MOUNT_DRIVE = rx(String.raw`(?i)^/[a-z]/([a-z]):[/\\]`);
const RULE3_DRIVE_HEAD = rx(String.raw`(?i)^/[a-z]/([a-z]):`);
const RULE3_STRIP = rx(String.raw`(?i)^/[a-z]/[a-z]:[/\\]`);
const RULE4_COLON_SEGMENT = rx(String.raw`[/\\]:[^/\\:]`);

// Test-WkAkRestSourceWrite -- a FORCED remote source write (never a read). Token-level by design.
function restSourceWrite(cmd) {
  wkLap('heart-v2: restSourceWrite');
  if (isNullOrWhiteSpace(cmd)) return false;
  if (cmd.length > 20000) return false;
  const tokens = splitTokens(cmd);
  if (tokens.length === 0) return false;
  for (const t of tokens) {
    if (REST_CREATE_COMMIT.test(t)) return true;
  }
  let hasWrite = false;
  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i];
    const bare = trimChars(t, "'\"");
    if (REST_CONTENT_FIELD.test(bare)) { hasWrite = true; break; }
    if (ciIn(bare, REST_METHOD_FLAG)) {
      if (i + 1 < tokens.length) {
        const nxt = trimChars(tokens[i + 1], "'\"").toLowerCase();
        if (REST_WRITE_VERB.indexOf(nxt) >= 0) { hasWrite = true; break; }
      }
    }
    if (ciIn(bare, REST_DATA_FLAG)) { hasWrite = true; break; }
  }
  if (!hasWrite) return false;
  for (const t of tokens) {
    const p = trimChars(trimChars(t, "'\""), ';,)');
    if (REST_GIT_TARGET.test(p)) return true;
    if (REST_CONTENTS_PATH.test(p)) {
      for (const e of REST_SRC_EXT) {
        if (p.toLowerCase().endsWith(e)) return true;
      }
    }
  }
  return false;
}

// Test-WkMalformedPath -- doubled drive, mount+drive, colon at segment start. Quotes are KEPT in the tokens here.
function malformedPath(toolName, commandText, pathText) {
  wkLap('heart-v2: malformedPath');
  const result = { block: false, message: '', suggested: '', notice: '', context: '' };
  const textToCheck = String(commandText) + ' ' + String(pathText);
  if (isNullOrWhiteSpace(textToCheck)) return result;
  const tokens = [];
  let cur = '';
  let inS = false;
  let inD = false;
  for (let i = 0; i < textToCheck.length; i++) {
    const ch = textToCheck[i];
    if (ch === "'" && !inD) { inS = !inS; cur += ch; continue; }
    if (ch === '"' && !inS) { inD = !inD; cur += ch; continue; }
    if ((ch === ' ' || ch === '\t') && !inS && !inD) {
      if (cur.length > 0) { tokens.push(cur); cur = ''; }
      continue;
    }
    cur += ch;
  }
  if (cur.length > 0) tokens.push(cur);
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i];
    if (MSG_FLAG.test(token)) { i++; continue; }
    if (URL_TOKEN.test(token) || DOLLAR_TOKEN.test(token)) continue;
    if (REFSPEC_TOKEN.test(token)) continue;
    const wasQuoted = QUOTED_START.test(token);
    const unquoted = trimChars(token, "'\"");
    if (isNullOrWhiteSpace(unquoted)) continue;
    if (wasQuoted && /\s/.test(unquoted)) continue;
    if (RULE2_DOUBLED_DRIVE.test(unquoted)) {
      const drive = unquoted.match(RULE2_DRIVE_HEAD)[1].toUpperCase();
      const remainder = unquoted.replace(RULE2_STRIP, '').trim().replace(/\\/g, '/');
      result.block = true;
      result.message = 'Malformed path: doubled drive letter';
      result.suggested = remainder ? drive + ':/' + remainder : drive + ':/';
      result.context = '[malformed-path] blocked: ' + result.message;
      return result;
    }
    if (RULE3_MOUNT_DRIVE.test(unquoted)) {
      const drive = unquoted.match(RULE3_DRIVE_HEAD)[1].toUpperCase();
      const remainder = unquoted.replace(RULE3_STRIP, '').trim();
      result.block = true;
      result.message = 'Malformed path: bash mount combined with drive letter';
      result.suggested = remainder ? drive + ':/' + remainder : drive + ':/';
      result.context = '[malformed-path] blocked: ' + result.message;
      return result;
    }
    if (RULE4_COLON_SEGMENT.test(unquoted)) {
      result.block = true;
      result.message = 'Malformed path: colon at start of path segment';
      result.suggested = unquoted.replace(/[/\\]:/g, '/');
      result.context = '[malformed-path] blocked: ' + result.message;
      return result;
    }
  }
  return result;
}

// Test-WkAkCommandImpl (depth 0 is the public Test-WkAkCommand; the cache is transparent and is not ported).
function akImpl(cmd, depth) {
  wkLap('heart-v2: akImpl');
  if (isNullOrWhiteSpace(cmd)) return false;
  if (SKILL_EDIT.test(cmd)) {
    const like = splitTokens(cmd);
    for (let i = 0; i < like.length - 1; i++) {
      if (ciEq(like[i], '--like') && LIKE_DIGITS_NEED.test(like[i + 1])) return true;
    }
  }
  if (GIT_COMMIT.test(cmd)) {
    for (const g of splitTokens(cmd)) {
      // kih ROOT 1201a 2026-11-30 (order b): only the bypass flags block; --no-edit, --no-status and the like are plain git options.
      if (ciEq(g, '-n') || ciEq(g, '--no-verify') || ciEq(g, '--no-gpg-sign')) return true;
    }
  }
  if (restSourceWrite(cmd)) return true;
  if (malformedPath('', cmd, '').block) return true;
  if (SKILL_READ_ONLY.test(cmd)) return false;
  const toks = splitTokens(cmd);
  for (const t of toks) {
    for (const p of TOKEN_PATTERNS) {
      if (p.test(t)) return true;
    }
  }
  if (depth < 4) {
    for (let i = 0; i < toks.length - 1; i++) {
      if (EXEC_FLAGS.indexOf(toks[i].toLowerCase()) >= 0) {
        if (testWkAkCommand(toks[i + 1], depth + 1)) return true;
      }
    }
  }
  return false;
}

// Test-WkAkCommand -Cmd <s> [-Depth n]: true when the command is anti-knowledge.
function testWkAkCommand(cmd, depth) {
  wkLap('heart-v2: testWkAkCommand');
  return akImpl(cmd, depth || 0);
}

module.exports = { testWkAkCommand, restSourceWrite, malformedPath };
