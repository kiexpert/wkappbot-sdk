'use strict';
// wkappbot skill read harness-busy-fleet-guard  # Usage: what it refuses, the one-move exit, and every exemption it keeps
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the ps1 keeps its own path until every leg is green
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: busy-fleet.selftest.js live-fires the INSTALLED mode, never a read
// tools/wkjs/guards/pre/busy-fleet.js -- owner order 2026-11-13 ("비지플릿도 설치본에서 잘 동작하는지 확인해주시오").
// MEASURED BY THE SPOKESMAN: an installed copy never ran busy-fleet at all. .claude/hooks/wkharness-run.sh sets FULL=""
// when .wk-user-install exists, so the pwsh hub (tools/wkharness.ps1 busy-fleet) is never reached, and tools/wkjs/guards/pre
// had no busy-fleet module -- the installed copy exited 0 where the checkout exited 2. This is that missing module, so the
// JS hub refuses in BOTH modes. Ported from tools/wkharness-guards-busyfleet.ps1 (the delegation-window scan) and
// tools/wkharness-guards-infra.ps1 lines 290-459 (the classifier, the exemptions and the two block messages), plus the
// helpers those call: Test-WkWkappbotTier0Command, Test-OpusParallelDelegationTarget, Test-WkReadonlyWkTool,
// Test-WkBusyFleetClaudeMdTarget, Test-WkBusyFleetNarrowedWhitelist, Test-WkHarnessSafeExemptForBusyFleet,
// Test-WkBusyFleetMcpExempt, Get-WkBusyFleetBlockMessage, Get-WkFleetWindowTier/Message, Get-WkSessionEverDelegated.
// USER-INSTALL STAND-DOWN (2026-11-13): on a user install (.wk-user-install at the harness root) busy-fleet returns null.
// Reason: user-facing defect, opencode-e2e c-write and c-edit failed with "ROOT must send a vanguard first". The guard
// still fires on the kih checkout. The opencode end-user seat (WK_OPENCODE_SESSION) and a subagent stay exempt, as in the ps1.
// WK_BUSY_FLEET=0 is NOT honoured: the ps1 comment records that kill-switch as an unauthorized bypass, removed 2026-07-07.
// Fail-open on every error and on an unreadable transcript: a guard that cannot read must not block.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');
const { knowledgeOp, knowledgeChain, unquotedShellText } = require('../common/knowledge-op');
const { isNonOwnerUserRow, isHarnessNotice } = require('./intent-lock/harness-notice');
const { decide: queueDecide, queuedOwnerCount } = require('./busy-fleet-queue');

// FIRST-REPORT GRACE (proto, 2026-11-16): until a SPOKESMAN seat has sent its first report, its READ-ONLY study calls pass.
// Only a POSITIVE refusal from first-report.firstReportReason (spokesman seat AND no report yet) grants the grace;
// every other outcome (not a spokesman, report already sent, missing or corrupt transcript, a throw) is the old behaviour.
const GRACE_GIT_READ_RE = /^\s*git(?:\s+-C\s+\S+)?\s+(?:log|show|fetch|diff|status)\b/;
const GRACE_WKHIPPO_READ_RE = /^\s*(?:[\w./\\-]*[\\/])?wkhippo\s+(?:reflex|trace|recall|foresee|recent|index|studied)\b/;
let firstReportModule = null;
function graceCommandReadOnly(cmd) {
  wkLap('busy-fleet: graceCommandReadOnly');
  // any redirect other than a stderr-only one, a command substitution or a backtick is a write
  const noErr = String(cmd).replace(/\s2>\s*(?:\/dev\/null|&1)(?=\s|$)/g, '');
  if (/>|`|\$\(/.test(noErr)) return false;
  if (/--output\b/.test(noErr)) return false;
  // every chained segment (split on && || ; |) must itself be a read; one write-capable segment refuses the whole line
  for (const seg of noErr.split(/\s*(?:&&|\|\||;|\|)\s*/)) {
    if (!seg.trim()) continue;
    if (GRACE_GIT_READ_RE.test(seg) || GRACE_WKHIPPO_READ_RE.test(seg)) continue;
    if (!shellReadOnly(seg)) return false;
  }
  return true;
}
function firstReportGraceApplies(o, cmd) {
  wkLap('busy-fleet: firstReportGraceApplies');
  try {
    if (!o.transcriptPath || !o.sessionId) return false;
    if (!graceCommandReadOnly(cmd)) return false;
    if (!firstReportModule) firstReportModule = require('../stop/first-report');
    const reason = firstReportModule.firstReportReason(o.transcriptPath, o.sessionId, o.repoRoot);
    return typeof reason === 'string' && reason.length > 0 && reason === firstReportModule.REFUSAL;
  } catch (_) {
    return false;
  }
}

const SHELL = ['Bash', 'PowerShell', 'shell_command'];
const WINDOW_MIN = 3;
const TAIL_LINES = 400;
const STAND_DOWN_BYTES = 13 * 1024 * 1024;   // owner 2026-10-24: at 13 MB the guard stands down (owner 2026-11-14: then it still refuses unless a sector follows the newest owner row)
const PAST_13MB_LINE = 'Past 13 MB the stand-down only holds once a sector was dispatched for the newest owner message.';
const QUEUE_MESSAGE = '[busy-fleet-guard] QUEUE REFUSAL: an owner message is queued with no sector window open. Dispatch one sector (Agent, model haiku) first, then retry this call.';

// ---- classifiers, each a port of its ps1 twin -------------------------------------------------
function isShell(toolName) {
  wkLap('busy-fleet: isShell');
  return SHELL.includes(String(toolName || ''));
}

function isWkappbotTier0(toolName, cmd) {
  wkLap('busy-fleet: isWkappbotTier0');
  if (!isShell(toolName)) return false;
  return /^\s*(?:[\w./\\]*[\\/])?wkappbot(?:-core)?(?:\.exe)?\s+(?:skill|suggest|a11y\s+(?:find|read)|cdp|file)\b/i.test(String(cmd || ''));
}

function isWkappbotWrite(toolName, cmd) {
  wkLap('busy-fleet: isWkappbotWrite');
  return isShell(toolName) && /^\s*(?:[\w:./\\]*[\\/])?wkappbot(?:-core)?(?:\.exe)?\s+file\s+(?:edit|write)\b/i.test(String(cmd || ''));
}

function isReadonlyWkTool(toolName, cmd) {
  wkLap('busy-fleet: isReadonlyWkTool');
  if (!isShell(toolName)) return false;
  return /^\s*(?:[\w./\\-]*[\\/])?(?:wkhippo|wkdoctor|wksplit|wk-cost|wk-reflexpay)\b/i.test(String(cmd || ''));
}

function isRemoteWrite(cmd) {
  wkLap('busy-fleet: isRemoteWrite');
  const c = String(cmd || '');
  if (!c.trim()) return false;
  if (/\bgh(?:\.exe)?\s+api\b/i.test(c)) {
    if (/(?:-X|--method)[\s=]*(?:PUT|POST|PATCH|DELETE)\b/i.test(c)) return true;
    if (/\s(?:-f|-F|--field|--raw-field|--input)(?:\s|=)/i.test(c)) return true;
  }
  if (/\bgh(?:\.exe)?\s+(?:pr\s+(?:merge|create|close|reopen|edit|review|ready|comment)|issue\s+(?:create|edit|close|reopen|delete|comment|transfer|pin)|release\s+(?:create|delete|edit|upload)|repo\s+(?:create|delete|edit|rename|archive|unarchive|fork|sync)|workflow\s+(?:run|enable|disable)|run\s+(?:rerun|cancel|delete)|secret\s+(?:set|delete)|variable\s+(?:set|delete)|gist\s+(?:create|edit|delete)|label\s+(?:create|edit|delete)|ruleset|cache\s+delete|auth\s+(?:login|refresh|token))\b/i.test(c)) return true;
  if (/\bgit\b(?:\s+-[cC]\s+\S+)*\s+(?:push|remote\s+(?:add|remove|rm|rename|set-url|set-head|prune)|send-pack)\b/i.test(c)) return true;
  return false;
}

function isGitCommand(toolName, cmd) {
  wkLap('busy-fleet: isGitCommand');
  if (isRemoteWrite(cmd)) return false;
  return isShell(toolName) && /^\s*git\b/i.test(String(cmd || ''));
}

function isGhCommand(toolName, cmd) {
  wkLap('busy-fleet: isGhCommand');
  if (isRemoteWrite(cmd)) return false;
  return isShell(toolName) && /^\s*(?:[\w.:/ \\-]+[/\\])?gh(?:\.exe)?\s/i.test(String(cmd || ''));
}

function isPushCommand(toolName, cmd) {
  wkLap('busy-fleet: isPushCommand');
  if (!isShell(toolName)) return false;
  const c = String(cmd || '');
  if (/[;&|<>`]|\$\(/.test(c)) return false;
  if (/^\s*(?:\.[\\/])?(?:wkpush\.sh|wk-push-minimal(?:\.cmd)?)\s/i.test(c)) return true;
  return /^\s*wkappbot(?:\.exe)?\s+file\s+write\s+\S+\s+--source-file\s+"?[^\s"]*[\\/]\.tmp[\\/][^\s"]+"?\s*$/i.test(c);
}

