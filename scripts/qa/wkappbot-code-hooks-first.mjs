#!/usr/bin/env node
// wkappbot-code "hooks first" QA (owner 2026-12-14): on a slow office PC the install ran for hours, the owner stopped it,
// ran `wkcode install --no-npm` to get the harness hooks first, and it did not help. This script replays that road on a
// fresh HOME, after `npm i -g wkappbot-code` and before any other wkappbot-code run:
//   1. start `wkappbot-code install`, and stop it (the whole process tree) once it reaches the npm stage
//      (OpenCode or the AI CLIs), the way a user presses Ctrl+C on a long install;
//   2. run `wkappbot-code doctor` in the background, the next command a user types, which may start the background setup;
//   3. time `wkappbot-code install --no-npm`;
//   4. (owner 2026-12-14: the office seat's UserPromptSubmit hook always timed out) feed every UserPromptSubmit hook in
//      ~/.claude/settings.json one prompt of a LONG session (a ~32 MB transcript with create_session and patrol rows, the
//      shape that makes a guard reading the whole transcript slow) and time it.
// PASS needs all of: step 3 exits 0, it never waits for the background setup, it finishes within the budget,
// ~/.claude/settings.json then runs the harness hooks, and each prompt hook answers within --hook-budget seconds.
// Prints one PASS/FAIL line per check and the timings; exits 1 on a FAIL.
//
// Usage: node scripts/qa/wkappbot-code-hooks-first.mjs [--budget SECONDS] [--hook-budget SECONDS] [--summary FILE]
// Run bare (no wkappbot-code on PATH) it says so and exits 0, so a selftest of changed scripts stays green.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";

const IS_WIN = process.platform === "win32";
const HOME = os.homedir();
const arg = (k, d) => { const i = process.argv.indexOf(k); return i > 0 ? process.argv[i + 1] : d; };
const BUDGET_S = Number(arg("--budget", "300"));
const HOOK_BUDGET_S = Number(arg("--hook-budget", "3"));
const SUMMARY = arg("--summary", "");
const STATE = path.join(HOME, ".wkappbot-code");
const SETTINGS = path.join(HOME, ".claude", "settings.json");
const NPM_STAGE = /npm install -g opencode-ai|opencode \S+ already installed|ai.?clis?\b/i;
const WAITED = /waiting for the background setup/i;

const have = spawnSync(IS_WIN ? "where" : "which", ["wkappbot-code"], { encoding: "utf8" });
if (have.status !== 0) { console.log("SKIP: wkappbot-code is not on PATH (run after npm i -g wkappbot-code)"); process.exit(0); }

// On Windows the npm bin is a .cmd shim, so go through the shell; elsewhere start a process group we can stop whole.
const start = (args) => spawn(IS_WIN ? "wkappbot-code " + args.join(" ") : "wkappbot-code", IS_WIN ? [] : args,
  { shell: IS_WIN, detached: !IS_WIN, stdio: ["ignore", "pipe", "pipe"], windowsHide: true });
function stopTree(pid) {
  if (!pid) return;
  if (IS_WIN) spawnSync("taskkill", ["/T", "/F", "/PID", String(pid)], { stdio: "ignore" });
  else { try { process.kill(-pid, "SIGINT"); } catch {} spawnSync("sleep", ["2"]); try { process.kill(-pid, "SIGKILL"); } catch {} }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];
const check = (name, ok, detail = "") => { results.push({ name, ok }); console.log((ok ? "PASS" : "FAIL") + ": " + name + (detail ? " -- " + detail : "")); };
const timings = [];

// 1. A full install, stopped at the npm stage.
{
  const t0 = Date.now();
  const c = start(["install"]);
  let out = "", reached = false, exited = null;
  const feed = (b) => { out += b; if (!reached && NPM_STAGE.test(out)) reached = true; };
  c.stdout.on("data", feed); c.stderr.on("data", feed);
  c.on("exit", (code) => { exited = code; });
  for (let i = 0; i < 600 && !reached && exited === null; i++) await sleep(500);
  if (reached) await sleep(3000);   // let the npm child start, as a user would see it running before pressing Ctrl+C
  stopTree(c.pid);
  await sleep(2000);
  const s = ((Date.now() - t0) / 1000).toFixed(0);
  timings.push(["install, stopped at the npm stage", s]);
  console.log(reached ? "step 1: stopped the install at the npm stage after " + s + " s"
    : "step 1: the install " + (exited === null ? "never reached the npm stage in 300 s" : "ended (rc " + exited + ") before the npm stage") + "; stopped after " + s + " s");
  fs.writeFileSync(path.join(os.tmpdir(), "hooks-first-step1.log"), out);
}

