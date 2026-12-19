"use strict";
// PORT (node) of the NATIVE-AGENT 7MB GATE: tools/wkharness.ps1:794-799 (the inline if-block, owner 2026-10-16).
// Past 7 MB of session transcript a ROOT delegates only through Agent.cmd. Subagents are never refused.
// Switch: WK_NATIVE_AGENT_7MB_GATE=0.
//
// THE ps1 CONDITION, term by term (wkharness.ps1:795):
//   toolName matches (?i)^(Agent|Task|spawn_agent|manage_subagents)$  gives TOOL_RE (case-insensitive)
//   not script isSubagent                                               gives ctx.isSubagent (contract.js: agent_id or agent_type)
//   script _wkPerfSz ge 7MB                                             gives transcriptBytesOf (-1 when absent)
//   env WK_NATIVE_AGENT_7MB_GATE ne 0                                   gives envGateOf (null when unset)
//   IsWindows ne false, or Get-Command Agent.cmd                        gives isWindowsOf or agentCmdOf
// The text is the Block string at wkharness.ps1:798, {0:N1} = size / 1MB (.NET N1: thousands separator, one decimal).
// Parity reads every non-payload input from ctx.caseState (transcriptBytes, envGate, isWindows, agentCmd);
// live reads the transcript file length, process.env, process.platform and PATH.

const fs = require("fs");
const path = require("path");
const { wkLap } = require("../../contract");
const { isUserInstall } = require("./userinstall");

const ONE_MB = 1048576;
const LIMIT = 7 * ONE_MB; // wkharness.ps1:795 -ge 7MB
const TOOL_RE = /^(Agent|Task|spawn_agent|manage_subagents)$/i;

// wkharness.ps1:544 derivation of toolName from the payload (string fields only, same order as askonly.js).
function toolNameOf(input) {
  wkLap("native-agent-7mb: toolNameOf");
  if (typeof input.tool_name === "string" && input.tool_name) return input.tool_name;
  if (typeof input.name === "string" && input.name) return input.name;
  if (input.tool && typeof input.tool === "object" && typeof input.tool.name === "string" && input.tool.name) return input.tool.name;
  if (typeof input.tool === "string" && input.tool) return input.tool;
  return "";
}

// _wkPerfSz: byte length of input.transcript_path, -1 when absent.
function transcriptBytesOf(ctx) {
  wkLap("native-agent-7mb: transcriptBytesOf");
  if (ctx.parity) {
    const v = ctx.caseState && ctx.caseState.transcriptBytes;
    return typeof v === "number" ? v : -1;
  }
  const p = ctx.input && ctx.input.transcript_path;
  if (typeof p !== "string" || !p) return -1;
  try { return fs.statSync(p).size; } catch (_) { return -1; }
}

// wkharness.ps1:795 $env:WK_NATIVE_AGENT_7MB_GATE: null when unset.
function envGateOf(ctx) {
  wkLap("native-agent-7mb: envGateOf");
  if (ctx.parity) {
    const v = ctx.caseState ? ctx.caseState.envGate : null;
    return v === undefined || v === null ? null : String(v);
  }
  const v = process.env.WK_NATIVE_AGENT_7MB_GATE;
  return v === undefined ? null : v;
}

// wkharness.ps1:795 (Get-Variable IsWindows -ValueOnly) -ne $false: true only on Windows.
function isWindowsOf(ctx) {
  wkLap("native-agent-7mb: isWindowsOf");
  if (ctx.parity) return !!(ctx.caseState && ctx.caseState.isWindows);
  return process.platform === "win32";
}

// Get-Command Agent.cmd resolves a command on PATH (the live form of the parity stub).
function onPath(name) {
  wkLap("native-agent-7mb: onPath");
  const dirs = String(process.env.PATH || "").split(path.delimiter).filter(Boolean);
  return dirs.some((d) => {
    try { return fs.statSync(path.join(d, name)).isFile(); } catch (_) { return false; }
  });
}

function agentCmdOf(ctx) {
  wkLap("native-agent-7mb: agentCmdOf");
  if (ctx.parity) return !!(ctx.caseState && ctx.caseState.agentCmd);
  return onPath("Agent.cmd");
}

// .NET {0:N1} over bytes / 1MB: one decimal, thousands separator (1,024.0).
function fmtN1(bytes) {
  wkLap("native-agent-7mb: fmtN1");
  const s = (bytes / ONE_MB).toFixed(1);
  const dot = s.indexOf(".");
  const int = s.slice(0, dot).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  return int + s.slice(dot);
}

// wkharness.ps1:798, the Block string, verbatim except for {0:N1}. The angle brackets and the arrow are verbatim.
function refusalFor(bytes) {
  wkLap("native-agent-7mb: refusalFor");
  return "[native-agent-7mb] Session transcript is " + fmtN1(bytes) + " MB, past the 7 MB line. Every intelligence delegates through Agent.cmd from here on, so this session can be cleared at any moment (owner 2026-10-16). Run: Agent.cmd --model haiku --file <brief under .tmp> -> wkappbot skill read agent-cmd";
}

module.exports = {
  name: "native-agent-7mb",
  event: "pre",
  tag: "native-agent-7mb",
  order: 6,
  check(ctx) {
    wkLap("native-agent-7mb: check");
    if (isUserInstall(ctx)) return null;
    try {
      const input = (ctx && ctx.input) || {};
      const toolName = toolNameOf(input);
      if (!TOOL_RE.test(toolName)) return { verdict: "allow" };
      if (ctx.isSubagent) return { verdict: "allow" };
      const bytes = transcriptBytesOf(ctx);
      if (!(bytes >= LIMIT)) return { verdict: "allow" };
      const gate = envGateOf(ctx);
      if (gate === "0") return { verdict: "allow" };
      if (!(isWindowsOf(ctx) || agentCmdOf(ctx))) return { verdict: "allow" };
      return { verdict: "deny", text: refusalFor(bytes) };
    } catch (e) {
      return { verdict: "allow" };
    }
  },
};