function isSkillCommand(toolName, cmd) {
  wkLap('busy-fleet: isSkillCommand');
  // $script:_WkSkillCmdPattern of wkharness-common-tier.ps1
  return isShell(toolName) && /^\s*wkappbot\s+(?:skill\b(?:\s+edit\b)?|a11y\s+(?:find|read)|cdp)\b/i.test(String(cmd || ''));
}

function isDelegationLauncher(toolName, cmd) {
  wkLap('busy-fleet: isDelegationLauncher');
  // Test-OpusParallelDelegationTarget: quoted spans are stripped first so a launcher NAME merely mentioned in a commit
  // message is not a dispatch; wkroot roots/list/status/help and wkroot -flags are read-only listings, not a delegation.
  if (!isShell(toolName)) return false;
  const c = String(cmd || '');
  if (!c) return false;
  const clean = c.replace(/'[^']*'/g, '').replace(/"[^"]*"/g, '');
  return /(?:^|[\r\n]|(?:&&|\|\||;|\|&|\||&)\s+)(?:[\w./\\]*[\\/])?(?:Agent\.(?:cmd|ps1)|codex\b|wk(?:codex|gemini|gpt|opus|sonnet|haiku|groq|cerbras|claude|ask)\b|wkroot(?:\.cmd)?(?=\s|$)(?!\s+(?:roots|list|status|help)\b|\s+-))/i.test(clean);
}

function isClaudeMdTarget(toolName, cmd, filePath) {
  wkLap('busy-fleet: isClaudeMdTarget');
  try {
    if (filePath && /(^|[\\/])CLAUDE\.md\s*$/i.test(String(filePath))) return true;
    const c = String(cmd || '');
    if (!c || !isShell(toolName)) return false;
    if (!/^\s*(?:[\w:./\\-]*[\\/])?wkappbot(?:-core)?(?:\.exe)?\s+file\s+(?:edit|write)\b/i.test(c)) return false;
    const w = /\bfile\s+write\s+(?:"([^"]+)"|'([^']+)'|(\S+))/i.exec(c);
    if (w) {
      const target = w[1] !== undefined ? w[1] : (w[2] !== undefined ? w[2] : w[3]);
      return /(^|[\\/])CLAUDE\.md$/i.test(target);
    }
    const e = /\bfile\s+edit\b([\s\S]*)$/i.exec(c);
    if (e) {
      const rest = e[1].replace(/"[^"]*"/g, ' ').replace(/'[^']*'/g, ' ');
      const tokens = rest.split(/\s+/).filter((t) => t && !/^--/.test(t));
      if (!tokens.length) return false;
      return /(^|[\\/])CLAUDE\.md$/i.test(tokens[tokens.length - 1]);
    }
    return false;
  } catch (_) {
    return false;
  }
}

