'use strict';
// tools/wkjs/guards/pre/heart-v2/singlewrite.js -- port of wkharness-check-singlewrite.ps1 (Get-WkSingleWriteVerdict).
// A write-capable command must be ONE command, except a chain whose every segment is safe-chainable: a read-only
// segment, or a redirect-free git add/commit/push/status/diff/log/show/fetch/stash/branch/tag.
// The decision logic lives in tools/wkjs/core/harness-core.js (one pure module the Worker and the app share); this file keeps the guard-side API.
const { wkLap } = require('../../../contract');
const core = require('../../../core/harness-core');

// The live reason, kept beside the bare 'block'/'allow' verdict exactly as $script:_WkSwReason is in the PS module.
const state = { reason: null };

// Test-WkIsWriteCapable -ToolName -Cmd
function isWriteCapable(toolName, cmd) {
  wkLap('heart-v2: isWriteCapable');
  return core.isWriteCapable(toolName, cmd);
}

// Test-WkIsSafeChainableSegment: a redirect that creates nothing (to /dev/null or NUL) is not a write.
function isSafeChainableSegment(segment) {
  wkLap('heart-v2: isSafeChainableSegment');
  return core.isSafeChainableSegment(segment);
}

// Get-WkSingleWriteVerdict -> 'allow' | 'block'
function getWkSingleWriteVerdict(toolName, segments, decomposeOk, cmd) {
  wkLap('heart-v2: getWkSingleWriteVerdict');
  const r = core.singleWriteVerdict(toolName, segments, decomposeOk, cmd);
  state.reason = r.reason;
  return r.verdict;
}

module.exports = { getWkSingleWriteVerdict, isWriteCapable, isSafeChainableSegment, state };
