// tools/wkjs/guards/pre/letter-gc-tmp.js -- JS port of Test-WkLetterGcTmpGate (tools/wkharness/Test-WkLetterGcTmpGate.ps1, 234 lines).
// The ps1 is called from tools/wkharness.ps1 lines 1143-1144 on Edit, Write, Update, MultiEdit, NotebookEdit and on
// Bash, PowerShell, shell_command, for a HANDOFF*.md target. Mode: shadow (registry row).
// Oracle: oracle/letter-gc-tmp.ps1 (dot-sources the real ps1). Corpus: corpus/letter-gc-tmp.jsonl.
//
// EVERY INPUT THE PS1 READS beyond ToolName, FilePath, Cmd and RepoRoot:
//  1. Test-WkIsWriteCapable (ps1 lines 34-49, loaded from tools/wkharness-check-singlewrite.ps1): PORTED by reuse of
//     guards/pre/heart-v2/singlewrite.js isWriteCapable, the classifier the heart-v2 port already shares.
//  2. The state file in the temp folder, wkharness-gctmp-state/last-purge-time.txt (ps1 lines 86-111): PORTED. Live, it is
//     os.tmpdir(). In parity both sides use RepoRoot/.tmp/wkjs-port/letter-gc-tmp/CASE/tmp, seeded from
//     caseState.gctmpState.lastPurgeAgoSec.
//  3. The purge (ps1 lines 122-208): see FINDING.
//  The gate reads no env switch and no subagent flag, so none is ported.
//
// FINDING (probed 2026-11-06, pwsh 7 on Linux): the launcher job returns no result on this host (no powershell.exe, and
// the job cannot see the launcher), so the ps1 takes its fail-open WARNING path. 2026-11-07: the ps1 now dot-sources the
// launcher module inside the job and FAILS OPEN with a printed WARNING whenever the launcher or powershell cannot run.
// This port mirrors that: purgeReport() returns null (no launcher result) and check() allows with the same WARNING text.
// The ps1 Code -1 / Code 2 and catch branches print the same prefix, but this port runs no launcher, so it cannot reach them.
"use strict";
const fs = require("fs");
const os = require("os");
const path = require("path");
const { wkLap } = require("../../contract");
const { isUserInstall } = require("./userinstall");
const { isWriteCapable } = require("./heart-v2/singlewrite");
const { ciIn } = require("./heart-v2/ps");

const WRITE_TOOLS = ["Edit", "Write", "Update", "MultiEdit", "NotebookEdit"];   // ps1 line 26
const SHELL_TOOLS = ["Bash", "PowerShell", "shell_command"];                     // ps1 lines 30, 72
const RE_HANDOFF_FILE = /^HANDOFF(-\d{4}-\d{2}-\d{2})?\.md$/i;                  // ps1 line 21 (-match ignores case)
const RE_HANDOFF_CMD = /(?:^|[\x22\s\/\\])(?:HANDOFF(?:-\d{4}-\d{2}-\d{2})?\.md)(?:[\x22\s\/\\]|$)/i; // ps1 line 74
const RE_EXEMPT_HEAD = /^\s*(?:git\b|cp\b|mv\b|copy\b|move\b|r\x6d\b|del\b|Remove\x2dItem\b)/i;     // ps1 line 60
const RE_PURGE_REPORT = /^\[gc-tmp\] (Tombstoned|Recycled|Restored)/mi;         // ps1 line 223
const SKIP_SECONDS = 60;                                                        // ps1 line 88
const BLOCK_TAIL = "The harness has already performed this cleanup. The same edit will proceed on the next attempt."; // ps1 line 230
// ps1 lines 155-158 (null job result) and the fail-open texts: allowed, with this WARNING printed.
const LAUNCHER_WARN = "[gc-tmp] WARNING launcher could not run, gate skipped: the background job returned no result (powershell or the launcher module did not start)";
function basenameOf(p) {
  wkLap("letter-gc-tmp: basenameOf");
  const parts = String(p).split(/[\\/]/);
  return parts[parts.length - 1];
}

// ps1 lines 19-24
function handoffFile(filePath) {
  wkLap("letter-gc-tmp: handoffFile");
  return !!filePath && RE_HANDOFF_FILE.test(basenameOf(filePath));
}