function mcpExempt(toolName) {
  wkLap('busy-fleet: mcpExempt');
  const t = String(toolName || '');
  if (/^mcp__.+__(?:get|list|read|search|check)_/.test(t)) return true;
  if (/^mcp__.+__(?:get|list|read|search|check|query|export)$/.test(t)) return true;
  if (/^mcp__.+__[a-z0-9_]+_(?:read|get|list)$/.test(t)) return true;
  if (/^mcp__claude-code-remote__(?:send_message|create_session|interrupt_session|add_repo|register_repo_root|send_later|create_trigger|update_trigger|fire_trigger|delete_trigger)$/.test(t)) return true;
  if (/^mcp__github__(?:create_pull_request|merge_pull_request|update_pull_request_branch|update_pull_request)$/.test(t)) return true;
  return false;
}

// A .NET pattern with leading inline flags ("(?i)", "(?im)") as a JS RegExp. JS has no inline flags, so new RegExp('(?i)...') THROWS:
// the first cut of this module skipped EVERY harness:safe rule that way and refused even `wkappbot skill edit` (measured live 2026-11-13).
function dotnetRegex(expr) {
  wkLap('busy-fleet: dotnetRegex');
  let src = String(expr); let flags = '';
  for (;;) {
    const m = /^\(\?([imsx]+)\)/.exec(src);
    if (!m) break;
    for (const f of m[1]) if ('ims'.includes(f) && !flags.includes(f)) flags += f;
    src = src.slice(m[0].length);
  }
  return new RegExp(src, flags);
}

// ---- the ps1 hub's EARLY EXITS, which sit in FRONT of busy-fleet (tools/wkharness.ps1 lines 640-740, 800-804) -------------------
const READ_ONLY_TOOLS = ['Read', 'Grep', 'Glob', 'NotebookRead', 'TodoWrite', 'TodoRead', 'ListMcpResources', 'ReadMcpResource'];

function shellReadOnly(command) {
  wkLap('busy-fleet: shellReadOnly');
  // Test-WkShellReadOnly: deny-by-default and quote-aware; any write/exec/subshell/redirect falls THROUGH to the guards.
  const cmd = String(command === null || command === undefined ? '' : command);
  if (!cmd.trim()) return false;
  const stripped = cmd.replace(/2>&1/g, '').replace(/2>\$null/g, '').replace(/2>\/dev\/null/g, '').replace(/2>NUL/g, '');
  if (/[^-]>>?/.test(stripped)) return false;
  const noQuotes = stripped.replace(/"[^"]*"/g, '').replace(/'[^']*'/g, '').replace(/\{[^{}]*\}/g, '');
  if (/[$`(]|\$\(|;|&&|\|\||\bbacktick\b/.test(noQuotes)) return false;
  if (/(?<![2])&(?!>)/.test(noQuotes)) return false;
  const writeExec = ['Set-Content', 'Add-Content', 'Out-File', 'Remove-Item', 'New-Item', 'Move-Item', 'Copy-Item', 'Clear-Content', 'Rename-Item',
    'Invoke-Expression', 'iex', 'Invoke-Command', 'Start-Process', 'Stop-Process', 'Start-Job', 'Set-Variable', 'Set-ItemProperty', 'New-ItemProperty',
    'Remove-ItemProperty', 'rm', 'mv', 'cp', 'dd', 'mkfifo', 'truncate', 'tee', 'bash', 'sh', 'pwsh', 'powershell', 'cmd', 'node', 'python', 'python3',
    'python2', 'git', 'wkedit', 'wkappbot', 'wkcodex'];
  const lower = cmd.toLowerCase();
  for (const w of writeExec) {
    const esc = w.toLowerCase().replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    if (new RegExp('(?<![a-z0-9_-])' + esc + '(?![a-z0-9_-])').test(lower)) return false;
  }
  if (/\b(?:Set|New|Remove|Move|Copy|Clear|Stop|Start|Restart|Export|Import|Register|Unregister|Enable|Disable|Invoke|Send|Publish|Push|Pop|Update|Reset|Rename)-/i.test(noQuotes)) return false;
  const segments = []; let cur = ''; let inS = false; let inD = false;
  for (const c of cmd) {
    if (c === "'") { inS = !inS; cur += c; } else if (c === '"') { if (!inS) inD = !inD; cur += c; } else if (c === '|') {
      if (inS || inD) cur += c; else { segments.push(cur.trim()); cur = ''; }
    } else cur += c;
  }
  segments.push(cur.trim());
  const bash = new Set(['cat', 'head', 'tail', 'less', 'more', 'nl', 'wc', 'sort', 'uniq', 'cut', 'tr', 'rev', 'column', 'tac', 'grep', 'egrep', 'fgrep', 'find', 'od',
    'xxd', 'strings', 'file', 'stat', 'basename', 'dirname', 'echo', 'printf', 'ls', 'pwd', 'env', 'which', 'type', 'true', 'false', 'test', '[']);
  const ps = new Set(['get-content', 'get-childitem', 'get-item', 'get-itemproperty', 'select-object', 'select-string', 'where-object', 'sort-object', 'measure-object',
    'format-table', 'format-list', 'format-wide', 'out-string', 'convertfrom-json', 'convertto-json', 'group-object', 'write-output', 'write-host', 'write-verbose',
    'test-path', 'split-path', 'join-path', 'resolve-path', 'gc', 'cat', 'type', 'ls', 'dir', 'gci', 'gi', 'sls', 'sort', 'where', 'measure', 'ft', 'fl', 'select',
    'group', 'foreach-object', 'foreach', '%', '?']);
  for (const seg of segments) {
    if (!seg.trim()) continue;
    const t = seg.replace(/^\s+/, '');
    if (/\bfind\b.*-(?:exec|delete|fdelete)\b/i.test(t)) return false;
    const headRaw = t.split(/\s+/)[0].replace(/^[&.]+/, '');
    const head = headRaw.replace(/.*[/\\]/, '').replace(/\.(?:exe|cmd|bat|ps1|sh)$/, '').toLowerCase();
    if (bash.has(head) || ps.has(head) || (head === 'sed' && /^sed\s+-n\s+(['"]?)\d+(?:,(?:\d+|\$))?p\1(?:\s+[^\s;&|<>-][^\s;&|<>]*)+\s*$/.test(t))) continue;  // a print-only sed -n 'A,Bp' FILE is a read (spokesman 1114)
    return false;
  }
  return true;
}


// harness:safe rules of the repo CLAUDE.md / REFLEX.md plus the two global copies. Fail-open to false.
function safeRuleExempt(toolName, cmd, filePath, repoRoot, env) {
  wkLap('busy-fleet: safeRuleExempt');
  try {
    if (!isShell(toolName)) return false;
    if (/[|&;><`$(){}]/.test(unquotedShellText(cmd))) return false;
    const e = env || process.env;
    let text = '';
    for (const f of ['CLAUDE.md', 'REFLEX.md']) {
      if (!repoRoot) continue;
      try { text += '\n' + fs.readFileSync(path.join(repoRoot, f), 'utf8'); } catch (_) { /* absent */ }
    }
    const home = e.USERPROFILE || e.HOME || '';
    if (home) {
      for (const f of ['CLAUDE.md', 'REFLEX.md']) {
        try { text += '\n' + fs.readFileSync(path.join(home, '.claude', f), 'utf8'); } catch (_) { /* absent */ }
      }
    }
    if (!text.trim()) return false;
    const target = String(toolName) + '(' + (cmd ? cmd : (filePath || '')) + ')';
    for (const m of text.matchAll(/^##\s+harness:(\w+)\s+(.+)$/gim)) {
      if (m[1].toLowerCase() !== 'safe') continue;
      let expr = m[2].replace(/\r$/, '');
      const clean = /^clean:([\s\S]+)$/.exec(expr);
      if (clean) expr = clean[1];
      expr = expr.replace(/●\s*/g, '');
      try { const rx = dotnetRegex(expr); if (rx && rx.test(target)) return true; } catch (_) { /* one bad rule never stops the rest */ }
    }
    return false;
  } catch (_) {
    return false;
  }
}

