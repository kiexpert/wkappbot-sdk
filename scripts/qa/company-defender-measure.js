// Start-up times on the current antivirus state of a throwaway Windows runner (the workflow sets the state).
// usage: node company-defender-measure.js <state label> <results.json> <install seconds>
// Each command: one first run, then 20 repeats (median and worst), in milliseconds. No paths are printed.
const cp = require("child_process"), fs = require("fs"), os = require("os"), path = require("path");
const [state, out, installSeconds] = process.argv.slice(2);
const home = os.homedir(), core = path.join(home, ".local", "share", "wkappbot");
const wk = path.join(core, "wkappbot.exe"), wksh = path.join(core, "wksh.exe");
const run = (file, args, opt) => {
  const t = process.hrtime.bigint();
  const r = cp.spawnSync(file, args, Object.assign({ encoding: "utf8", timeout: 120000 }, opt));
  return { ms: Number(process.hrtime.bigint() - t) / 1e6, rc: r.status === null ? "timeout" : r.status };
};
const settings = JSON.parse(fs.readFileSync(path.join(home, ".claude", "settings.json"), "utf8"));
const entry = ((settings.hooks || {}).PreToolUse || [])
  .filter((e) => !e.matcher || e.matcher === "*" || new RegExp(e.matcher).test("Bash"))
  .flatMap((e) => e.hooks || []).find((h) => h.type === "command");
const event = JSON.stringify({ session_id: "qa", hook_event_name: "PreToolUse", tool_name: "Bash", tool_input: { command: "echo hi" }, cwd: process.cwd() });
const shell = (settings.env || {}).CLAUDE_CODE_GIT_BASH_PATH || wksh;
const cases = [
  ["wkappbot.exe --version", wk, ["--version"]],
  ["wkappbot-core.exe --version", path.join(core, "wkappbot-core.exe"), ["--version"]],
  ["wksh.exe -c true", wksh, ["-c", "true"]],
  ["node -e 0", process.execPath, ["-e", "0"]],
  ["python -c pass", "python", ["-c", "pass"]],
  ["bash -c true (Git)", "C:\\Program Files\\Git\\bin\\bash.exe", ["-c", "true"]],
  ["skill read on-load (Eye)", wk, ["skill", "read", "on-load"]],
];
if (entry) cases.push(["one PreToolUse hook event",
  entry.args ? entry.command : shell, entry.args ? entry.args : ["-c", entry.command], { input: event }]);
const rows = cases.map(([name, file, args, opt]) => {
  const first = run(file, args, opt), rest = [];
  for (let i = 0; i < 20; i++) rest.push(run(file, args, opt));
  const s = rest.map((r) => r.ms).sort((a, b) => a - b);
  const rcs = [...new Set([first.rc, ...rest.map((r) => r.rc)])].join("/");
  return { name, first: Math.round(first.ms), median: Math.round((s[9] + s[10]) / 2), worst: Math.round(s[19]), rc: rcs };
});
// a hook that returns non-zero may be timing a refusal: say what it printed
const hook = cases.find((c) => c[0] === "one PreToolUse hook event");
if (hook) {
  const r = cp.spawnSync(hook[1], hook[2], Object.assign({ encoding: "utf8", timeout: 120000 }, hook[3]));
  const text = `${r.stderr || ""}${r.stdout || ""}`.split(home).join("<home>").split(home.replace(/\\/g, "/")).join("<home>");
  console.log(`hook event rc=${r.status}: ${text.replace(/\s+/g, " ").slice(0, 600)}`);
}
if (!entry) rows.push({ name: "one PreToolUse hook event", first: "-", median: "-", worst: "-", rc: "no hook found" });
rows.push({ name: "install --shell (core dir removed first), seconds", first: installSeconds, median: "-", worst: "-", rc: "-" });
const all = fs.existsSync(out) ? JSON.parse(fs.readFileSync(out, "utf8")) : [];
all.push({ state, rows });
fs.writeFileSync(out, JSON.stringify(all));
const md = [`| ${state} | first ms | median of 20 ms | worst of 20 ms | rc |`, "|---|---|---|---|---|",
  ...rows.map((r) => `| ${r.name} | ${r.first} | ${r.median} | ${r.worst} | ${r.rc} |`)].join("\n");
console.log(md);
if (process.env.GITHUB_STEP_SUMMARY) fs.appendFileSync(process.env.GITHUB_STEP_SUMMARY, md + "\n\n");
