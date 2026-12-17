// tools/wkjs/guards/pre/write-freeze.js -- the emergency write freeze, JavaScript port of
//   tools/wkharness/Test-WkEmergencyWriteFreeze.ps1 (Test-WkEmergencyWriteFreeze: the decision, same logic).
// Called from tools/wkharness.ps1 in the WRITE-TOOL GATES block (lines 1134-1141): when the module returns Block true,
// the host refuses with the module Reason text. The tool name goes through the host gemini table first
// (tools/wkharness.ps1 lines 583-594), and the file path comes from the host field chain (line 558).
// Inputs the ps1 reads from the machine become caseState fields in parity:
//   lastModel       -> -LastModel (empty when absent). Live: newest assistant row message.model in transcript_path.
//   verifiedMarker  -> text of the harness-verified.json marker (absent key = no marker file).
// Live, the marker is read from USERPROFILE (HOME when unset), as the ps1 reads $env:USERPROFILE.
// Fail direction: any throw ALLOWS (the contract). A subagent and an env switch are NOT exemptions in the module.
// A customer npm seat (.wk-user-install at the harness root, owner 2026-11-23) is exempt; the ps1 module takes -HarnessRoot for the same test. In parity the case state field userInstall stands for the marker.
const fs = require("fs");
const os = require("os");
const path = require("path");
const { wkLap } = require("../../contract");

const WRITE_TOOL_RE = /^(Write|Edit|MultiEdit|NotebookEdit|Update|write_file|replace|edit_file|create_file|edit|write|apply_patch)$/i;
const GEMINI_MAP = {
  run_shell_command: "Bash", write_file: "Write", replace: "Edit", replace_file_content: "Edit",
  edit_file: "Edit", create_file: "Write", read_file: "Read", list_directory: "Glob", grep_search: "Grep",
};
const PRO_RE = /opus|human|gpt-5|gpt5|gemini.*\bpro\b|(^|[-_])o3|(^|[-_])o4|-pro$|-pro-|sonnet(?:[-_]?[5-9]\d*)?/i;
const SRC_RE = /\.(cs|csproj|sln|csx|ps1|psm1|psd1|py|pyw|ts|tsx|js|jsx|cpp|cc|cxx|c|hh|hpp|hxx|h|go|rs|java|kt|swift|mm|m|vb|fs|fsx|fsi|rb|php|sql|sh|bash|cmd|bat)$/i;
const SCRATCH_RE = /(^|\/|\\)(\.tmp|tmp|temp)(\/|\\)/i;
const FAMILY_RE = /gemini|haiku|sonnet|codex|flash|gpt|glm|qwen|llama/;
const MARKER_REL = path.join(".claude", "wkharness", "harness-verified.json");

// PowerShell truthiness of a value that ConvertFrom-Json produced (only what the marker can hold is modelled).
function psTruthy(v) {
  wkLap("write-freeze: psTruthy");
  if (v === null || v === undefined) return false;
  if (typeof v === "boolean") return v;
  if (typeof v === "number") return v !== 0;
  if (typeof v === "string") return v.length > 0;
  if (Array.isArray(v)) return false;
  return true;
}

// [bool]((ConvertFrom-Json marker).verified); unreadable or corrupt marker = not verified (fail-closed).
function verifiedFromText(text) {
  wkLap("write-freeze: verifiedFromText");
  try {
    const parsed = JSON.parse(String(text).replace(/^﻿/, ""));
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return false;
    return psTruthy(parsed.verified);
  } catch (_) {
    return false;
  }
}

function markerPath() {
  wkLap("write-freeze: markerPath");
  return path.join(process.env.USERPROFILE || os.homedir(), MARKER_REL);
}

function liveVerified() {
  wkLap("write-freeze: liveVerified");
  try {
    return verifiedFromText(fs.readFileSync(markerPath(), "utf8"));
  } catch (_) {
    return false;
  }
}

