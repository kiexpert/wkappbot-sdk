'use strict';
// PROTO port (node) of the ASK-ONLY guard: tools/wkharness-guards-askonly/Test-WkAskOnlyToolBlock.ps1 (32 lines),
// called from tools/wkharness.ps1:595-596 (the seam: Test-Path, dot-source, one call, then Block on a non-empty message).
// Module shape follows tools/wkjs/guards/pre/agent-brief.js. Place at tools/wkjs/guards/pre/askonly.js when promoted.
//
// NOT PORTED / STATE (every input beyond the hook payload, with ps1 file:line):
//  - STATE env CLAUDE_CODE_SESSION_ATTENDED: read at call time as the default param of
//    Test-WkAskOnlyToolBlock.ps1:17 ($env:CLAUDE_CODE_SESSION_ATTENDED). PORTED as process.env read inside check().
//    It is an env var, not a file, so there is no .tmp state to port. Only the value '1' exempts (ps1:20, -eq '1').
//  - Test-WkAskOnlyToolBlock.ps1:18 Write-WkProfileMark (defined tools/wkharness-common-entertrace/Write-WkEnter.ps1:40-51):
//    NOT PORTED. It is a profiler side effect guarded by Get-Command and cannot change the verdict. wkLap is the node mark.
//  - Test-WkAskOnlyToolBlock.ps1:19 try/catch returning '' (allow): PORTED as try/catch returning allow.
//  - tools/wkharness.ps1:544 tool name derivation (tool_name, else name, else tool.name, else tool): PORTED from ctx.input
//    with the same fallback order. Only string values are accepted; the ps1 [string] cast of a non-string object is not reproduced.
//  - tools/wkharness.ps1:583-594 gemini tool-name remap: NOT PORTED. No remapped name (run_shell_command, write_file,
//    replace, replace_file_content, edit_file, create_file, read_file, list_directory, grep_search) starts with
//    mcp__claude-code-remote__, so the remap cannot change this verdict.
//  - tools/wkharness.ps1:595-596 call-site Block and exit, and the _canonicalDir Test-Path/dot-source seam: NOT PORTED (hub, contract.js).
//  - No file, ledger, transcript or .tmp read exists in Test-WkAskOnlyToolBlock.ps1 (whole file read, 32 lines).
//
// CASE SENSITIVITY (PowerShell defaults to case-insensitive): the prefix regex carries the i flag (ps1:21 -notmatch),
// the short-name list membership is compared lowercased (ps1:23 -notcontains), and the road switch is matched on the
// lowercased short name (ps1:24 switch). Difference: .NET '$' also matches before a final newline; JS '$' does not.
// Tool names with a trailing newline do not occur in practice.

const { wkLap } = require('../../contract');
const { isUserInstall } = require('./userinstall');

// ps1:9-14, $script:WkAskOnlyRemoteTools (copied verbatim, all lowercase).
const REMOTE_TOOLS = [
  'add_repo', 'send_message', 'create_session', 'archive_session', 'unarchive_session',
  'interrupt_session', 'set_session_title', 'set_session_tags', 'create_trigger', 'update_trigger',
  'delete_trigger', 'fire_trigger', 'send_later', 'watch_url', 'unwatch_url', 'confirm_repository_trust',
  'subscribe_pr_activity', 'unsubscribe_pr_activity',
];

// ps1:21 (-notmatch '^mcp__claude-code-remote__(.+)$', PowerShell case-insensitive, so the i flag).
const RE_REMOTE = /^mcp__claude-code-remote__(.+)$/i;

// ps1:25-27 switch road texts, copied verbatim.
const ROAD_SEND_MESSAGE = 'Report in your FINAL reply text instead; the spokesman reads it with get_session / list_events. For a long report, write it with `wkappbot file write <repo>/.tmp/root-report.md --source-file <draft>` and name the path in the final text.';
const ROAD_ADD_REPO = 'Do not attach repos from a commanded root. Ask for the file in your final text; the spokesman sends it inline. Read local files with `wkappbot file read <path>`.';
const ROAD_DEFAULT = 'Leave this to the spokesman: name what you need in your final reply text.';

// Lowercased short name -> road. Keys are only read after the membership test above, so no prototype lookup is possible.
const ROADS = { send_message: ROAD_SEND_MESSAGE, add_repo: ROAD_ADD_REPO };

// wkharness.ps1:544 derivation of $toolName from the payload (string fields only).
function toolNameOf(input) {
  wkLap('askonly: toolNameOf');
  if (typeof input.tool_name === 'string' && input.tool_name) return input.tool_name;
  if (typeof input.name === 'string' && input.name) return input.name;
  if (input.tool && typeof input.tool === 'object' && typeof input.tool.name === 'string' && input.tool.name) return input.tool.name;
  if (typeof input.tool === 'string' && input.tool) return input.tool;
  return '';
}

// Test-WkAskOnlyToolBlock.ps1:29: the refusal text, with the road chosen by the lowercased short name.
function refusalFor(toolName, short) {
  wkLap('askonly: refusalFor');
  const road = ROADS[short] || ROAD_DEFAULT;
  return '[askonly-guard] BLOCKED: ' + toolName + ' raises an approval prompt that no one can answer in this unattended session, and it would halt you. ' + road + ' -> wkappbot skill read wkroot';
}

module.exports = {
  name: 'askonly',
  event: 'pre',
  tag: 'askonly-guard',
  order: 4,
  check(ctx) {
    wkLap('askonly: check');
    if (isUserInstall(ctx)) return null;
    try {
      const input = (ctx && ctx.input) || {};
      const toolName = toolNameOf(input);
      // ps1:17-20. The owner's attended session (CLAUDE_CODE_SESSION_ATTENDED=1) is exempt.
      // A parity case carries the env as state.attended (the oracle exports it); live reads the real env.
      const attended = ctx.parity ? String((ctx.caseState && ctx.caseState.attended) || '') : process.env.CLAUDE_CODE_SESSION_ATTENDED;
      if (!toolName || attended === '1') return { verdict: "allow" };
      const m = RE_REMOTE.exec(toolName);
      if (!m) return { verdict: "allow" };
      const short = m[1].toLowerCase();
      if (!REMOTE_TOOLS.includes(short)) return { verdict: "allow" };
      return { verdict: "deny", text: refusalFor(toolName, short) };
    } catch (e) {
      return { verdict: "allow" };
    }
  },
};
