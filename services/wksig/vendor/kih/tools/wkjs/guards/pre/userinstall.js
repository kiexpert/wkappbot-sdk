'use strict';
// tools/wkjs/guards/pre/userinstall.js -- the ONE user-install test for the fleet-only PreToolUse guards.
// A customer install is marked by .wk-user-install at the harness root (the folder that holds tools/). On such an
// install the fleet-only gates (on-load, forced-study, emergency9, agent-brief, askonly) return null: a customer has no
// predecessor letter, no reflex skills to study and no sector briefs, so those refusals would only brick his session.
// The risk floor (contract.js) and the user-facing intent lock are NOT routed through here and stay on.
// Same rule ROOT B gave skill-ref and debt-at-stop (PR 39). ctx.harnessRoot overrides the root for selftests.
const fs = require('fs');
const path = require('path');
const { wkLap } = require('../../contract');

const MARKER = '.wk-user-install';

function harnessRootOf(ctx) {
  wkLap('userinstall: harnessRootOf');
  return (ctx && ctx.harnessRoot) || path.resolve(__dirname, '..', '..', '..', '..');
}

function isUserInstall(ctx) {
  wkLap('userinstall: isUserInstall');
  try {
    return fs.existsSync(path.join(harnessRootOf(ctx), MARKER));
  } catch (_) {
    return false;
  }
}

module.exports = { isUserInstall, harnessRootOf, MARKER };