// ps1 lines 31-65 for a shell tool: write-capable, a command present, and not an exempt git, cp, mv, copy, move, del or r-m head.
function shellIsWriteCall(toolName, cmd) {
  wkLap("letter-gc-tmp: shellIsWriteCall");
  if (!cmd) return false;
  if (!isWriteCapable(toolName, cmd)) return false;
  return !RE_EXEMPT_HEAD.test(cmd);
}

// ps1 lines 68-84: true only for a write call that names the HANDOFF letter. Every other path allows.
function targetsLetter(input) {
  wkLap("letter-gc-tmp: targetsLetter");
  const { toolName, filePath, cmd } = input;
  if (ciIn(toolName, SHELL_TOOLS)) return shellIsWriteCall(toolName, cmd) && RE_HANDOFF_CMD.test(cmd);
  if (!ciIn(toolName, WRITE_TOOLS)) return false;
  return handoffFile(filePath);
}

// Live: the same folder GetTempPath names. Parity: the per-case folder the oracle also uses.
function stateDirOf(ctx) {
  wkLap("letter-gc-tmp: stateDirOf");
  if (ctx.parity) {
    const id = String(ctx.caseId || "case").replace(/[^\w.-]/g, "_");
    return path.join(ctx.repoRoot, ".tmp", "wkjs-port", "letter-gc-tmp", id, "tmp", "wkharness-gctmp-state");
  }
  return path.join(os.tmpdir(), "wkharness-gctmp-state");
}

// Parity only: seed the state exactly as the oracle does, or start clean, so no case reads another case state.
function seedParityState(ctx, stateDir) {
  wkLap("letter-gc-tmp: seedParityState");
  if (!ctx.parity) return;
  fs.rmSync(stateDir, { recursive: true, force: true });
  const g = ctx.caseState && ctx.caseState.gctmpState;
  if (g && typeof g.lastPurgeAgoSec === "number") {
    fs.mkdirSync(stateDir, { recursive: true });
    const when = new Date(Date.now() - g.lastPurgeAgoSec * 1000);
    fs.writeFileSync(path.join(stateDir, "last-purge-time.txt"), when.toISOString(), "utf8");
  }
}

// ps1 lines 91-111: a purge under SKIP_SECONDS ago skips this one. The skip changes only the text, never the verdict.
function ranRecently(stateDir, now) {
  wkLap("letter-gc-tmp: ranRecently");
  try {
    const raw = fs.readFileSync(path.join(stateDir, "last-purge-time.txt"), "utf8").trim();
    const last = Date.parse(raw);
    if (!raw || Number.isNaN(last)) return false;
    return (now.getTime() - last) / 1000 < SKIP_SECONDS;
  } catch (_) {
    return false;
  }
}

// ps1 lines 113-120: record the run before purging. A failure is swallowed, as the ps1 swallows it.
function recordRun(stateDir, now) {
  wkLap("letter-gc-tmp: recordRun");
  try {
    fs.mkdirSync(stateDir, { recursive: true });
    fs.writeFileSync(path.join(stateDir, "last-purge-time.txt"), now.toISOString(), "utf8");
  } catch (_) {
    // swallowed, as ps1 lines 119-120 swallow it
  }
}

// ps1 lines 140-208. No launcher runs in this port, so the job returns no result: null. ps1 lines 155-158 turn a null
// result into the fail-open WARNING. An empty string would mean a clean .tmp, which is a different outcome.
function purgeReport() {
  wkLap("letter-gc-tmp: purgeReport");
  return null;
}

module.exports = {
  name: "letter-gc-tmp",
  event: "pre",
  tag: "gc-tmp",
  order: 30,
  check(ctx) {
    wkLap("letter-gc-tmp: check");
    if (isUserInstall(ctx)) return null;
    const input = { toolName: ctx.toolName || "", filePath: ctx.filePath || "", cmd: ctx.command || "" };
    if (!targetsLetter(input)) return { verdict: "allow" };
    const stateDir = stateDirOf(ctx);
    seedParityState(ctx, stateDir);
    const now = new Date();
    if (ranRecently(stateDir, now)) return { verdict: "allow" };
    recordRun(stateDir, now);
    const report = purgeReport();
    if (report === null) return { verdict: "allow", text: LAUNCHER_WARN };
    if (!report || !RE_PURGE_REPORT.test(report)) return { verdict: "allow" };
    // ps1 lines 227-231: the report, a blank line, then the tail. The ps1 file has LF endings.
    return { verdict: "deny", text: report + "\n\n" + BLOCK_TAIL };
  },
};
