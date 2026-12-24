// New-behaviour rows for an unpublished wkappbot-code candidate, one OS per run (npm-candidate-qa.yml).
//   A fresh: plain `install` -> built-in shell default (on: Windows, off: macOS/Linux), hook wall times quiet and with
//     300 extra processes, uninstall leaves nothing running and the settings as before
//   B fresh: `install --no-shell` keeps the shell off, also through a later install and update
//   C the user's own `shell off` (made on OLD_VER, and on the candidate) survives an update
//   D update from the published OLD_VER with an Eye running
// Env: PKG_TGZ, PKG_CORE (optional), PKG_VER, CORE_VER, OLD_VER, QA_DIR. Writes QA_DIR/table.txt (name|rc|s|state|detail).
// The log is public and the candidate is not: only the CLI's own status lines are printed, paths removed; hook output never.
import { spawnSync, spawn } from "node:child_process";
import { appendFileSync, chmodSync, copyFileSync, existsSync, lstatSync, mkdirSync, mkdtempSync, openSync, closeSync, readFileSync, readdirSync, readlinkSync, statSync, writeFileSync } from "node:fs";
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
    const status = (u.cli("shell", "status").out.match(/shell: (on|off) --/) || [])[1] || "unknown";
    let runs = false;
    if (value && existsSync(value)) runs = exec(value, ["-c", "echo wk-shell-ok"], u.env, { timeout: 60000 }).out.includes("wk-shell-ok");
    return { value, status, runs, text: `status=${status}, ${KEY} ${value ? "set to " + value.split(/[\\/]/).pop() + (runs ? " (runs)" : " (does NOT run)") : "unset"}` };
  };
  u.eyeUp = () => {
    if (WIN) return spawnSync("powershell.exe", ["-NoProfile", "-Command", "if ([IO.Directory]::GetFiles('\\\\.\\pipe\\') -match 'WKAppBotCmdPipe') { exit 0 } else { exit 1 }"], { timeout: 60000 }).status === 0;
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
      "Get-CimInstance Win32_Process | ForEach-Object { \"$($_.ProcessId)`t$($_.ParentProcessId)`t$($_.Name)`t$($_.ExecutablePath)`t$($_.CommandLine -replace '[\\r\\n\\t]',' ')\" }"],
      { encoding: "utf8", maxBuffer: 1 << 26, timeout: 120000 });
    return String(r.stdout || "").split("\n").filter(Boolean).map((l) => { const [pid, ppid, name, exe, cmd] = l.replace(/\r$/, "").split("\t"); return { pid: +pid, ppid: +ppid, name, exe: exe || "", cmd: cmd || "", self: +pid === r.pid }; });
  }
  const ps = (cols) => spawnSync("ps", ["-A", "-ww", "-o", cols], { encoding: "utf8", maxBuffer: 1 << 26 });
  const r = ps("pid=,ppid=,command=");
  // macOS has no /proc: comm= is the executable's path there
  const comm = new Map(process.platform === "darwin" ? String(ps("pid=,comm=").stdout || "").split("\n").map((l) => { const m = l.match(/^\s*(\d+)\s+(.*)$/); return m ? [+m[1], m[2]] : [0, ""]; }) : []);
  return String(r.stdout || "").split("\n").filter(Boolean).map((l) => {
    const m = l.match(/^\s*(\d+)\s+(\d+)\s+(.*)$/); if (!m) return null;
    let exe = comm.get(+m[1]) || ""; if (process.platform === "linux") { try { exe = readlinkSync(`/proc/${m[1]}/exe`); } catch {} }
    return { pid: +m[1], ppid: +m[2], cmd: m[3], exe, name: (exe || m[3].split(" ")[0]).split("/").pop(), self: +m[1] === r.pid };
  }).filter(Boolean);
}
// "from this install's folder": the executable or a command-line argument is inside it (Git Bash spells D:\x as /d/x)
const slash = (x) => String(x).replace(/\\/g, "/").toLowerCase();
function fromFolder(list, dir) {
  const d = slash(dir), msys = d.replace(/^([a-z]):/, "/$1");
  return list.filter((p) => !p.self && p.pid !== process.pid && [p.exe, p.cmd].some((v) => slash(v).includes(d + "/") || slash(v).includes(msys + "/")));
}
const OURS = /wkappbot|wk-appbot|wk-harness|wkharness|wksh|wkhippo|wisdom/i;
// processes of the product that did not exist before `before` was taken (never this script)
function started(before) {
  const old = new Set(before.map((p) => p.pid)), ws = process.cwd();
  return processes().filter((p) => !old.has(p.pid) && !p.self && p.pid !== process.pid
    && OURS.test((p.name + " " + p.cmd).split(ws).join("")));
}
const names = (ps) => Object.entries(ps.reduce((a, p) => { const k = p.name + ((p.cmd.match(/(postinstall|wkappbot-code|deferred-fetch)\.js/) || [])[0] ? " (" + p.cmd.match(/(postinstall|wkappbot-code|deferred-fetch)\.js/)[0] + ")" : /harness/i.test(p.cmd) ? " (harness script)" : /\beye\b/i.test(p.cmd) ? " (eye)" : ""); a[k] = (a[k] || 0) + 1; return a; }, {})).map(([k, n]) => `${n}x ${k}`).join(", ");
function sweep(before) {   // ends only what this test started
  for (const p of started(before)) { try { process.kill(p.pid, "SIGKILL"); } catch {} }
  sleep(2000);
}

