'use strict';
// tools/wkjs/guards/pre/heart-v2/multiread.js -- port of wkharness-check-multiread.ps1 (Get-WkMultiReadVerdict and
// Test-WkMrSegmentReadOnly). A shell command is lenient only when EVERY segment is provably read-only.
const { wkLap } = require('../../../contract');
const { rx, ciIn } = require('./ps');

const READ_ONLY_TOOLS = ['Read', 'Glob', 'Grep', 'LS', 'TodoRead', 'TaskGet', 'TaskList', 'TaskOutput', 'WebSearch', 'WebFetch'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];

const READ_CMD = rx(String.raw`^(?:cat\b|head\b|tail\b|ls\b|dir\b|pwd\b|echo\b|sed\b|wc\b|sort\b|uniq\b|cut\b|tr\b|less\b|more\b|bat\b|grep\b|rg\b|ag\b|awk\b|Get-Content\b|Get-ChildItem\b|Get-Item\b|Get-ItemProperty\b|Select-Object\b|Where-Object\b|ForEach-Object\b|Measure-Object\b|Select-String\b|Out-Host\b|Write-Host\b|Write-Output\b|jq\b|wkappbot(?:-core)?\b|git\b|gh\b|find\b|fd\b|which\b|type\b|file\b|stat\b|diff\b|ps\b|tasklist\b)`);

const GIT_FLAGS = String.raw`(?:\s+-[A-Za-z]\s+\S+|\s+--[A-Za-z][\w-]*(?:=\S+)?)*`;
const GIT_WRITE_SUBS = rx(String.raw`(?:^|\s)git` + GIT_FLAGS + String.raw`\s+(?:add|commit|push|pull|fetch|rm|mv|merge|rebase|cherry-pick|reset|restore|checkout|switch|clean|stash\s+(?:pop|drop|apply)|tag\s+-[adfm]|branch\s+-[dDm])`);
const GIT_READ_SUB = rx(String.raw`(?:^|\s)git` + GIT_FLAGS + String.raw`\s+(?:log|diff|show|status|ls-files|ls-tree|rev-list|rev-parse|describe|shortlog|` +
  String.raw`branch(?:\s+(?:-l|--list|-a|--all|-r|--remotes|--show-current))?|` +
  String.raw`tag(?:\s+(?:-l|--list))?|` +
  String.raw`stash\s+(?:list|show)|` +
  String.raw`remote\s+(?:-v|show|get-url)|` +
  String.raw`config\s+--(?:get|list)|` +
  String.raw`blame|grep|bisect\s+(?:log|visualize)|` +
  String.raw`format-patch|notes|` +
  String.raw`cat-file|hash-object\s+-t|` +
  String.raw`reflog)`);
const GH_WRITE_SUBS = rx(String.raw`(?:^|\s)gh\s+(?:pr\s+(?:create|merge|close|edit|review)|issue\s+(?:create|close|edit|delete|reopen)|release\s+(?:create|upload|delete|edit)|repo\s+(?:create|delete|fork|clone)|workflow\s+run|secret\s+(?:set|delete)|label\s+(?:create|delete|edit))`);
const WK_WRITE_SUBS = rx(String.raw`(?:^|\s)wkappbot(?:-core)?\s+(?:suggest\s+(?:(?!list|show|check\b)[a-z])|skill\s+(?:edit|add|contribute|install|delete|merge)|speak\b|cdp\b|ask\b|a11y\b|chat\b|file\s+(?:edit|write)|taskkill\b|eye\b|screensaver\b)`);
const SED_IN_PLACE = rx(String.raw`(?:^|\s)sed\s+(?:[^-\s]*-[^-\s]*i|-i)\b`);
const REDIRECT_WRITE = rx(String.raw`(?<![<>])>>?\s*(?!(?:/dev/null|nul|NUL)\b)\S`);
const ENV_PREFIX = rx(String.raw`^(?:[A-Za-z_][A-Za-z0-9_]*=(?:'[^']*'|"[^"]*"|\S*)\s+)+`);
const GH_API = rx(String.raw`(?:^|\s)gh\s+api\b`);
const GH_API_WRITE_FLAG = rx(String.raw`(?:\s-X\s*(?:PUT|POST|PATCH|DELETE)\b|--method[ =]\s*(?:PUT|POST|PATCH|DELETE)\b|\s-[fF]\s|--field\b|--raw-field\b|--input\b)`);
const GIT_HEAD = rx(String.raw`(?:^|\s)git\b`);
const GH_HEAD = rx(String.raw`(?:^|\s)gh\b`);
const WK_HEAD = rx(String.raw`(?:^|\s)wkappbot(?:-core)?\b`);
const SED_HEAD = rx(String.raw`(?:^|\s)sed\b`);

// Test-WkMrSegmentReadOnly: one segment, after the NAME=value env-prefix is stripped.
function segmentReadOnly(segment) {
  wkLap('heart-v2: segmentReadOnly');
  let s = String(segment).trim();
  if (s === '') return true;
  s = s.replace(ENV_PREFIX, '');
  if (REDIRECT_WRITE.test(s)) return false;
  if (!READ_CMD.test(s)) return false;
  if (GIT_HEAD.test(s)) {
    if (GIT_WRITE_SUBS.test(s)) return false;
    if (!GIT_READ_SUB.test(s)) return false;
    return true;
  }
  if (GH_HEAD.test(s)) {
    if (GH_WRITE_SUBS.test(s)) return false;
    if (GH_API.test(s) && GH_API_WRITE_FLAG.test(s)) return false;
    return true;
  }
  if (WK_HEAD.test(s)) {
    if (WK_WRITE_SUBS.test(s)) return false;
    return true;
  }
  if (SED_HEAD.test(s)) {
    if (SED_IN_PLACE.test(s)) return false;
    return true;
  }
  return true;
}

// Get-WkMultiReadVerdict -ToolName -Segments -> 'allow' | 'deny'
function getWkMultiReadVerdict(toolName, segments) {
  wkLap('heart-v2: getWkMultiReadVerdict');
  if (ciIn(toolName, READ_ONLY_TOOLS)) return 'allow';
  if (!ciIn(toolName, SHELL_TOOLS)) return 'deny';
  if (!segments || segments.length === 0) return 'deny';
  for (const seg of segments) {
    if (!segmentReadOnly(seg)) return 'deny';
  }
  return 'allow';
}

module.exports = { getWkMultiReadVerdict, segmentReadOnly };
