'use strict';
// tools/wkjs/guards/pre/heart-v2/decompose.js -- port of wkharness-decompose.ps1 (Get-WkDecomposed, the shared
// quote-aware splitter) and of the Get-WkShellSegments shim that wkharness-knowledge-classifier.ps1 calls. The heart
// loads wkharness-decompose.ps1 BEFORE the classifier, so the shim in decompose wins: the copy in
// wkharness-common-classify.ps1 is never loaded on the heart path.
// S4 PROTO: the redirect test runs on blankQuoted(segment), so a '>' inside "..." or '...' is never a redirect.
// The logic lives in tools/wkjs/core/harness-core.js (one pure module the Worker and the app share); this file keeps the guard-side API.
const { wkLap } = require('../../../contract');
const core = require('../../../core/harness-core');

const WRITE_TOOL_NAMES = ['Edit', 'Write', 'Update', 'NotebookEdit', 'write_to_file', 'replace_file_content', 'multi_replace_file_content'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command'];

// Replaces every quoted span, quote characters included, with '_'.
function blankQuoted(segment) {
  wkLap('heart-v2: blankQuoted');
  return core.blankQuoted(segment);
}

// Split-WkCommandLine: quote-aware splitter on ; newline && || | outside quotes, backticks and $( ) groups.
// Fails closed (ok=false) on a heredoc or on any unbalanced quote, backtick, paren or dangling escape.
function splitCommandLine(command) {
  wkLap('heart-v2: splitCommandLine');
  return core.splitCommandLine(command);
}

// Get-WkDecomposed -ToolName -Cmd -FilePath -> { ok, segments, isWriteCapable, isManagementCapable, failReason }
function getWkDecomposed(toolName, cmd, filePath) {
  wkLap('heart-v2: getWkDecomposed');
  return core.getWkDecomposed(toolName, cmd, filePath);
}

// Back-compat shim (decompose.ps1 Get-WkShellSegments): @{ segments; ok } for a Bash command.
function getWkShellSegments(command) {
  wkLap('heart-v2: getWkShellSegments');
  const r = getWkDecomposed('Bash', command, '');
  return { segments: r.segments, ok: r.ok };
}

module.exports = { getWkDecomposed, getWkShellSegments, splitCommandLine, blankQuoted, WRITE_TOOL_NAMES, SHELL_TOOLS };
