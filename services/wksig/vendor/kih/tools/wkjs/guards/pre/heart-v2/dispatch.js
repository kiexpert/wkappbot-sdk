'use strict';
// tools/wkjs/guards/pre/heart-v2/dispatch.js -- port of tools/wkharness-heart-v2.ps1: Invoke-WkHeartV2 (the public entry),
// Invoke-WkH2Dispatch (the priority-ordered dispatch) and every registered checker EXCEPT study-lock (ported by another
// sector). willkim was removed from heart-v2 upstream and is not registered here either.
// Registry order (priority, ascending): anti-knowledge 1, readonly-fast-path 5, knowledge 10, multiread 20,
// write-target 28, singlewrite 30. The PS sort is stable, so equal priorities keep registration order.
const { wkLap } = require('../../../contract');
const { rx, ciIn, escapeRe, isNullOrWhiteSpace } = require('./ps');
const { testWkAkCommand } = require('./antiknowledge');
const { getWkDecomposed } = require('./decompose');
const { briefScanTarget, splitCommandFromBriefText } = require('./briefscan');
const { getWkKnowledgeOpVerdict } = require('./knowledge');
const { getWkMultiReadVerdict } = require('./multiread');
const { getWkSingleWriteVerdict, state: singleWriteState } = require('./singlewrite');
const { getWkWriteTargets, UNRESOLVED } = require('./writetarget');

const READ_TOOLS = ['Read', 'Grep', 'Glob', 'NotebookRead', 'TodoWrite', 'TodoRead', 'ListMcpResources', 'ReadMcpResource', 'LS',
  'WebSearch', 'WebFetch', 'TaskGet', 'TaskList', 'TaskOutput', 'Skill'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];
const EDIT_TOOLS = ['Edit', 'Write', 'Update'];
const KO_PREFIXES = ['wkappbot skill', 'wkappbot suggest', 'wkappbot-core skill', 'wkappbot-core suggest', 'wkappbot-core.exe skill', 'wkappbot-core.exe suggest'];
const LAUNCHER_EXEMPT = rx(String.raw`^\s*&?\s*["\x27]?(?:[\w.:/\\-]*[/\\])?(?:Agent\.cmd|wkcodex|wkclaude|wkgpt|wkopus|wksonnet|wkhaiku|wkgroq|wkcerbras|wkgemini|wkagy|codex)\b`);
const MD_FILE = rx(String.raw`\.md$`);

const KNOWLEDGE_BLOCK_MESSAGE = "knowledge-op blocked: a 'wkappbot skill|suggest' or wkhippo command carrying a PIPE/redirect/chain (| > >> ; && || $() or backtick) is not allowed. This is NOT a ban on the command -- re-run the BARE command with NO pipe/filter (output filtering on a knowledge-op is what trips this).";
const SW_SUFFIX = ' Run ONE command per call -- split chained commands into separate tool calls (this is NOT a ban on the tool).';
const SW_DEFAULT_REASON = 'multi-segment command blocked: it contains | ; && or || . Run ONE command per call -- split chained commands into separate tool calls (this is NOT a ban on the tool).';

// The per-checker verdicts each module declares; a verdict outside the list is deferred, never blocked.
const DECLARED = {
  'anti-knowledge': ['block', 'deny'],
  'readonly-fast-path': ['allow', 'deny', 'block'],
  knowledge: ['allow', 'deny', 'block', 'pre-allow'],
  multiread: ['allow', 'deny'],
  'write-target': ['allow', 'block', 'deny'],
  singlewrite: ['allow', 'block'],
};

