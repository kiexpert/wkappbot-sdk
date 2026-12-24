// New-behaviour rows for an unpublished wkappbot-code candidate, one OS per run (npm-candidate-qa.yml).
//   A fresh: plain `install` -> built-in shell default (on: Windows, off: macOS/Linux), hook wall times quiet and with
//     300 extra processes, uninstall leaves nothing running and the settings as before
//   B fresh: `install --no-shell` keeps the shell off, also through a later install and update
//   C the user's own `shell off` (made on OLD_VER, and on the candidate) survives an update
//   D update from the published OLD_VER with an Eye running
// Env: PKG_TGZ, PKG_CORE (optional), PKG_VER, CORE_VER, OLD_VER, QA_DIR. Writes QA_DIR/table.txt (name|rc|s|state|detail).
// The log is public and the candidate is not: only the CLI's own status lines are printed, paths removed; hook output never.
import { spawnSync, spawn } from "node:child_process";
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, openSync, closeSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const { PKG_TGZ, PKG_CORE, PKG_VER, CORE_VER, QA_DIR } = process.env;
const OLD_VER = process.env.OLD_VER || "1.1.24";
if (!PKG_TGZ || !QA_DIR) { console.log("no candidate given (PKG_TGZ, QA_DIR): nothing installed"); process.exit(0); }
const WIN = process.platform === "win32";
const KEY = "CLAUDE_CODE_GIT_BASH_PATH";
const ROOT = mkdtempSync(join(process.env.RUNNER_TEMP || tmpdir(), "cand-"));
const TABLE = join(QA_DIR, "table.txt");
mkdirSync(QA_DIR, { recursive: true }); writeFileSync(TABLE, "");
let reds = 0;
const sleep = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);