// Newest assistant row message.model, read from the transcript tail (bounded read, sub-second).
function transcriptModel(p) {
  wkLap("write-freeze: transcriptModel");
  if (!p) return "";
  let fd = null;
  try {
    fd = fs.openSync(p, "r");
    const size = fs.fstatSync(fd).size;
    const len = Math.min(size, 262144);
    const buf = Buffer.alloc(len);
    fs.readSync(fd, buf, 0, len, size - len);
    const lines = buf.toString("utf8").split("\n");
    for (let i = lines.length - 1; i >= 0; i--) {
      const ln = lines[i].trim();
      if (!ln || ln.indexOf("\"assistant\"") < 0) continue;
      try {
        const o = JSON.parse(ln);
        const m = o && o.message && o.message.model;
        if (o.type === "assistant" && typeof m === "string" && m) return m;
      } catch (_) { /* skip a partial first line */ }
    }
  } catch (_) {
    return "";
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch (_) { /* ignore */ } }
  }
  return "";
}

function str(x) {
  wkLap("write-freeze: str");
  if (typeof x === "string") return x;
  if (typeof x === "number") return String(x);
  return "";
}

// Real model of a subagent (ps1: Get-WkSubagentRealModel, tools/wkharness-attribution.ps1:57-98, applied at wkharness.ps1:753-758).
// The first isSidechain assistant row inside the first 40 lines of the subagent transcript carries message.model.
function modelFromSubagentLines(lines) {
  wkLap("write-freeze: modelFromSubagentLines");
  const n = Math.min(lines.length, 40);
  for (let i = 0; i < n; i++) {
    const ln = String(lines[i]).trim();
    if (!ln) continue;
    try {
      const o = JSON.parse(ln);
      const m = o && o.message && o.message.model;
      if (m && o.isSidechain === true) return String(m);
    } catch (_) { /* skip a bad line */ }
  }
  return "";
}

function subagentModel(transcriptPath, agentId) {
  wkLap("write-freeze: subagentModel");
  if (!agentId || !transcriptPath) return "";
  try {
    const tp = String(transcriptPath);
    const jsonl = /[\\/]subagents[\\/]agent-[^\\/]+\.jsonl$/i.test(tp)
      ? tp
      : path.join(tp.replace(/\.jsonl$/, ""), "subagents", "agent-" + agentId + ".jsonl");
    if (!fs.existsSync(jsonl)) return "";
    return modelFromSubagentLines(fs.readFileSync(jsonl, "utf8").split(/\r?\n/).slice(0, 40));
  } catch (_) {
    return "";
  }
}

// tools/wkharness.ps1 line 544: tool_name, then name, then tool.name, then tool (a string); then the gemini map.
function hostToolName(input) {
  wkLap("write-freeze: hostToolName");
  const tool = input.tool;
  let t = str(input.tool_name) || str(input.name) || (tool && typeof tool === "object" ? str(tool.name) : "") || str(tool);
  if (t && Object.prototype.hasOwnProperty.call(GEMINI_MAP, t)) t = GEMINI_MAP[t];
  return t;
}

// tools/wkharness.ps1 line 558: the first non-empty path field, in the host order.
function hostFilePath(input) {
  wkLap("write-freeze: hostFilePath");
  const ti = input.tool_input || {};
  const a = input.args || {};
  const tool = input.tool && typeof input.tool === "object" ? input.tool : {};
  const ta = tool.args || {};
  const chain = [
    ti.file_path, (input.input || {}).file_path, input.file_path, ti.TargetFile, ti.AbsolutePath,
    a.file_path, a.path, a.absolute_path, ti.path, ta.file_path, ta.path,
  ];
  for (const c of chain) { const s = str(c); if (s) return s; }
  return "";
}

// Repo-relative form of an absolute file path under the repo root, so SCRATCH_RE judges the path INSIDE the repo
// (a checkout living under a .tmp, tmp or temp folder must not turn every write into a sandbox allow).
// Outside the repo root, or with no root or a relative path, the path is returned unchanged (today's absolute test).
function repoRelative(p, root) {
  wkLap("write-freeze: repoRelative");
  if (!p || !root || !path.isAbsolute(String(p))) return p;
  const rel = path.relative(String(root), String(p));
  if (!rel || rel === ".." || rel.startsWith(".." + path.sep) || path.isAbsolute(rel)) return p;
  return rel.split(path.sep).join("/");
}