// 2. The next command a user types, in the background.
const doctor = start(["doctor"]);
doctor.stdout.on("data", () => {}); doctor.stderr.on("data", () => {});
for (let i = 0; i < 20 && !fs.existsSync(path.join(STATE, "postinstall.running")); i++) await sleep(500);
const workerStarted = fs.existsSync(path.join(STATE, "postinstall.running"));
console.log("step 2: background setup " + (workerStarted ? "started (postinstall.running present)" : "not started"));

// 3. The hooks-first install.
let out3 = "", rc3 = null, timedOut = false;
{
  const t0 = Date.now();
  const c = start(["install", "--no-npm"]);
  c.stdout.on("data", (b) => { out3 += b; process.stdout.write(b); });
  c.stderr.on("data", (b) => { out3 += b; process.stderr.write(b); });
  const done = new Promise((r) => c.on("exit", (code) => r(code)));
  const limit = sleep(BUDGET_S * 1000).then(() => "timeout");
  const r = await Promise.race([done, limit]);
  if (r === "timeout") { timedOut = true; stopTree(c.pid); } else rc3 = r;
  const s = ((Date.now() - t0) / 1000).toFixed(0);
  timings.push(["install --no-npm", s]);
}

const settings = (() => { try { return fs.readFileSync(SETTINGS, "utf8"); } catch { return ""; } })();
check("install --no-npm finished within " + BUDGET_S + " s", !timedOut);
check("install --no-npm exited 0", rc3 === 0, "rc " + rc3);
check("install --no-npm did not wait for the background setup", !WAITED.test(out3),
  WAITED.test(out3) ? "it printed: " + (out3.match(/.*waiting for the background setup.*/i) || [""])[0].trim() : "");
check("~/.claude/settings.json runs the harness hooks", /wkharness/.test(settings));

// 4. Every UserPromptSubmit hook, on one prompt of a long session.
{
  let cmds = [];
  try {
    const j = JSON.parse(settings.replace(/^\uFEFF/, ""));
    for (const g of [].concat((j.hooks && j.hooks.UserPromptSubmit) || []))
      for (const h of (g && g.hooks) || []) if (h && typeof h.command === "string") cmds.push(h.command);
  } catch {}
  check("~/.claude/settings.json has a UserPromptSubmit hook", cmds.length > 0);
  if (cmds.length) {
    const tp = path.join(os.tmpdir(), "hooks-first-long-session.jsonl");
    const filler = "x".repeat(4000);
    const row = (i, name) => JSON.stringify({ type: "assistant", timestamp: new Date(Date.now() - (100000 - i) * 1000).toISOString(),
      message: { role: "assistant", content: [{ type: "text", text: filler }, { type: "tool_use", id: "t" + i, name, input: {} }] } });
    const fd = fs.openSync(tp, "w");
    for (let i = 0; i < 8000; i++) fs.writeSync(fd, row(i, i % 50 === 0 ? "mcp__claude-code-remote__create_session" : i % 7 === 0 ? "mcp__claude-code-remote__list_sessions" : "Bash") + "\n");
    fs.closeSync(fd);
    const mb = (fs.statSync(tp).size / 1048576).toFixed(0);
    const input = JSON.stringify({ session_id: "qa-long-session", transcript_path: tp, cwd: HOME, hook_event_name: "UserPromptSubmit", prompt: "check the hooks on a long session" });
    for (const cmd of cmds) {
      spawnSync("bash", ["-c", cmd], { input, encoding: "utf8", timeout: 60000 });   // warm-up: the first run of a fresh seat pays one-time setup
      const t0 = Date.now();
      const r = spawnSync("bash", ["-c", cmd], { input, encoding: "utf8", timeout: 60000 });
      const s = (Date.now() - t0) / 1000;
      timings.push(["UserPromptSubmit on a " + mb + " MB session: " + cmd.slice(-60), s.toFixed(1)]);
      check("UserPromptSubmit hook answers within " + HOOK_BUDGET_S + " s on a " + mb + " MB session", s <= HOOK_BUDGET_S && !r.error,
        s.toFixed(1) + " s, rc " + r.status + (r.error ? ", " + r.error.code : "") + ": " + cmd);
    }
    fs.rmSync(tp, { force: true });
  }
}

// Leave nothing running for the next steps of the job.
stopTree(doctor.pid);
try { const r = JSON.parse(fs.readFileSync(path.join(STATE, "postinstall.running"), "utf8")); stopTree(Number(r.pid)); } catch {}

const lines = ["### wkappbot-code hooks first (" + process.platform + ")", "", "| step | seconds |", "|---|---|",
  ...timings.map(([n, s]) => "| " + n + " | " + s + " |"), "",
  ...results.map((r) => "- " + (r.ok ? "PASS" : "FAIL") + ": " + r.name)];
if (SUMMARY) fs.appendFileSync(SUMMARY, lines.join("\n") + "\n");
const failed = results.filter((r) => !r.ok).length;
console.log("RESULT " + (results.length - failed) + "/" + results.length);
process.exit(failed ? 1 : 0);
