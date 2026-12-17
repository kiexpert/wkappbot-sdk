'use strict';
// wkappbot skill read proto-to-live-wiring  # Impl: one module, one seam line in writetarget.js analyseSeg
// wkappbot skill read harness-guard-exemption-ladder-spec  # Usage: a run of a file is not a read of it
// wkappbot skill read verify-tool-or-guard-synthetic-live-static-howto  # Task: execwrap.selftest.js, RED before GREEN
// tools/wkjs/guards/pre/heart-v2/execwrap.js -- seat 1128: leading VAR=value assignments and exec wrappers (env, time,
// nohup, exec, command, nice, sudo) run their operand, so the operand is the command word, never a read target.
// seat 1204h: env -u NAME and env -C DIR take a SEPARATE argument, so that argument is skipped with its option
// (env -u HOME pwsh -File BIG.ps1 runs the script; a bare NAME was read as the command word and BIG.ps1 as a read target).
const { wkLap } = require('../../../contract');

function stripExecWrappers(s) {
  wkLap('execwrap: stripExecWrappers');
  let cur = String(s == null ? '' : s);
  let prev = null;
  while (prev !== cur) {
    prev = cur;
    cur = cur.replace(/^[A-Za-z_][A-Za-z0-9_]*=(?:'[^']*'|"[^"]*"|\S*)\s+/, '');
    cur = cur.replace(/^(?:env|time|nohup|exec|command)(?:\s+(?:-[uC]\s+\S+|-\S+|[A-Za-z_][A-Za-z0-9_]*=\S*))*\s+/, '');
    cur = cur.replace(/^nice(?:\s+-n\s+\S+|\s+-\S+)*\s+/, '');
    cur = cur.replace(/^sudo(?:\s+-[ugpCh]\s+\S+|\s+-\S+)*\s+/, '');
  }
  return cur;
}

module.exports = { stripExecWrappers };