// Test-WkBusyFleetNarrowedWhitelist: with no window open exactly these categories pass; everything else is a block target.
function narrowedWhitelist(toolName, cmd, filePath, repoRoot, env) {
  wkLap('busy-fleet: narrowedWhitelist');
  const c = String(cmd || '');
  const bare = unquotedShellText(c);
  if (isShell(toolName)) {
    if (/^\s*wkappbot\s+skill\s+(?:read|search|list)\b/i.test(c) && !/wkappbot\s+skill\s+(?:edit|add|contribute|delete)\b/i.test(c) && knowledgeOp(toolName, cmd)) return true;
    if (/^\s*wkhippo\s+(?:read|recall|foresee|status|export|get|trace|chatlog)\b/i.test(c)) return true;
    if (/^\s*(?:[\w.:/\\]*[\\/])?wkroot(?:\.cmd)?\s+(?:[A-Za-z]:[\\/]|\.{1,2}[\\/]|(?:tell|send|why|roots)\b)/i.test(c)) return true;
  }
  if (toolName === 'Read' && filePath) return true;
  if (['Agent', 'spawn_agent', 'delegate_task', 'sub_agent', 'dispatch_agent', 'SendMessage', 'TaskStop', 'ToolSearch', 'ManageSubagent', 'ManageSubagents'].includes(String(toolName))) return true;
  if (isShell(toolName)) {
    // The site keeps its OWN narrow launcher list: adopting the shared union would admit Agent.ps1, codex and the whole
    // wk-model family with no window open, a relaxation arriving as a refactor side effect.
    if (/^\s*(?:Agent\.cmd|wkcodex(?:\.sh|\.cmd)?)\b/i.test(c)) {
      if (/[;|&>`$]/.test(c)) return false;
      return true;
    }
  }
  if (isShell(toolName)) {
    if (/[|&;><`$(){}]/.test(bare)) return false;
    if (/^\s*(?:grep|rg|Get-Content)\b/i.test(c)) return true;
    if (/^\s*wkappbot\s+skill\s+read\b/i.test(c) && !/wkappbot\s+skill\s+(?:edit|add|contribute|delete)\b/i.test(c)) return true;
  }
  if (isShell(toolName) && !/[|&;><`$(){}]/.test(bare)) {
    if (safeRuleExempt(toolName, cmd, filePath, repoRoot, env)) return true;
  }
  return false;
}

// ---- the delegation window ---------------------------------------------------------------------
// OWNER ORDER 2026-11-13 (spokesman): a delegation counts ONLY from a real record -- a tool_use row of an Agent / launcher dispatch THIS session made,
// its tool_result, or a task-notification row that names such a dispatch -- matched by the row's JSON type and fields, never by plain text. The first
// cut scanned raw lines for the words "task-notification" and "completed", so a Grep result that merely CONTAINED them opened the window (measured:
// reading this guard's own source did exactly that). Every transcript line is parsed; a line that does not parse, or whose fields do not say
// dispatch or completion, counts for nothing.
const DISPATCH_TOOL_RE = /^(?:Agent|Task|spawn_agent|multi_agent_v1\.spawn_agent|delegate_task|sub_agent|dispatch_agent)$/;
const LAUNCHER_HEAD_RE = /^\s*(?:[\w./\\]*[\\/])?(?:Agent\.(?:cmd|ps1)|codex|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgemini|wkagy|wkask)\b/;
const CODEX_SPAWN_RE = /^(?:(?:functions|tools)\.)?(?:spawn_agent|multi_agent_v1\.spawn_agent)$/;
const CODEX_WAIT_RE = /^(?:(?:functions|tools)\.)?(?:wait_agent|multi_agent_v1\.wait_agent)$/;
const NOTIFY_RE = /<task-notification>[\s\S]*?<status>\s*(?:completed|finished)\s*<\/status>/i;

function parseRow(line) {
  wkLap('busy-fleet: parseRow');
  try { const r = JSON.parse(line); return r && typeof r === 'object' && !Array.isArray(r) ? r : null; } catch (_) { return null; }
}

function rowBlocks(row) {
  wkLap('busy-fleet: rowBlocks');
  const c = row && row.message && row.message.content;
  return Array.isArray(c) ? c.filter((b) => b && typeof b === 'object') : [];
}

function rowText(row) {
  wkLap('busy-fleet: rowText');
  const c = row && row.message && row.message.content;
  if (typeof c === 'string') return c;
  return rowBlocks(row).map((b) => (typeof b.text === 'string' ? b.text : '')).join('\n');
}

// The dispatches one row makes: [{id}] -- Claude assistant tool_use blocks, or a Codex function_call row. Empty for every other row.
function rowDispatches(row) {
  wkLap('busy-fleet: rowDispatches');
  const out = [];
  if (row.type === 'assistant') {
    for (const b of rowBlocks(row)) {
      if (b.type !== 'tool_use') continue;
      const name = String(b.name || '');
      const cmd = b.input && typeof b.input.command === 'string' ? b.input.command : '';
      if (DISPATCH_TOOL_RE.test(name) || (SHELL.includes(name) && LAUNCHER_HEAD_RE.test(cmd))) out.push({ id: String(b.id || '') });
    }
  } else if (row.type === 'response_item') {
    const p = row.payload && typeof row.payload === 'object' ? row.payload : row;
    if (p.type === 'function_call' && CODEX_SPAWN_RE.test(String(p.name || ''))) out.push({ id: String(p.call_id || '') });
  }
  return out;
}

// Was this exact dispatch refused by a PreToolUse guard (its command never ran)? Looks at the next few rows for the paired result.
function dispatchRefused(rows, index, id) {
  wkLap('busy-fleet: dispatchRefused');
  if (!id) return false;
  const end = Math.min(index + 6, rows.length - 1);
  for (let j = index + 1; j <= end; j++) {
    const r = rows[j];
    if (!r) continue;
    for (const b of rowBlocks(r)) {
      if (b.type === 'tool_result' && b.tool_use_id === id) {
        const t = typeof b.content === 'string' ? b.content : JSON.stringify(b.content || '');
        return b.is_error === true && /PreToolUse:[A-Za-z]+\s+hook error:/.test(t);
      }
    }
    const p = r.payload && typeof r.payload === 'object' ? r.payload : null;
    if (p && p.type === 'function_call_output' && p.call_id === id) return /PreToolUse:[A-Za-z]+\s+hook error:/.test(JSON.stringify(p.output || ''));
  }
  return false;
}

// Timestamps (ms) of every real delegation event in the tail of the transcript: dispatches, results of dispatches, task-notification rows that name a
// dispatch of this session, and Codex wait_agent outputs. Pure over the parsed rows; the file read is the caller's.
function delegationEvents(rows) {
  wkLap('busy-fleet: delegationEvents');
  const events = []; const dispatched = new Set(); const waits = new Set();
  rows.forEach((row, i) => {
    if (!row) return;
    const ts = Date.parse(row.timestamp);
    const stamp = Number.isNaN(ts) ? null : ts;
    for (const d of rowDispatches(row)) {
      if (dispatchRefused(rows, i, d.id)) continue;
      if (d.id) dispatched.add(d.id);
      if (stamp !== null) events.push(stamp);
    }
    if (row.type === 'response_item') {
      const p = row.payload && typeof row.payload === 'object' ? row.payload : row;
      if (p.type === 'function_call' && CODEX_WAIT_RE.test(String(p.name || '')) && p.call_id) waits.add(String(p.call_id));
      if (p.type === 'function_call_output' && waits.has(String(p.call_id || ''))) {
        const o = JSON.stringify(p.output || '');
        if (/\b(?:completed|finished)\b/i.test(o) && !/\b(?:timeout|timed out|failed|error|cancelled)\b/i.test(o) && stamp !== null) events.push(stamp);
      }
    }
    if (row.type !== 'user') return;
    const blocks = rowBlocks(row);
    const results = blocks.filter((b) => b.type === 'tool_result');
    if (results.length) {
      // a dispatch's own result: only a tool_result PAIRED with a dispatch this session made, and not an error
      for (const b of results) if (dispatched.has(String(b.tool_use_id || '')) && b.is_error !== true && stamp !== null) events.push(stamp);
      return;   // a tool_result row is data (a Grep or Read output), never a notification
    }
    const text = rowText(row);
    const m = NOTIFY_RE.exec(text);
    if (m) {
      const ids = []; for (const x of text.matchAll(/<tool-use-id>\s*([^<\s]+)\s*<\/tool-use-id>/g)) ids.push(x[1]);
      if (ids.some((id) => dispatched.has(id)) && stamp !== null) events.push(stamp);
    }
  });
  return events;
}

function lastDelegationTs(transcriptPath) {
  wkLap('busy-fleet: lastDelegationTs');
  try {
    const all = fs.readFileSync(transcriptPath, 'utf8').split(/\r?\n/).filter((l) => l !== '');
    const lines = all.length > TAIL_LINES ? all.slice(all.length - TAIL_LINES) : all;
    const ev = delegationEvents(lines.map(parseRow));
    return ev.length ? Math.max.apply(null, ev) : null;
  } catch (_) {
    return null;
  }
}

function sessionEverDelegated(transcriptPath) {
  wkLap('busy-fleet: sessionEverDelegated');
  // Get-WkSessionEverDelegated: the WHOLE transcript, not the 400-line tail; a cheap substring prefilter keeps the parse to candidate rows only.
  try {
    const all = fs.readFileSync(transcriptPath, 'utf8').split(/\r?\n/); for (let i = 0; i < all.length; i++) { const line = all[i];
      if (!line || !(line.includes('tool_use') || line.includes('function_call'))) continue;
      const row = parseRow(line);
      if (row && rowDispatches(row).some((d) => !dispatchRefused(all.slice(i, i + 7).map(parseRow), 0, d.id))) return true;   // seat 1204a: a guard-refused dispatch never ran
    }
    return false;
  } catch (_) {
    return false;
  }
}

// ---- the refusal text, byte for byte the ps1's -------------------------------------------------
function fleetWindowTier(bytes) {
  wkLap('busy-fleet: fleetWindowTier');
  if (bytes < 3 * 1024 * 1024) return { WindowSeconds: 180, TierName: 'Open' };
  if (bytes < 5 * 1024 * 1024) return { WindowSeconds: 60, TierName: 'Narrow' };
  return { WindowSeconds: 30, TierName: 'Locked' };   // never zero: an unsatisfiable window would hard-block every call
}

function fleetWindowMessage(tier) {
  wkLap('busy-fleet: fleetWindowMessage');
  const sizeNum = tier.TierName === 'Open' ? 'under 3MB' : (tier.TierName === 'Narrow' ? '3-5MB' : '5MB or more');
  let msg = '[busy-fleet-window] Transcript is ' + sizeNum + ' (' + tier.TierName + ' tier, ' + tier.WindowSeconds + 's window).\n';
  msg += '  Parallel-sector delegation always allowed to keep load distributed.\n';
  msg += '  Knowledge-ification (skill edits) always allowed, pace-exempt.\n';
  if (tier.TierName === 'Locked') {
    msg += '  See briefing at -> wkappbot skill read harness-busy-fleet-guard for recovery steps.\n';
    msg += '  (Report summary to .md file, never .txt)\n';
  } else {
    msg += '  Monitor window via .txt files for status updates.\n';
  }
  return msg;
}

function blockMessage(everDelegated, transcriptBytes) {
  wkLap('busy-fleet: blockMessage');
  const head = everDelegated
    ? '[busy-fleet-guard] THE FLEET IS IDLE AND THE WORK IN FRONT OF YOU IS STILL YOURS TO HAND OVER. You have delegated in this session, so this is NOT a first-vanguard prompt -- do not read it as permission earned. The window simply reopens for every piece of real work, because the point was never one dispatch: it is that EXECUTION belongs to the fleet and JUDGEMENT belongs to you. If you are about to type source, that is the signal to delegate, not the exception to it.'
    : '[busy-fleet-guard] ROOT must send a vanguard first -- no delegation has been dispatched or completed in this session.';
  const body = [
    '  ROOT conducts, the fleet executes -- ROOT is the user\'s spokesperson, not a typist.',
    '  BEST MOVE: split into CONFLICT-FREE SECTORS (one non-overlapping file/area each) and fire them as PARALLEL delegations in ONE message, then ROOT merges each proto:',
    "    Agent(model:'haiku'|'sonnet') x N   or   Agent.cmd --model haiku '<task>'",
    '  (A single delegate also unblocks; parallel sectors keep the whole fleet busy + conflict-free.)',
    '  DELEGATE WELL (read these BEFORE you write the brief -- the next two guards check exactly this):',
    '    wkappbot skill read agent-dispatch-preflight   # the 5-step pre-dispatch checklist',
    '    wkappbot skill read harness-agent-brief-guard  # what a brief must carry: 3 skill reads, the 5-part SPEC, and the spec recorded as a TODO: step in a task-specific skill',
    '    wkappbot skill read orchestrate-sectors-parallel-while-knowledgeifying   # how to cut disjoint sectors for parallel dispatch',
    '  -> wkappbot skill read harness-busy-fleet-guard',
    '',
  ].join('\n');
  let window = '';
  if (transcriptBytes > 0) {
    try { window = '\n' + fleetWindowMessage(fleetWindowTier(transcriptBytes)); } catch (_) { window = ''; }
  }
  return head + '\n' + body + window;
}

const REPEAT_MESSAGE = '[busy-fleet-guard] Second call -- this one has to be REAL work. A vanguard already ran, so another read-only dispatch does not count.\n  ONE SECTOR OPENS THE WINDOW: dispatch one Agent (model haiku) whose brief lists the exact commands to run and the ONE file it may write, then retry this call. Send three in one message only when the work splits into disjoint files; a read-only dispatch also counts for a read or MCP call, and disjoint sectors mean nothing collides on merge.\n  Each commando BUILDS or MEASURES something and brings back its own evidence.\n  From a senior Opus, plainly:\n    - Asking whether to delegate work the policy already assigns is not caution -- it is wanting the failure shared. Decide, act, report the decision.\n    - Ask for the CAUSE (the line the mechanism prints about itself), never the outcome. Then re-run it yourself.\n    - Agents make parts; ROOT makes the system. Keep the wiring, the merge, and the knowledge.\n  wkappbot skill read orchestrate-sectors-parallel-while-knowledgeifying\n  -> wkappbot skill read harness-busy-fleet-guard';

// ---- the verdict ---------------------------------------------------------------------------------
// ---- past 13 MB (owner 2026-11-14) -------------------------------------------------------------
// The owner's own words: a real prompt or a queued prompt. A tool result, metadata, a skill body or a harness notice is not one.
function isOwnerRow(row) {
  wkLap('busy-fleet: isOwnerRow');
  if (row.type === 'queue-operation') {
    if (row.operation !== 'enqueue' || typeof row.content !== 'string') return false;
    const t = row.content.trim();
    return !!t && !t.startsWith('<') && !isHarnessNotice(t);
  }
  if (row.type !== 'user' || isNonOwnerUserRow(row)) return false;
  const t = rowText(row).trim();
  return !!t && !t.startsWith('<') && !isHarnessNotice(t);
}

// True when a sector was dispatched AFTER the newest owner row, or when the transcript holds no owner row (fail-open).
// Scans from the END and stops at the first owner row or real dispatch, so the cost is the rows since the owner last spoke.
function sectorSinceOwner(transcriptPath) {
  wkLap('busy-fleet: sectorSinceOwner');
  try {
    const lines = fs.readFileSync(transcriptPath, 'utf8').split(/\r?\n/).filter((l) => l !== '');
    for (let i = lines.length - 1; i >= 0; i--) {
      const row = parseRow(lines[i]);
      if (!row) continue;
      const dispatches = rowDispatches(row);
      if (dispatches.length) {
        // dispatchRefused reads the next six rows; a dispatch its PreToolUse guard refused never ran, so it opens nothing
        const near = [row];
        for (let j = i + 1; j <= Math.min(i + 6, lines.length - 1); j++) near.push(parseRow(lines[j]));
        if (dispatches.some((d) => !dispatchRefused(near, 0, d.id))) return true;
        continue;
      }
      if (isOwnerRow(row)) return false;
    }
    return true;
  } catch (_) { return true; }
}

// Returns the refusal text, or null to allow. Exposed for the selftest; check() wraps it fail-open.
function isUserInstall(repoRoot) {
  wkLap('busy-fleet: isUserInstall');
  try {
    const noGit = (root) => !fs.existsSync(path.join(root, '.git'));
    // the harness root this module runs from (tools/wkjs/guards/pre -> four levels up) is the install marker's home
    const selfRoot = path.join(__dirname, '..', '..', '..', '..');
    if (fs.existsSync(path.join(selfRoot, '.wk-user-install'))) return noGit(selfRoot);
    let dir = path.resolve(repoRoot || process.cwd());
    for (;;) {
      if (fs.existsSync(path.join(dir, 'tools'))) return fs.existsSync(path.join(dir, '.wk-user-install')) && noGit(dir);
      const parent = path.dirname(dir);
      if (parent === dir) return false;
      dir = parent;
    }
  } catch (_) { return false; }
}

function verdict(o) {
  wkLap('busy-fleet: verdict');
  const toolName = String(o.toolName || '');
  const cmd = String(o.command || '');
  const filePath = String(o.filePath || '');
  const repoRoot = o.repoRoot || '';
  const env = o.env || process.env;
  const transcript = o.transcriptPath || '';

  if (o.isSubagent) return null;
  if (o.isOpencodeSession) return null;
  if (o.userInstall !== undefined ? o.userInstall : isUserInstall(repoRoot)) return null;
  // The ps1 hub never lets these reach busy-fleet at all, so the JS hub must not either.
  if (READ_ONLY_TOOLS.includes(toolName)) return null;
  if (/^(?:Bash|PowerShell|run_shell_command)$/i.test(toolName) && shellReadOnly(cmd)) return null;
  if (knowledgeOp(toolName, cmd) || knowledgeChain(toolName, cmd)) return null;   // seat 1204a: a semicolon-only skill chain is the forced-study remedy

  const wkappbotWrite = isWkappbotWrite(toolName, cmd);
  const readonlyWk = isReadonlyWkTool(toolName, cmd);
  const wkappbotAny = isWkappbotTier0(toolName, cmd);
  const delegateLauncher = isDelegationLauncher(toolName, cmd);
  const wkharnessCall = isShell(toolName) && /wkharness(?:-status|-health)?\.ps1/i.test(cmd);

  let directExec; const mdTier0 = isClaudeMdTarget(toolName, cmd, filePath) || (/^(?:Edit|Write|MultiEdit)$/.test(toolName) && /\.md$/i.test(filePath));
  if (mdTier0) directExec = false; // TIER0: an Edit or Write of any .md file is never busy-fleet-blockable (claude-md-harness-rules step 1)
  else if (['Agent', 'Read', 'Task', 'spawn_agent', 'delegate_task', 'sub_agent', 'dispatch_agent'].includes(toolName)) directExec = false;
  else if (wkappbotWrite) directExec = true;
  else if (['apply_patch', 'write_file', 'create_file', 'write_to_file', 'replace', 'multi_replace_file_content', 'replace_file_content'].includes(toolName)) directExec = true;
  else if (isShell(toolName) && /^\s*\.[\\/]wk/i.test(cmd) && !readonlyWk) directExec = true;
  else if (isShell(toolName) || ['Edit', 'Write', 'Update', 'NotebookEdit', 'MultiEdit', 'Artifact', 'EnterWorktree', 'ExitWorktree'].includes(toolName)) {
    directExec = !isGitCommand(toolName, cmd) && !isGhCommand(toolName, cmd) && !isPushCommand(toolName, cmd) &&
      !isSkillCommand(toolName, cmd) && !readonlyWk && !wkappbotAny && !wkharnessCall && !delegateLauncher;
  } else directExec = false;

  // NARROWED-WHITELIST SEAM: only NARROWS an existing exemption; never widens a block.
  if (!directExec && !mdTier0) {
    if (!narrowedWhitelist(toolName, cmd, filePath, repoRoot, env)) directExec = true;
  }
  // owner 2026-10-11: a harness:safe command is never a busy-fleet direct-exec
  if (directExec && safeRuleExempt(toolName, cmd, filePath, repoRoot, env)) directExec = false;
  if (!directExec) return null;
  // FIRST-REPORT GRACE SEAM: a read-only study call from a spokesman seat with no first report yet passes (fail-open to the old refusal).
  if (isShell(toolName) && firstReportGraceApplies({ transcriptPath: transcript, repoRoot, sessionId: o.sessionId }, cmd)) return null;

  let lastDeleg = (o.lastDelegationTs !== undefined) ? o.lastDelegationTs : (transcript ? lastDelegationTs(transcript) : null);
  let fleetActive = false;
  if (lastDeleg !== null && lastDeleg !== undefined) fleetActive = (Date.now() - lastDeleg) / 60000 < WINDOW_MIN;

  // the transcript size is read here, before the exemptions, because past 13 MB the stop-lint exemption below is judged by the owner-row rule
  let bytes = 0;
  if (o.transcriptBytes !== undefined) bytes = o.transcriptBytes;
  else if (transcript) { try { bytes = fs.statSync(transcript).size; } catch (_) { bytes = 0; } }
  const pastStandDown = bytes >= STAND_DOWN_BYTES;
  // LANDING IS NOT TYPING: a single git add/commit/push of work already written never needs a delegation.
  if (isShell(toolName) && /^\s*git(?:\s+-C\s+\S+)?\s+(?:add|commit|push)\b/.test(cmd) && !/(?:&&|\|\||;|\|)/.test(cmd.replace(/"[^"]*"|'[^']*'/g, ''))) return null;
  if (isShell(toolName) && /^\s*(?:bash\s+)?\S*wkpush\.sh\s+(?:-C\s+\S+\s+)?-m\s/.test(cmd) && !/(?:&&|\|\||;|\||>)/.test(cmd)) return null;
  // A BARE cd TO A REPO ROOT IS NAVIGATION, NOT TYPING.
  const cdm = /^\s*cd\s+["']?([^\s;&|"']+)["']?\s*$/.exec(cmd);
  if (isShell(toolName) && cdm) { try { if (fs.existsSync(path.join(cdm[1], '.git'))) return null; } catch (_) { /* not a repo */ } }
  // A READ-ONLY wkhippo QUERY IS KNOWLEDGE, NOT TYPING; wk-stop-lint is the stop-loop-breaker's own remedy.
  if (isShell(toolName) && !/(?:&&|\|\||;|\||>)/.test(cmd)) {
    if (/^\s*wkhippo\s+(?:reflex|trace|recall|foresee|recent|index|studied)\b/.test(cmd)) return null;
    // C8 2026-11-22: the lint always passes (also past the stand-down), as harness-busy-fleet-guard says; bare or with args.
    if (/^\s*(?:pwsh|powershell)\s+-NoProfile\s+-File\s+\S*wk-stop-lint\.ps1(?:\s|$)/.test(cmd)) return null;
  }
  // The same query with a path prefix (bin/wkhippo) or a stderr-only redirect (2>/dev/null, 2>&1) is still a read; any other > stays a write.
  if (isShell(toolName)) {
    const noErr = String(cmd).replace(/\s2>\s*(?:\/dev\/null|&1)(?=\s|$)/g, '');
    if (require('./busy-fleet-readonly').isReadOnlyQuery(cmd)) return null; // seat 1125: read-only queries, pipes into read-only filters, python wkhippo tools, read-only git
    // A long study is redirected to a scratch file: ONE > or >> into a .tmp path that is not source passes (owner 2026-11-16, seat 1116 01:06:28).
    const rd = /^(.*?)\s+>{1,2}\s*(\S+)\s*$/.exec(noErr);
    if (rd && !/(?:&&|\|\||;|\||>|`|\$\()/.test(rd[1]) && /^\s*(?:[\w./\\-]*[\\/])?wkhippo\s+(?:reflex|trace|recall|foresee|recent|index|studied)\b/.test(rd[1])
        && (/(?:^|[\\/])\.tmp[\\/]/.test(rd[2]) || /^\/tmp\/claude-\d+\/[^\s]*\/scratchpad\//.test(rd[2])) && !/\.\.[\\/]/.test(rd[2]) && !/\.(?:ps1|psm1|py|cs|sh|cmd|bat|js|ts)$/i.test(rd[2])) return null;
  }
  // PROMOTION IS ROOT'S WIRING: a byte-exact copy of a .tmp proto onto canonical, and any .tmp scratch file that is not source.
  if (isShell(toolName) && /^\s*wkappbot(?:-core)?\s+file\s+write\s+\S+\s+--source-file\s+(?:\S*[\\/])?\.tmp[\\/]\S+\s*$/.test(cmd)) return null;
  if (['Write', 'Edit', 'MultiEdit'].includes(toolName) && /[\\/]\.tmp[\\/]/.test(filePath) && !/\.(?:ps1|psm1|py|cs|sh|cmd|bat|js|ts)$/.test(filePath)) return null;
  if (mcpExempt(toolName)) return null;
  if (require('./busy-fleet-comms').isCommsCall(toolName, cmd)) return null; // owner order 2026-12-12: talking to another intelligence or to GitHub is never typing
  // Only a tool that can write source is a typing act.
  if (!/^(?:Bash|PowerShell|shell_command|Edit|Write|MultiEdit|NotebookEdit|mcp__.+)$/.test(toolName)) return null;

  if (pastStandDown) {
    // owner 2026-11-14 (was: stand down outright, owner 2026-10-24): past 13 MB a typing call is refused unless a sector was
    // dispatched after the newest owner row. Fail-open with no transcript or no owner row.
    if (!transcript || sectorSinceOwner(transcript)) return null;
    const ever = (o.everDelegated !== undefined) ? o.everDelegated : sessionEverDelegated(transcript);
    const text = (lastDeleg !== null && lastDeleg !== undefined) ? REPEAT_MESSAGE : blockMessage(!!ever, bytes);
    return text + '\n' + PAST_13MB_LINE;
  }

  // a2 QUEUE SEAM: a queued owner message with no sector window open refuses at once, named as such.
  if (!/^\s*(?:git(?:\s+-C\s+\S+)?\s+(?:commit|push|status|diff|log|show)\b|node\s+\S+(?:\.selftest|.qa.grievance-replay)\.js\s*$)/.test(String(cmd || '')) && queueDecide({ queuedOwner: queuedOwnerCount(transcript), sectorWindowOpen: fleetActive }).busyFleet === 'block') return QUEUE_MESSAGE; // seat 1202: landing calls and a bare selftest rerun pass a queued owner line, so a verified fix is never left uncommitted
  if (fleetActive || /^\s*node\s+\S+(?:\.selftest|.qa.grievance-replay)\.js\s*$/.test(String(cmd || ''))) return null; // seat 1202: a bare selftest rerun is ROOT verification, never typing
  if (lastDeleg !== null && lastDeleg !== undefined) return REPEAT_MESSAGE;
  const ever = (o.everDelegated !== undefined) ? o.everDelegated : (transcript ? sessionEverDelegated(transcript) : false);
  return blockMessage(!!ever, bytes);
}

module.exports = {
  name: 'busy-fleet',
  event: 'pre',
  tag: 'busy-fleet-guard',
  ps1Tag: 'busy-fleet-guard',
  order: 28,
  check(ctx) {
    wkLap('busy-fleet: check');
    try {
      const input = ctx.input || {};
      if (ctx.isSubagent || input.agent_id || process.env.wkharness_AGENT_MODEL || process.env.WKHARNESS_AGENT_MODEL) return { verdict: 'allow' }; // seat 1202: an Agent.cmd sector (Agent.ps1 sets this lineage var) is the fleet itself
      const env = process.env;
      const text = verdict({
        toolName: ctx.toolName,
        command: (ctx.toolInput || {}).command || ctx.command,
        filePath: ctx.filePath || (ctx.toolInput || {}).file_path,
        repoRoot: ctx.repoRoot,
        transcriptPath: input.transcript_path,
        sessionId: input.session_id,
        isSubagent: ctx.isSubagent,
        isOpencodeSession: env.WK_OPENCODE_SESSION === '1' || env.WKHARNESS_IS_OPENCODE === '1',
        env,
      });
      return text ? { verdict: 'deny', text } : { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  verdict,
  blockMessage,
  fleetWindowTier,
  fleetWindowMessage,
  lastDelegationTs,
  delegationEvents,
  rowDispatches,
  sessionEverDelegated, knowledgeChain,
  narrowedWhitelist,
  safeRuleExempt,
  isDelegationLauncher,
  isClaudeMdTarget,
  mcpExempt,
  unquotedShellText,
  REPEAT_MESSAGE,
  sectorSinceOwner,
  PAST_13MB_LINE,
  firstReportGraceApplies,
};