// ---- hooks, as Claude Code calls them: exec form (command + args) directly, else through the shell; JSON on stdin ----
function hooksFor(u, event, tool) {
  const all = ((u.json().hooks || {})[event] || []).filter((g) => !tool || !g.matcher || g.matcher === "*" || new RegExp(`^(${g.matcher})$`).test(tool));
  return all.flatMap((g) => g.hooks || []).filter((h) => h.type === "command" && h.command !== "my-own-linter");
}
// the first [tag] or JSON key of what a hook answered: proof of what kind of answer it was, without its text
const tag = (o) => (o.match(/^\s*(\[[A-Za-z][A-Za-z -]{2,40}\])/m) || o.match(/^\{"([A-Za-z]+)"/) || [, o.trim() ? "other text" : "no output"])[1];
function measure(u, label, shell) {
  const transcript = join(u.proj, "transcript.jsonl");
  writeFileSync(transcript, [{ type: "user", message: { role: "user", content: "list the files" } }, { type: "assistant", message: { role: "assistant", content: [{ type: "text", text: "The folder is empty." }] } }].map((x) => JSON.stringify(x) + "\n").join(""));
  const env = { ...u.env, ...(u.json().env || {}), CLAUDE_PROJECT_DIR: u.proj };
  const base = { session_id: "qa-hook-timing", transcript_path: transcript, cwd: u.proj };
  // every hook of the event, as wired: exec form (command + args) directly, else through the shell
  const call = (hooks, event, extra) => {
    const t0 = process.hrtime.bigint(), res = hooks.map((h) => {
      const [cmd, args] = Array.isArray(h.args) ? [h.command, h.args] : [shell, ["-c", h.command]];
      const r = spawnSync(cmd, args, { env, cwd: u.proj, input: JSON.stringify({ ...base, hook_event_name: event, ...extra }), encoding: "utf8", timeout: 60000, windowsHide: true, maxBuffer: 1 << 24 });
      return { rc: r.status ?? (r.error ? r.error.code : "killed"), out: String(r.stdout || "") + String(r.stderr || "") };
    });
    return { ms: Number(process.hrtime.bigint() - t0) / 1e6, rc: res.map((x) => x.rc).join("+"), out: res.map((x) => x.out).join("\n") };
  };
  const bash = (command) => ({ tool_name: "Bash", tool_input: { command } });
  const pre = hooksFor(u, "PreToolUse", "Bash");
  // a new session is refused until it has read what the hook names; pay that once, so the timed `ls` is an ALLOWED call
  if (pre.length) {
    let r = call(pre, "PreToolUse", bash("ls"));
    for (let k = 0; k < 5 && r.rc !== "0"; k++) {
      const ids = [...new Set([...r.out.matchAll(/wkappbot skill read ([A-Za-z0-9][A-Za-z0-9._-]+)/g)].map((m) => m[1]))];
      call(pre, "PreToolUse", bash("wkappbot skill search list project files"));
      // the hook looks for the reads in the session transcript, as Claude Code writes it
      for (const id of ids.length ? ids : ["on-load"]) {
        call(pre, "PreToolUse", bash("wkappbot skill read " + id));
        appendFileSync(transcript, JSON.stringify({ type: "assistant", message: { role: "assistant", content: [{ type: "tool_use", id: "r" + k + id, name: "Bash", input: { command: "wkappbot skill read " + id } }] } }) + "\n"
          + JSON.stringify({ type: "user", message: { role: "user", content: [{ type: "tool_result", tool_use_id: "r" + k + id, content: "read" }] } }) + "\n");
      }
      r = call(pre, "PreToolUse", bash("ls"));
    }
  }
  const events = [
    // [row, event, tool, stdin, rc wanted]
    ["prompt", "UserPromptSubmit", null, { prompt: "list the files in this folder" }, "0"],
    ["pre-tool (allowed ls)", "PreToolUse", "Bash", bash("ls"), "0"],
    ["stop (turn may end)", "Stop", null, { stop_hook_active: false }, "0"],
  ];
  // a session's first turn end may be sent back once by design; make that call here, so the timed ones let the turn end
  const stop = hooksFor(u, "Stop", null);
  if (stop.length) { const r = call(stop, "Stop", { stop_hook_active: false }); row(`hook stop, first call of the session, ${label}`, 0, (r.ms / 1000).toFixed(2), "INFO", `rc=${r.rc}, answered: ${tag(r.out)}, ${Math.round(r.ms)} ms`); }
  for (const [short, event, tool, extra, wantRc] of events) {
    const hooks = hooksFor(u, event, tool), times = [], rcs = {}, tags = new Set();
    // no hook for an event = no call and no wait; a user install may wire none for the prompt
    if (!hooks.length) { row(`hook ${short}, ${label}`, 0, 0, event === "UserPromptSubmit" ? "INFO" : "RED", `no ${event} hook is wired after install: nothing to time`); continue; }
    for (let i = 0; i < 20; i++) {
      const r = call(hooks, event, extra);
      times.push(r.ms); rcs[r.rc] = (rcs[r.rc] || 0) + 1; tags.add(tag(r.out));
    }
    const s = [...times].sort((a, b) => a - b), med = Math.round((s[9] + s[10]) / 2), max = Math.round(s[19]);
    const limit = Math.min(...hooks.map((h) => h.timeout || 600)) * 1000;
    const bad = rcs[wantRc] !== 20 || [...tags].some((t) => /risk-guard|forced-study|intent-lock/.test(t)) || max >= limit;
    row(`hook ${short}, ${label}`, bad ? 1 : 0, (med / 1000).toFixed(2), bad ? "RED" : "INFO",
      `median ${med} ms, slowest ${max} ms, first ${Math.round(times[0])} ms, of 20; rc ${JSON.stringify(rcs)} (want ${wantRc}), answered: ${[...tags].join(" / ")}; ${hooks.length} hook(s), ${hooks.every((h) => Array.isArray(h.args)) ? "exec form" : "through the shell"}, timeout ${limit / 1000}s`);
  }
  // control: the same hook must refuse a forbidden command, or the timed calls prove nothing
  if (pre.length) { const r = call(pre, "PreToolUse", bash("git commit --no-verify -m x")); judge(`hook control: forbidden command is refused, ${label}`, r.rc === "2" && /\[risk-guard\]/.test(r.out), `rc=${r.rc} ${tag(r.out)}`); }
}

// ---- scenarios --------------------------------------------------------------------------------------
function scenario(name, fn) {
  console.log(`\n=================== scenario ${name}`);
  const before = processes();
  try { fn(before); } catch (e) { row(`scenario ${name}`, 1, 0, "RED", "the test stopped: " + String(e && e.message).split("\n")[0]); }
  sweep(before);
}
const installed = (label, r) => judge(label, r.rc === 0, (r.out.match(/unknown option.*|.*FAILED.*/) || [""])[0], r.rc, r.secs);

function blocked(before) {
  const proxyJs = join(ROOT, "refusing-proxy.cjs"), hits = join(ROOT, "refused.txt");
  writeFileSync(hits, "");
  writeFileSync(proxyJs, `// CONNECT proxy on this runner only: GitHub release downloads are refused, everything else passes
const net = require("net"), http = require("http"), fs = require("fs");
const s = http.createServer((q, r) => { r.writeHead(403); r.end(); });
s.on("connect", (req, c, head) => {
  const [host, port] = req.url.split(":");
  c.on("error", () => {});
  if (/(^|\\.)github\\.com$|githubusercontent\\.com$/i.test(host)) { fs.appendFileSync(process.argv[2], host + "\\n"); return c.end("HTTP/1.1 403 Forbidden\\r\\n\\r\\n"); }
  const up = net.connect(+port || 443, host, () => { c.write("HTTP/1.1 200 Connection Established\\r\\n\\r\\n"); if (head.length) up.write(head); c.pipe(up); up.pipe(c); });
  up.on("error", () => c.destroy());
});
s.listen(8898, "127.0.0.1");`);
  const proxy = spawn(process.execPath, [proxyJs, hits], { stdio: "ignore" });
  try {
    sleep(2000);
    const P = "http://127.0.0.1:8898";
    const u = user("e", { HTTPS_PROXY: P, HTTP_PROXY: P, https_proxy: P, http_proxy: P, npm_config_proxy: P, npm_config_https_proxy: P, NO_PROXY: "localhost,127.0.0.1", NODE_USE_ENV_PROXY: "1" });
    const rel = "https://github.com/kiexpert/wkappbot-sdk/releases/latest/download/SHA256SUMS";
    const probe = exec("curl", ["-fsSL", "-o", join(ROOT, "probe"), rel], u.env, { timeout: 60000 });
    judge("blocked: release download is refused (precondition)", probe.rc !== 0, `curl rc=${probe.rc}`, probe.rc === 0 ? 1 : 0);
    judge("blocked: npm has no core package for Windows (precondition)", exec("npm", ["view", `wkappbot-core-win32-x64@${CORE_VER}`, "version"], u.env, { shell: WIN, timeout: 120000 }).rc !== 0, `wkappbot-core-win32-x64@${CORE_VER}`);
    const n = u.npm("candidate, no core package", "--omit=optional", WIN ? `"${PKG_TGZ}"` : PKG_TGZ);
    row("blocked: npm i candidate", n.rc, n.secs, "INFO", "");
    const i = u.cli("install");
    const lines = i.out.split("\n").map((l) => l.trim()).filter(Boolean);
    const failed = lines.filter((l) => /FAILED/.test(l)), trace = lines.filter((l) => /^at .+:\d+:\d+\)?$/.test(l));
    row("blocked: install exit code", i.rc, i.secs, i.rc === 0 ? "RED" : "INFO", i.rc === 0 ? "exit 0 although there is no core" : "non-zero");
    judge("blocked: one clear line says what failed", failed.length === 1 && !trace.length, `${failed.length} FAILED line(s), ${trace.length} stack-trace line(s): ${failed.join(" // ") || "none"}`);
    const s = u.shell(); judge("blocked: built-in shell stays off", isOff(s), s.text);
    const hooks = Object.keys(u.json().hooks || {}).filter((e) => hooksFor(u, e, e === "PreToolUse" ? "Bash" : null).length);
    const sameAsBefore = readFileSync(u.settings, "utf8") === SEED;
    judge("blocked: settings.json not wired (no half state)", sameAsBefore, sameAsBefore ? "byte-identical" : `changed; hook events wired: ${hooks.join(",") || "none"}; env keys: ${Object.keys(u.json().env || {}).join(",")}`);
    const coreDir = join(u.home, ".local", "share", "wkappbot"), linkDir = join(u.home, ".local", "bin");
    const ls = (d) => { try { return readdirSync(d); } catch { return []; } };
    const partial = ls(coreDir).filter((f) => /^wkappbot.*(\.exe|\.xz|\.tmp|\.part)$|\.(part|tmp|download)$/i.test(f));
    // a command left on PATH is dangling when it is a broken link, or a wkappbot*.cmd that does not answer
    const dangling = ls(linkDir).map((f) => { const p = join(linkDir, f); try { if (lstatSync(p).isSymbolicLink()) statSync(p); } catch { return f + " (broken link)"; }
      if (!WIN || !/^wkappbot.*\.cmd$/i.test(f)) return ""; const r = exec(`"${p}"`, ["--version"], u.env, { shell: true, timeout: 60000 }); return r.rc === 0 ? "" : `${f} (--version rc=${r.rc})`; }).filter(Boolean);
    judge("blocked: no core files and no dangling commands left", !partial.length && !dangling.length, `core folder: ${partial.join(",") || "no core files"}; dangling: ${dangling.join(",") || "none"}; commands present: ${ls(linkDir).join(",") || "none"}`);
    sleep(10000);
    const running = fromFolder(processes(), join(ROOT, "e"));
    judge("blocked: nothing left running from the install", !running.length, names(running) || "none", running.length ? 1 : 0);
    row("blocked: release hosts the proxy refused", 0, 0, "INFO", [...new Set(readFileSync(hits, "utf8").split("\n").filter(Boolean))].join(",") || "none");
  } finally { proxy.kill("SIGKILL"); }
}