// The module decision (Test-WkEmergencyWriteFreeze). Returns null (allow) or the Reason text (block).
function decide(toolName, filePath, notebookPath, lastModel, verified) {
  wkLap("write-freeze: decide");
  if (!WRITE_TOOL_RE.test(toolName)) return null;
  const low = String(lastModel).toLowerCase();
  const pro = low === "root" || PRO_RE.test(String(lastModel));
  if (verified || pro) return null;
  const p = filePath ? filePath : (notebookPath ? notebookPath : "");
  const base = p.replace(/\\/g, "/").toLowerCase().replace(/.*\//, "");
  const stem = base.replace(/\.[^.]*$/, "");
  const sandbox = (base !== "" && !SRC_RE.test(base)) || /(-proto|-probe)$/.test(stem) || SCRATCH_RE.test(p);
  if (sandbox) return null;
  const ext = (base.match(/\.[^.]*$/) || [""])[0];
  const fam = (low.match(FAMILY_RE) || [""])[0];
  const suggest = stem + "-" + (fam ? fam + "-" : "") + "probe" + ext;
  return "[emergency-write-freeze] Canonical SOURCE is off-limits to non-pro \x27" + lastModel + "\x27. "
    + "ONE-STEP FIX -> re-run this SAME edit but change file_path\x27s filename to \x27" + suggest + "\x27 (keep the folder): "
    + "a sandbox file you ARE allowed to write. Your work is preserved there. "
    + "RENAME+RETRY ONLY WHEN THE CONTENT IS ALREADY DECIDED -- a delegate\x27s verified proto, or a trivial value/typo fix; "
    + "if this edit needs NEW DESIGN JUDGMENT (new logic, a new regex, a reordered sequence), STOP here and write it into a "
    + "dispatch brief for a sector to type instead, per proto-to-live-wiring step 2 -- ROOT then promotes the sector\x27s verified proto. "
    + "Unsure -> STOP; ROOT will handle the canonical edit (nothing is lost). "
    + "(Pro/human edit canonical directly; one-off bypass only.) -> wkappbot skill read harness-source-edit-requires-skill-lock";
}

module.exports = {
  name: "write-freeze",
  event: "pre",
  tag: "emergency-write-freeze",
  order: 29,
  decide,
  check(ctx) {
    wkLap("write-freeze: check");
    if (ctx == null || typeof ctx !== "object") return { verdict: "allow" };
    const input = ctx.input || {};
    const ti = input.tool_input || {};
    const toolName = hostToolName(input);
    if (!WRITE_TOOL_RE.test(toolName)) return { verdict: "allow" };
    const harnessRoot = ctx.parity ? "" : (ctx.harnessRoot || path.resolve(__dirname, "..", "..", "..", ".."));
    const userSeat = ctx.parity ? !!((ctx.caseState || {}).userInstall) : (harnessRoot !== "" && fs.existsSync(path.join(harnessRoot, ".wk-user-install")));
    if (userSeat) return { verdict: "allow" };
    const filePath = repoRelative(hostFilePath(input), input.cwd);
    const notebookPath = repoRelative(str(ti.notebook_path), input.cwd);
    const st = ctx.parity ? (ctx.caseState || {}) : null;
    let lastModel = ctx.parity ? (typeof st.lastModel === "string" ? st.lastModel : "") : transcriptModel(input.transcript_path);
    // wkharness.ps1:753-758: a subagent call (agent_id present) is judged by the subagent's own model, not the root's.
    if (input.agent_id) {
      const real = ctx.parity ? (typeof st.subagentJsonl === "string" ? modelFromSubagentLines(st.subagentJsonl.split(/\r?\n/)) : "") : subagentModel(input.transcript_path, String(input.agent_id));
      if (real) lastModel = real;
    }
    const low = String(lastModel).toLowerCase();
    const pro = low === "root" || PRO_RE.test(lastModel);
    let verified = false;
    if (!pro) {
      if (ctx.parity) verified = typeof st.verifiedMarker === "string" ? verifiedFromText(st.verifiedMarker) : false;
      else verified = liveVerified();
    }
    const reason = decide(toolName, filePath, notebookPath, lastModel, verified);
    if (reason) return { verdict: "deny", text: reason };
    return { verdict: "allow" };
  },
};