function clean(s) {
  let t = String(s).replace(/\x1b\[[0-9;]*m/g, "").replace(/\r/g, "");
  for (const p of [ROOT, ROOT.replace(/\\/g, "/"), process.cwd(), process.cwd().replace(/\\/g, "/")]) t = t.split(p).join("<work>");
  return t.replace(/(?:[A-Za-z]:|\/[a-z])[\\/]+(?:Users|a)[\\/]+[^\s"',;)]+/gi, "<path>")
    .replace(/\/(?:home|Users|private|var)\/[^\s"',;)]+/g, "<path>")
    .replace(/(wk-harness[\\/]+|(?<![A-Za-z])tools[\\/]+)[^\s"',;)]+/g, "$1<file>")
    .replace(/gh[pousr]_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9_-]{20,}/g, "<redacted>");
}
function row(name, rc, secs, state, detail = "") {
  const d = clean(detail).replace(/[|\n]+/g, " ").slice(0, 300);
  appendFileSync(TABLE, `${name}|${rc}|${secs}|${state}|${d}\n`);
  if (state === "RED") reds++;
  console.log(`ROW ${state} ${name}: rc=${rc} ${secs}s ${d}`);
}
const judge = (name, ok, detail, rc = ok ? 0 : 1, secs = 0) => row(name, rc, secs, ok ? "OK" : "RED", detail);

// run CMD with output in a file (a background child that keeps a pipe cannot hold the step open)
let seq = 0;
function exec(cmd, args, env, { timeout = 900000, shell = false } = {}) {
  const f = join(ROOT, `out-${++seq}.txt`), fd = openSync(f, "w"), t0 = Date.now();
  const r = spawnSync(cmd, args, { env, stdio: ["ignore", fd, fd], timeout, shell, windowsHide: true });
  closeSync(fd);
  let out = ""; try { out = readFileSync(f, "utf8"); } catch {}
  return { rc: r.status ?? (r.error ? r.error.code : "killed"), out, secs: ((Date.now() - t0) / 1000).toFixed(1) };
}
function show(title, r) {
  console.log(`--- ${title}: rc=${r.rc} ${r.secs}s`);
  const keep = r.out.split("\n").filter((l) => /^(\[wkappbot-code\]|shell:|PASS |WARN |FAIL |npm (ERR|error)|unknown option|eye:)/.test(l));
  for (const l of keep.slice(-40)) console.log("  " + clean(l).slice(0, 220));
}

// ---- one user: its own HOME and npm prefix ------------------------------------------------------
const SEED = JSON.stringify({ env: { MY_OWN_SETTING: "1" }, permissions: { allow: ["Bash(ls)"] },
  hooks: { PreToolUse: [{ matcher: "NotebookEdit", hooks: [{ type: "command", command: "my-own-linter" }] }] } }, null, 2) + "\n";
function user(name, extra = {}) {
  const home = join(ROOT, name, "home"), prefix = join(ROOT, name, "prefix"), proj = join(ROOT, name, "project");
  for (const d of [join(home, ".claude"), prefix, proj]) mkdirSync(d, { recursive: true });
  const settings = join(home, ".claude", "settings.json"); writeFileSync(settings, SEED);
  const env = { ...process.env };
  const pathKey = Object.keys(env).find((k) => k.toUpperCase() === "PATH") || "PATH";
  const bins = [WIN ? prefix : join(prefix, "bin"), join(home, ".local", "bin")];
  env[pathKey] = [...bins, env[pathKey]].join(WIN ? ";" : ":");
  Object.assign(env, { HOME: home, USERPROFILE: home, XDG_CONFIG_HOME: join(home, ".config"), npm_config_prefix: prefix }, extra);
  delete env[KEY]; delete env.PKG_TGZ;
  spawnSync("git", ["init", "-q", proj]);
  const u = { name, home, prefix, proj, env, settings };
  u.cliJs = join(prefix, WIN ? "node_modules" : join("lib", "node_modules"), "wkappbot-code", "bin", "wkappbot-code.js");
  u.cli = (...args) => { const r = exec(process.execPath, [u.cliJs, ...args], u.env); show(`${name}: wkappbot-code ${args.join(" ")}`, r); return r; };
  u.npm = (label, ...pkgs) => { const r = exec("npm", ["i", "-g", ...pkgs], u.env, { shell: WIN }); show(`${name}: npm i ${label}`, r); return r; };
  u.npmCandidate = () => u.npm("candidate", ...[PKG_TGZ, PKG_CORE].filter(Boolean).map((p) => (WIN ? `"${p}"` : p)));
  u.version = () => (u.cli("--version").out.match(/wkappbot-code (\S+)/) || [])[1] || "?";
  u.core = () => [join(home, ".local", "share", "wkappbot", WIN ? "wkappbot.exe" : "wkappbot"), join(home, ".local", "bin", WIN ? "wkappbot.exe" : "wkappbot")].find(existsSync) || "wkappbot";
  u.coreVersion = () => (exec(u.core(), ["--version"], u.env, { timeout: 60000 }).out.match(/wkappbot v(\d+\.\d+\.\d+)/) || [])[1] || "?";
  u.json = () => { try { return JSON.parse(readFileSync(settings, "utf8")); } catch { return {}; } };
  u.shell = () => {
    const value = ((u.json().env || {})[KEY]) || "";
    const status = (u.cli("shell", "status").out.match(/^shell: (on|off)/m) || [])[1] || "unknown";
    let runs = false;
    if (value && existsSync(value)) runs = exec(value, ["-c", "echo wk-shell-ok"], u.env, { timeout: 60000 }).out.includes("wk-shell-ok");
    return { value, status, runs, text: `status=${status}, ${KEY} ${value ? "set to " + value.split(/[\\/]/).pop() + (runs ? " (runs)" : " (does NOT run)") : "unset"}` };
  };
  u.eyeUp = () => {
    if (WIN) { try { return readdirSync("\\\\.\\pipe\\").some((p) => p.includes("WKAppBotCmdPipe")); } catch { return false; } }
    return /^eye: running/m.test(exec(u.core(), ["eye", "status"], u.env, { timeout: 30000 }).out);
  };
  u.tick = () => {
    const r = exec(u.core(), ["eye", "tick"], u.env, { timeout: 60000 });
    let up = false; for (let i = 0; i < 30 && !(up = u.eyeUp()); i++) sleep(1000);
    return { ...r, up };
  };
  return u;
}
const wantOn = (s) => s.runs && s.status === "on";
const isOff = (s) => !s.value && s.status !== "on";

// ---- processes ------------------------------------------------------------------------------------
function processes() {
  if (WIN) {
    const r = spawnSync("powershell.exe", ["-NoProfile", "-Command",
      "Get-CimInstance Win32_Process | ForEach-Object { \"$($_.ProcessId)`t$($_.ParentProcessId)`t$($_.Name)`t$($_.CommandLine -replace '[\\r\\n\\t]',' ')\" }"],
      { encoding: "utf8", maxBuffer: 1 << 26, timeout: 120000 });
    return String(r.stdout || "").split("\n").filter(Boolean).map((l) => { const [pid, ppid, name, cmd] = l.replace(/\r$/, "").split("\t"); return { pid: +pid, ppid: +ppid, name, cmd: cmd || "", self: +pid === r.pid }; });
  }
  const r = spawnSync("ps", ["-A", "-ww", "-o", "pid=,ppid=,command="], { encoding: "utf8", maxBuffer: 1 << 26 });
  return String(r.stdout || "").split("\n").filter(Boolean).map((l) => { const m = l.match(/^\s*(\d+)\s+(\d+)\s+(.*)$/); return m && { pid: +m[1], ppid: +m[2], cmd: m[3], name: m[3].split(" ")[0].split("/").pop(), self: +m[1] === r.pid }; }).filter(Boolean);
}
const OURS = /wkappbot|wk-appbot|wk-harness|wkharness|wksh|wkhippo|wisdom/i;
// processes of the product that did not exist before `before` was taken (never this script)
function started(before) {
  const old = new Set(before.map((p) => p.pid)), ws = process.cwd();
  return processes().filter((p) => !old.has(p.pid) && !p.self && p.pid !== process.pid
    && OURS.test((p.name + " " + p.cmd).split(ws).join("")));
}
const names = (ps) => Object.entries(ps.reduce((a, p) => { const k = p.name + (/harness/i.test(p.cmd) ? " (harness script)" : /\beye\b/i.test(p.cmd) ? " (eye)" : ""); a[k] = (a[k] || 0) + 1; return a; }, {})).map(([k, n]) => `${n}x ${k}`).join(", ");
function sweep(before) {   // ends only what this test started
  for (const p of started(before)) { try { process.kill(p.pid, "SIGKILL"); } catch {} }
  sleep(2000);
}

// ---- hooks, as Claude Code calls them: the wired command through the configured shell, JSON on stdin ----
function hooksFor(u, event, tool) {
  const all = ((u.json().hooks || {})[event] || []).filter((g) => !tool || !g.matcher || g.matcher === "*" || new RegExp(`^(${g.matcher})$`).test(tool));
  return all.flatMap((g) => g.hooks || []).filter((h) => h.type === "command" && h.command !== "my-own-linter");
}
function measure(u, label, shell) {
  const transcript = join(u.proj, "transcript.jsonl"); writeFileSync(transcript, '{"type":"user","message":{"role":"user","content":"list the files"}}\n');
  const env = { ...u.env, ...(u.json().env || {}), CLAUDE_PROJECT_DIR: u.proj };
  const base = { session_id: "qa-hook-timing", transcript_path: transcript, cwd: u.proj };
  const events = [
    ["prompt", "UserPromptSubmit", null, { prompt: "list the files in this folder" }, [0]],
    ["pre-tool", "PreToolUse", "Bash", { tool_name: "Bash", tool_input: { command: "ls" } }, [0]],
    ["stop", "Stop", null, { stop_hook_active: false }, [0, 2]],
  ];
  for (const [short, event, tool, extra, okRc] of events) {
    const hooks = hooksFor(u, event, tool), times = [], rcs = {};
    if (!hooks.length) { row(`hook ${short}, ${label}`, 1, 0, "RED", `no ${event} hook is wired after install`); continue; }
    for (let i = 0; i < 20; i++) {
      const t0 = process.hrtime.bigint();
      for (const h of hooks) {
        const r = spawnSync(shell, ["-c", h.command], { env, cwd: u.proj, input: JSON.stringify({ ...base, hook_event_name: event, ...extra }), timeout: 60000, windowsHide: true, maxBuffer: 1 << 24 });
        const rc = r.status ?? "timeout"; rcs[rc] = (rcs[rc] || 0) + 1;
      }
      times.push(Number(process.hrtime.bigint() - t0) / 1e6);
    }
    const s = [...times].sort((a, b) => a - b), med = Math.round((s[9] + s[10]) / 2), max = Math.round(s[19]);
    const limit = Math.min(...hooks.map((h) => h.timeout || 600)) * 1000;
    const bad = Object.keys(rcs).some((k) => !okRc.includes(Number(k))) || max >= limit;
    row(`hook ${short}, ${label}`, bad ? 1 : 0, (med / 1000).toFixed(2), bad ? "RED" : "INFO",
      `median ${med} ms, slowest ${max} ms, first ${Math.round(times[0])} ms, of 20; ${hooks.length} hook(s), rc ${JSON.stringify(rcs)}, wired timeout ${limit / 1000}s`);
  }
}

// ---- scenarios --------------------------------------------------------------------------------------
function scenario(name, fn) {
  console.log(`\n=================== scenario ${name}`);
  const before = processes();
  try { fn(before); } catch (e) { row(`scenario ${name}`, 1, 0, "RED", "the test stopped: " + String(e && e.message).split("\n")[0]); }
  sweep(before);
}
const installed = (label, r) => judge(label, r.rc === 0, (r.out.match(/unknown option.*|.*FAILED.*/) || [""])[0], r.rc, r.secs);

scenario("A fresh install", (before) => {
  const u = user("a");
  const pre = u.json();
  const n = u.npmCandidate(); installed("fresh: npm i candidate", n);
  if (n.rc !== 0) return;
  const i = u.cli("install"); installed("fresh: plain install", i);
  if (PKG_VER) judge("fresh: installed version is the candidate", u.version() === PKG_VER, `wkappbot-code ${PKG_VER}`);
  row("fresh: core version", 0, 0, "INFO", `${u.coreVersion()} (package declares ${CORE_VER || "none"})`);
  const s = u.shell();
  judge(WIN ? "new default: plain install turns the built-in shell ON" : "new default: plain install leaves the built-in shell OFF", WIN ? wantOn(s) : isOff(s), s.text);
  const d = u.cli("doctor"); judge("fresh: doctor", d.rc === 0, d.out.split("\n").filter((l) => /^FAIL /.test(l)).join("; "), d.rc, d.secs);

  const shell = WIN ? (s.value || "C:\\Program Files\\Git\\bin\\bash.exe") : "/bin/sh";
  row("hook shell", 0, 0, "INFO", shell.split(/[\\/]/).pop());
  // quiet: the install's own background work (setup worker, deferred downloads) has ended; an Eye may stay, as for a user
  for (let k = 0; k < 90 && started(before).some((p) => /postinstall|deferred-fetch|npm /i.test(p.cmd)); k++) sleep(2000);
  row("processes on the runner, quiet", 0, 0, "INFO", String(processes().length));
  measure(u, "quiet", shell);
  const extra = [];
  for (let k = 0; k < 300; k++) {
    const c = WIN ? spawn("C:\\Windows\\System32\\PING.EXE", ["-n", "1800", "127.0.0.1"], { stdio: "ignore", windowsHide: true }) : spawn("sleep", ["1800"], { stdio: "ignore" });
    c.on("error", () => {}); extra.push(c);
  }
  try {
    sleep(10000);
    const alive = extra.filter((c) => c.pid && (() => { try { process.kill(c.pid, 0); return true; } catch { return false; } })()).length;
    judge("300 extra processes running", alive === 300, `${alive} of 300; ${processes().length} on the runner`);
    measure(u, "300 extra processes", shell);
  } finally { for (const c of extra) c.kill("SIGKILL"); }
  sleep(3000);

  const t = u.tick(); judge("uninstall: an Eye is up before it", t.up, `eye tick rc=${t.rc}`, t.up ? 0 : 1);
  const un = u.cli("uninstall"); judge("uninstall: exit code", un.rc === 0, "", un.rc, un.secs);
  let left = [];
  for (let k = 0; k < 20; k++) { left = started(before); if (!left.length) break; sleep(1000); }
  judge("uninstall: nothing left running", !left.length, left.length ? names(left) : "none after uninstall", left.length ? 1 : 0);
  const norm = (v) => JSON.stringify(v, (_, x) => x && typeof x === "object" && !Array.isArray(x) ? Object.fromEntries(Object.entries(x).sort()) : x);
  const post = u.json(), same = norm(pre) === norm(post);
  const diff = [...new Set([...Object.keys(pre), ...Object.keys(post)])].filter((k) => norm(pre[k]) !== norm(post[k]));
  judge("uninstall: settings as before", same, same ? (readFileSync(u.settings, "utf8") === SEED ? "byte-identical" : "same values") : "differs in: " + diff.join(", ") + ((post.env || {})[KEY] ? "; " + KEY + " still set" : ""));
});

scenario("B --no-shell", () => {
  const u = user("b", { WKAPPBOT_CODE_NO_POSTINSTALL: "1" });
  const n = u.npmCandidate(); installed("no-shell: npm i candidate", n);
  if (n.rc !== 0) return;
  const i = u.cli("install", "--no-shell"); let s = u.shell();
  judge("new default: install --no-shell works and keeps the shell off", i.rc === 0 && isOff(s), (i.out.match(/unknown option.*/) || [""])[0] + " " + s.text, i.rc, i.secs);
  const j = u.cli("install"); s = u.shell();
  judge("no-shell: still off after a later plain install", j.rc === 0 && isOff(s), s.text, j.rc, j.secs);
  if (i.rc !== 0) row("no-shell: note", 0, 0, "INFO", "--no-shell was refused, so the row above shows a plain install only");
  const k = u.cli("update"); s = u.shell();
  judge("no-shell: still off after update", k.rc === 0 && isOff(s), s.text, k.rc, k.secs);
});

scenario("C the user's own shell off", () => {
  const u = user("c");
  const n = u.npm(OLD_VER, "wkappbot-code@" + OLD_VER); installed(`off choice: npm i ${OLD_VER}`, n);
  if (n.rc !== 0) return;
  installed(`off choice: install ${OLD_VER}`, u.cli("install"));
  const on = WIN ? u.cli("shell", "on") : null, off = u.cli("shell", "off");
  row(`off choice: shell on then off on ${OLD_VER}`, off.rc, off.secs, "INFO", on ? `on rc=${on.rc}, off rc=${off.rc}` : `off rc=${off.rc}`);
  installed("off choice: update to candidate (npm i)", u.npmCandidate());
  installed("off choice: update to candidate (install)", u.cli("install"));
  let s = u.shell(); judge(`off choice made on ${OLD_VER} survives the update`, isOff(s), s.text);
  if (WIN) u.cli("shell", "on");
  u.cli("shell", "off");
  u.npmCandidate(); const j = u.cli("install"), k = u.cli("update"); s = u.shell();
  judge("off choice made on the candidate survives reinstall and update", j.rc === 0 && k.rc === 0 && isOff(s), `install rc=${j.rc}, update rc=${k.rc}, ${s.text}`);
});

scenario("D update with an Eye running", (before) => {
  const u = user("d");
  const n = u.npm(OLD_VER, "wkappbot-code@" + OLD_VER); installed(`update: npm i ${OLD_VER}`, n);
  if (n.rc !== 0) return;
  installed(`update: install ${OLD_VER}`, u.cli("install"));
  const t0 = u.tick(); judge(`update: Eye running on ${OLD_VER}`, t0.up, `eye tick rc=${t0.rc}, core ${u.coreVersion()}`, t0.up ? 0 : 1);
  const running = started(before).filter((p) => /wkappbot/i.test(p.name)).map((p) => p.pid);
  installed("update: npm i candidate over it", u.npmCandidate());
  installed("update: install over the running Eye", u.cli("install"));
  if (PKG_VER) judge("update: installed version is the candidate", u.version() === PKG_VER, `wkappbot-code ${PKG_VER}`);
  const t = u.tick(); judge("update: Eye answers after the update", t.rc === 0 && t.up, `eye tick rc=${t.rc}, up=${t.up}`, t.rc, t.secs);
  const still = processes().filter((p) => running.includes(p.pid) && /wkappbot/i.test(p.name));
  row("update: core processes from before still running", 0, 0, "INFO", `${still.length} of ${running.length}; core now ${u.coreVersion()}`);
  row(`update: shell of a ${OLD_VER} user who never chose`, 0, 0, "INFO", u.shell().text);
  u.cli("uninstall");
});

console.log(`\n${reds} red row(s)`);
process.exit(reds ? 1 : 0);