// A codex argv-array command (['bash', '-lc', '<script>']) is unwrapped to its script text, so the checkers see the real
// command and not a comma-joined argv. Shells are matched by executable basename; any other argv joins with spaces.
const SHELL_EXES = ['bash', 'sh', 'zsh', 'pwsh', 'powershell'];
function unwrapArgvCommand(argv) {
  wkLap('heart-v2: unwrapArgvCommand');
  const items = argv.map((x) => String(x));
  const exe = items.length ? items[0].split(/[\\/]/).pop().replace(/\.exe$/i, '').toLowerCase() : '';
  if (SHELL_EXES.indexOf(exe) >= 0 && items.length >= 3) {
    const flag = items[items.length - 2];
    if (flag === '-lc' || flag === '-c') return items[items.length - 1];
  }
  return items.join(' ');
}

// Any command field of the hook payload: an argv array is unwrapped, anything else is stringified as before.
function cmdText(v) {
  wkLap('heart-v2: cmdText');
  return Array.isArray(v) ? unwrapArgvCommand(v) : String(v);
}

// Map a hook payload to ToolName / Cmd / FilePath the way tools/wkharness.ps1 does (the fallbacks, in its order).
function mapHookInput(input) {
  wkLap('heart-v2: mapHookInput');
  const j = input && typeof input === 'object' ? input : {};
  const ti = j.tool_input && typeof j.tool_input === 'object' ? j.tool_input : {};
  const args = j.args && typeof j.args === 'object' ? j.args : {};
  const tool = j.tool && typeof j.tool === 'object' ? j.tool : {};
  const toolName = j.tool_name ? String(j.tool_name) : j.name ? String(j.name) : tool.name ? String(tool.name) : typeof j.tool === 'string' ? j.tool : '';
  const cmd = ti.command ? cmdText(ti.command) : j.input && j.input.command ? cmdText(j.input.command) : j.command ? cmdText(j.command) : ti.CommandLine ? cmdText(ti.CommandLine) : args.command ? cmdText(args.command) : '';
  const filePath = ti.file_path ? String(ti.file_path) : j.input && j.input.file_path ? String(j.input.file_path) : j.file_path ? String(j.file_path) :
    ti.TargetFile ? String(ti.TargetFile) : ti.AbsolutePath ? String(ti.AbsolutePath) : args.file_path ? String(args.file_path) :
    args.path ? String(args.path) : args.absolute_path ? String(args.absolute_path) : ti.path ? String(ti.path) :
    tool.args && tool.args.file_path ? String(tool.args.file_path) : tool.args && tool.args.path ? String(tool.args.path) : '';
  return { toolName, cmd, filePath };
}

// ---- the checkers: each returns the verdict string the dispatcher reads ----------------------------------------------

function checkAntiKnowledge(toolName, cmd) {
  wkLap('heart-v2: checkAntiKnowledge');
  if (testWkAkCommand(cmd)) return 'block';
  return 'deny';
}

function checkReadonlyFastPath(toolName, cmd, filePath, dec) {
  wkLap('heart-v2: checkReadonlyFastPath');
  if (ciIn(toolName, READ_TOOLS)) return 'allow';
  if (dec.ok && !dec.isWriteCapable && ciIn(toolName, SHELL_TOOLS)) {
    const trimCmd = String(cmd).replace(/^\s+/, '');
    for (const p of KO_PREFIXES) {
      if (rx('^' + escapeRe(p) + '\\b').test(trimCmd)) return 'deny';
    }
    return 'allow';
  }
  return 'deny';
}

function checkKnowledge(toolName, cmd, filePath) {
  wkLap('heart-v2: checkKnowledge');
  const c = briefScanTarget(cmd);
  if (LAUNCHER_EXEMPT.test(c)) return 'allow';
  const raw = getWkKnowledgeOpVerdict(toolName, c, filePath);
  if (raw === 'allow' && ciIn(toolName, EDIT_TOOLS) && MD_FILE.test(filePath)) return 'pre-allow';
  return raw;
}

function checkMultiRead(toolName, cmd, filePath, dec) {
  wkLap('heart-v2: checkMultiRead');
  if (!dec.ok) return 'deny';
  return getWkMultiReadVerdict(toolName, dec.segments);
}