if (process.env.SCENARIO === "blocked") scenario("E releases refused, no npm core", blocked);
else {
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
  // foreign look-alikes from another folder: same program name as the core, and a node process that only mentions the name
  const fdir = join(ROOT, "foreign"); mkdirSync(fdir, { recursive: true });
  const fexe = join(fdir, WIN ? "wkappbot-core.exe" : "wkappbot-core"); copyFileSync(process.execPath, fexe); if (!WIN) chmodSync(fexe, 0o755);
  const idle = ["-e", "setTimeout(()=>{},900000)"];
  const decoys = [["same program name, other folder", spawn(fexe, idle, { stdio: "ignore", windowsHide: true })], ["node with wkappbot in its arguments", spawn(process.execPath, [...idle, "wkappbot-eye-foreign"], { stdio: "ignore", windowsHide: true })]];
  for (const [, c] of decoys) c.on("error", () => {});
  sleep(3000);
  const isAlive = (c) => processes().some((p) => p.pid === c.pid);
  const up = decoys.filter(([, c]) => isAlive(c));
  const home = join(ROOT, u.name), mine = fromFolder(processes(), home);
  judge("uninstall: the install has processes running before it", mine.length > 0, names(mine) || "none", mine.length ? 0 : 1);
  const un = u.cli("uninstall"); judge("uninstall: exit code", un.rc === 0, "", un.rc, un.secs);
  let left = [];
  for (let k = 0; k < 20; k++) { left = fromFolder(processes(), home); if (!left.length) break; sleep(1000); }
  judge("uninstall: processes from the install's folder are gone", !left.length, left.length ? `${left.length} of ${mine.length} before: ${names(left)}` : `0 left, ${mine.length} before`, left.length ? 1 : 0);
  const now = new Set(processes().map((p) => p.pid)), gone = up.filter(([, c]) => !now.has(c.pid)).map(([n]) => n);
  judge("uninstall: foreign processes untouched", up.length === decoys.length && !gone.length, gone.length ? "ended: " + gone.join("; ") : `${up.length} of ${decoys.length} decoys up before and after`, gone.length ? 1 : 0);
  const stray = started(before).filter((p) => !left.some((q) => q.pid === p.pid) && !decoys.some(([, c]) => c.pid === p.pid));
  row("uninstall: other product-named processes, not from the folder", 0, 0, "INFO", names(stray) || "none");
  for (const [, c] of decoys) c.kill("SIGKILL");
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
}

console.log(`\n${reds} red row(s)`);
process.exit(reds ? 1 : 0);
