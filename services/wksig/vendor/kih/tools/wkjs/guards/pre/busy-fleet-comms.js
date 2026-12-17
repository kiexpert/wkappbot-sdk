'use strict';
// busy-fleet-comms (owner order 2026-12-12, seat 1212): talking to another intelligence or to GitHub is never typing.
// busy-fleet.js and stall-guard.js call isCommsCall(toolName, cmd) once; true means the call passes the window.
// The decision lives in tools/wkjs/core/harness-core.js (one pure module the Worker and the app share); this file keeps the guard-side API.
//   (a) MCP: claude-code-remote send_message, subscribe_pr_activity, unsubscribe_pr_activity, and the ReadNotifications tool.
//   (b) ONE Bash gh api call, POST or PATCH, to an issue or PR comment, review or reply path, body from -f body=, -F body=@FILE or --input FILE.
//   (c) wkappbot suggest and wkappbot speak.
// Still refused: a chained command, any other gh api path (merge, contents, refs, secrets, workflows), an approving review, a DELETE or PUT.
// wkappbot skill read harness-busy-fleet-guard   # Usage: the exemption list this module extends
let wkLap = function () {};
try { const c = require('../../contract'); if (c && typeof c.wkLap === 'function') wkLap = c.wkLap; } catch (_) {}
const core = require('../../core/harness-core');

function isGhCommentPost(cmd) {
  wkLap('busy-fleet-comms: isGhCommentPost');
  return core.isGhCommentPost(cmd);
}

function isCommsCall(toolName, cmd) {
  wkLap('busy-fleet-comms: isCommsCall');
  return core.isCommsCall(toolName, cmd);
}

module.exports = { isCommsCall, isGhCommentPost };