function checkWriteTarget(toolName, cmd, filePath, dec, targets) {
  wkLap('heart-v2: checkWriteTarget');
  let t = targets;
  if (t === null || t === undefined) {
    try { t = getWkWriteTargets(toolName, cmd, filePath); } catch (e) { return 'deny'; }
  }
  if (dec.isWriteCapable && t.indexOf(UNRESOLVED) >= 0) return 'block';
  return 'deny';
}

function checkSingleWrite(toolName, cmd, filePath, dec) {
  wkLap('heart-v2: checkSingleWrite');
  const c = briefScanTarget(cmd);
  if (LAUNCHER_EXEMPT.test(c)) return 'allow';
  return getWkSingleWriteVerdict(toolName, dec.segments, dec.ok, c);
}

// The registry in priority order. Each row: name, priority, checker(toolName, cmd, filePath, dec, targets).
const REGISTRY = [
  { name: 'anti-knowledge', priority: 1, check: checkAntiKnowledge },
  { name: 'readonly-fast-path', priority: 5, check: checkReadonlyFastPath },
  { name: 'knowledge', priority: 10, check: checkKnowledge },
  { name: 'multiread', priority: 20, check: checkMultiRead },
  { name: 'write-target', priority: 28, check: checkWriteTarget },
  { name: 'singlewrite', priority: 30, check: checkSingleWrite },
];

// Invoke-WkH2Dispatch: the decompose, the write targets, then the checkers in priority order.
function dispatch(toolName, cmd, filePath) {
  wkLap('heart-v2: dispatch');
  const dec = getWkDecomposed(toolName, cmd, filePath);
  let targets = null;
  if (dec.isWriteCapable) {
    try { targets = getWkWriteTargets(toolName, cmd, filePath); } catch (e) { targets = [UNRESOLVED]; }
  }
  const ordered = REGISTRY.slice().sort((a, b) => a.priority - b.priority);
  let sawPreAllow = false;
  for (const entry of ordered) {
    let raw;
    try {
      raw = entry.check(toolName, cmd, filePath, dec, targets);
    } catch (e) {
      return { verdict: 'block', reason: "module '" + entry.name + "' threw -> fail-closed", module: entry.name };
    }
    const verdict = raw === undefined || raw === null ? '' : String(raw);
    if (verdict === '' || DECLARED[entry.name].indexOf(verdict) < 0) continue;
    if (verdict === 'allow') return { verdict: 'allow', reason: '', module: entry.name };
    if (verdict === 'pre-allow') { sawPreAllow = true; continue; }
    if (verdict === 'block') {
      let reason;
      if (entry.name === 'knowledge') reason = KNOWLEDGE_BLOCK_MESSAGE;
      else if (entry.name === 'singlewrite') reason = singleWriteState.reason ? singleWriteState.reason + SW_SUFFIX : SW_DEFAULT_REASON;
      else reason = 'module:' + entry.name;
      return { verdict: 'block', reason, module: entry.name };
    }
  }
  if (sawPreAllow) return { verdict: 'allow', reason: 'pre-allow+study-lock-passed', module: 'knowledge+study-lock' };
  return { verdict: 'allow', reason: 'no-block', module: '' };
}

// Invoke-WkHeartV2 -ToolName -Cmd -FilePath -> { verdict: 'allow' | 'block', module, reason }. Never throws: a dispatcher
// exception is a fail-closed block, exactly as the PS catch does.
function invokeWkHeartV2(toolName, cmd, filePath) {
  wkLap('heart-v2: invokeWkHeartV2');
  if (isNullOrWhiteSpace(toolName)) return { verdict: 'allow', reason: '', module: '' };
  try {
    const r = dispatch(String(toolName), cmd === undefined || cmd === null ? '' : String(cmd), filePath === undefined || filePath === null ? '' : String(filePath));
    return r;
  } catch (e) {
    return { verdict: 'block', reason: 'exception: ' + String((e && e.message) || e), module: 'dispatcher' };
  }
}

module.exports = { invokeWkHeartV2, mapHookInput, dispatch, splitCommandFromBriefText };
