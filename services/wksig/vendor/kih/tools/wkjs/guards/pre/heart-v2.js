'use strict';
// tools/wkjs/guards/pre/heart-v2.js -- the heart-v2 guard for the JavaScript harness: a port of
// tools/wkharness-heart-v2.ps1 (Invoke-WkHeartV2) with study-lock removed. The logic lives in ./heart-v2/*.js; this file
// is the registered guard: a refusal is {verdict:"deny"} with the same text the ps1 prints, anything else is "allow".
const { wkLap } = require('../../contract');
const { invokeWkHeartV2, mapHookInput } = require('./heart-v2/dispatch');
const { getWkLargeFileVerdict, state: largeFileState } = require('./heart-v2/largefile');

// The largefile sub-module runs after the dispatcher (write-target sits inside it). Fail-open: any exception allows.
function getLargeFileReason(ctx, toolName) {
  wkLap('heart-v2: getLargeFileReason');
  try {
    const input = ctx.input && typeof ctx.input === 'object' ? ctx.input : {};
    const toolInput = input.tool_input && typeof input.tool_input === 'object' ? input.tool_input : input;
    return getWkLargeFileVerdict(toolName, toolInput, process.cwd()) === 'block' ? largeFileState.reason : '';
  } catch (e) {
    return '';
  }
}

module.exports = {
  name: 'heart-v2',
  event: 'pre',
  tag: 'heart-v2',
  order: 20,
  check(ctx) {
    wkLap('heart-v2: check');
    const mapped = mapHookInput(ctx.input || {});
    const toolName = ctx.toolName || mapped.toolName;
    const cmd = ctx.command || mapped.cmd;
    const filePath = ctx.filePath || mapped.filePath;
    const v = invokeWkHeartV2(toolName, cmd, filePath);
    if (v.verdict === 'block') return { verdict: "deny", text: "[heart-v2] block by '" + v.module + "': " + v.reason };
    const lfReason = getLargeFileReason(ctx, toolName);
    if (lfReason) return { verdict: "deny", text: "[heart-v2] block by 'largefile': " + lfReason };
    return { verdict: "allow" };
  },
};
