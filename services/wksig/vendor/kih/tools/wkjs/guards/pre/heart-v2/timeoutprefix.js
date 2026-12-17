'use strict';
// wkappbot skill read proto-to-live-wiring  # Impl: one module, one net-zero seam line in writetarget.js resolveShellWriteTargets
// wkappbot skill read harness-guard-exemption-ladder-spec  # Usage: a launch wrapper is not a write
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: timeoutprefix.selftest.js, positive and negative control
// tools/wkjs/guards/pre/heart-v2/timeoutprefix.js -- seat 1207d: `timeout [opts] DURATION cmd` only bounds the run time of cmd,
// so the write-target classifier judges cmd. Without this, `timeout 100 git -C REPO fetch origin main` hit the unknown-verb
// path, resolved to UNRESOLVED and was refused as an out-of-folder write. A real write behind the prefix stays refused,
// because the stripped remainder goes through the same verb dispatch (timeout 5 rm -rf /etc/x is still an rm).
const { wkLap } = require('../../../contract');

// timeout flags: -k DUR / --kill-after=DUR, -s SIG / --signal=SIG, --foreground, --preserve-status, -v (bare flags).
const TIMEOUT_PREFIX = /^timeout(?:\s+(?:-[ks]\s+\S+|--(?:kill-after|signal)=\S+|-{1,2}[A-Za-z][A-Za-z-]*))*\s+\d+(?:\.\d+)?[smhd]?\s+(?=\S)/;

function stripTimeoutPrefix(cmd) {
  wkLap('timeoutprefix: stripTimeoutPrefix');
  let cur = String(cmd == null ? '' : cmd).trim();
  let prev = null;
  while (prev !== cur) { prev = cur; cur = cur.replace(TIMEOUT_PREFIX, ''); }
  return cur;
}

module.exports = { stripTimeoutPrefix };
