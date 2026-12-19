"use strict";
// tools/wkjs/guards/pre/createsession-model.parity.js - self-contained parity proof of the createsession-model row.
// The row has no ps1 twin, so this script is its own differential: each case states the verdict the spec requires and
// the guard's real pipeline (contract.runGuards, riskFloor off) must produce it.
//   node tools/wkjs/guards/pre/createsession-model.parity.js  -> PASS/FAIL per case, then RESULT createsession-model N/N
// parity.js runs this file for the registry row (row.parity) and reads the RESULT line; exit 0 only when every case passes.
const C = require("../../contract");
const guard = require("./createsession-model");

const SPEC_MODEL = "claude-sonnet-5-5";
const CREATE = "mcp__claude-code-remote__create_session";
const LONG_PROMPT = "x".repeat(5200);

// verdict: "rewrite" = updatedInput carries model expectModel and every other tool_input field unchanged; "allow" = no rewrite, no denial.
const CASES = [
  { id: "cs-no-model", tool_name: CREATE, tool_input: { prompt: "build the report", title: "report", environment_id: "env_1" }, verdict: "rewrite", expectModel: SPEC_MODEL },
  { id: "cs-opus-kept", tool_name: CREATE, tool_input: { prompt: "p", model: "claude-opus-5-5" }, verdict: "allow" },
  { id: "cs-empty-model", tool_name: CREATE, tool_input: { prompt: "p", model: "" }, verdict: "rewrite", expectModel: SPEC_MODEL },
  { id: "cs-other-tool-allow", tool_name: "mcp__claude-code-remote__send_message", tool_input: { session_id: "s", message: "hi" }, verdict: "allow" },
  { id: "cs-long-prompt-no-model", tool_name: CREATE, tool_input: { prompt: LONG_PROMPT, title: "long" }, verdict: "rewrite", expectModel: SPEC_MODEL },
  { id: "cs-haiku-kept", tool_name: CREATE, tool_input: { prompt: "p", model: "claude-haiku-5-5" }, verdict: "allow" },
  { id: "cs-null-model", tool_name: CREATE, tool_input: { prompt: "p", model: null }, verdict: "rewrite", expectModel: SPEC_MODEL },
  { id: "cs-tool-name-case-insensitive", tool_name: CREATE.toUpperCase(), tool_input: { prompt: "p" }, verdict: "rewrite", expectModel: SPEC_MODEL },
];

let pass = 0;
let total = 0;
function ok(name, cond, detail) {
  C.wkLap("createsession-model-parity: ok");
  total++;
  if (cond) pass++;
  process.stdout.write((cond ? "PASS " : "FAIL ") + name + (cond ? "" : " -- " + String(detail || "").slice(0, 300)) + "\n");
}

function payloadFor(cs) {
  C.wkLap("createsession-model-parity: payloadFor");
  return { session_id: "cs-parity-" + cs.id, cwd: process.cwd(), hook_event_name: "PreToolUse", tool_name: cs.tool_name, tool_input: cs.tool_input };
}

// Maps the pipeline result onto the outcomes the spec names.
function outcomeOf(r) {
  C.wkLap("createsession-model-parity: outcomeOf");
  if (r.rc === 2) return { verdict: "deny" };
  if (r.rewritten) {
    let updated = null;
    try { updated = JSON.parse(r.stdout).hookSpecificOutput.updatedInput; } catch (e) { updated = null; }
    return { verdict: "rewrite", updatedInput: updated };
  }
  return { verdict: "allow" };
}

function sameFields(a, b) {
  C.wkLap("createsession-model-parity: sameFields");
  const ka = Object.keys(a || {}).sort();
  const kb = Object.keys(b || {}).sort();
  return ka.length === kb.length && ka.every((k, i) => k === kb[i] && JSON.stringify(a[k]) === JSON.stringify(b[k]));
}

async function runCase(cs) {
  C.wkLap("createsession-model-parity: runCase");
  const r = await C.runGuards("pre", payloadFor(cs), [guard], { authoritative: true, riskFloor: false, repoRoot: process.cwd() });
  const got = outcomeOf(r);
  if (cs.verdict === "allow") {
    ok(cs.id + ": allow, untouched", got.verdict === "allow", JSON.stringify(got) + " stderr=" + r.stderr);
    return;
  }
  const modelOk = !!got.updatedInput && got.updatedInput.model === cs.expectModel;
  const fieldsOk = !!got.updatedInput && sameFields({ ...got.updatedInput, model: undefined }, { ...cs.tool_input, model: undefined });
  ok(cs.id + ": rewrite to " + cs.expectModel + ", every other field kept", got.verdict === "rewrite" && modelOk && fieldsOk,
    "verdict=" + got.verdict + " model=" + (got.updatedInput && got.updatedInput.model) + " fieldsKept=" + fieldsOk);
}

async function main() {
  C.wkLap("createsession-model-parity: main");
  for (const cs of CASES) await runCase(cs);
  process.stdout.write("RESULT createsession-model " + pass + "/" + total + "\n");
  return pass === total && total > 0 ? 0 : 1;
}

main().then((rc) => { process.exitCode = rc; }, (e) => { process.stdout.write("FAIL createsession-model parity crashed: " + ((e && e.stack) || e) + "\n"); process.exitCode = 1; });
