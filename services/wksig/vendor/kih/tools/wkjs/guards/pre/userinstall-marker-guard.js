'use strict';
// wkappbot skill read agent-harness-landscape-2026-howto  # Usage: module + registry row, the JS guard shape
// wkappbot skill read proto-to-live-wiring  # Impl: one module plus a registry row; the ps1 keeps its own path
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: userinstall-marker-guard.selftest.js runs the refusal live through runGuards
// tools/wkjs/guards/pre/userinstall-marker-guard.js -- the .wk-user-install marker is written by the installer only.
// Owner release-blocker 2026-11-13 (spokesman bypass audit): a bare `: > <checkout>/.wk-user-install` switched busy-fleet
// off in a git checkout. busy-fleet now also needs the harness root to have no .git (busy-fleet.js isUserInstall), and this
// guard refuses the direct write of the marker itself, from any file tool or any shell verb or redirect.
// Reads stay allowed (ls, cat, test -f, Test-Path, grep). Fail-open on every error, the contract rule for guards.
const path = require('path');
const { wkLap } = require('../../contract');

const WRITE_TOOLS = ['Write', 'Edit', 'MultiEdit', 'NotebookEdit'];
const SHELL_TOOLS = ['Bash', 'PowerShell', 'shell_command', 'run_command', 'run_shell_command'];
const MARKER_RE = /(?:^|[\\/\s'"`])\.wk-user-install(?![\w.-])/;
const WRITE_VERB_RE = /(?:^|[\s;&|(`'"])(?:tee|touch|cp|mv|ln|install|dd|printf|echo|New-Item|Set-Content|Out-File|Add-Content|Copy-Item|Move-Item)(?=[\s;&|)`'"]|$)|>>?/i;
const MESSAGE = '[userinstall-marker-guard] only the installer writes .wk-user-install; the marker is not yours to create, touch or remove.';

function markerWriteRefused(ctx) {
  wkLap('userinstall-marker-guard: markerWriteRefused');
  const tool = String((ctx || {}).toolName || '');
  if (WRITE_TOOLS.includes(tool)) {
    const fp = String((ctx || {}).filePath || '');
    return path.posix.basename(fp.replace(/\\/g, '/')) === '.wk-user-install';
  }
  if (SHELL_TOOLS.includes(tool)) {
    const cmd = String(((ctx || {}).toolInput || {}).command || '');
    return MARKER_RE.test(cmd) && WRITE_VERB_RE.test(cmd);
  }
  return false;
}

module.exports = {
  name: 'userinstall-marker-guard',
  event: 'pre',
  tag: 'userinstall-marker-guard',
  order: 14,
  check(ctx) {
    wkLap('userinstall-marker-guard: check');
    try {
      if (markerWriteRefused(ctx)) return { verdict: 'deny', text: MESSAGE };
      return { verdict: 'allow' };
    } catch (_) {
      return { verdict: 'allow' };
    }
  },
  markerWriteRefused,
};
