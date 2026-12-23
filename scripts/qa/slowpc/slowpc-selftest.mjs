// slowpc-selftest.mjs -- runs on a Windows runner only; prints ok/FAIL lines and RESULT n/n
import fs from "node:fs";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { build, on, off, rows, clear, io, ROOT_KEY } from "./slowpc.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url)), N = process.execPath;
let good = 0, all = 0;
const ok = (n, v, d) => { all++; if (v) good++; console.log((v ? "ok   " : "FAIL ") + n + "  " + d); };
const run = (args, o = {}) => { const t = Date.now(); const r = spawnSync(N, args, { encoding: "utf8", maxBuffer: 1 << 26, timeout: 60000, ...o }); return { ...r, ms: Date.now() - t }; };
const key = (n) => spawnSync("C:\\Windows\\System32\\reg.exe", ["query", ROOT_KEY + "\\" + n, "/s"], { encoding: "utf8" });
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

const before = key("node.exe").status;
const plain = run(["-e", "console.log('hi')"]);
ok("c1 plain start is fast", plain.ms < 700, plain.ms + " ms");
for (const [k, v] of [["CI", ""], ["GITHUB_ACTIONS", ""], ["RUNNER_ENVIRONMENT", "self-hosted"]]) { const r = spawnSync(N, [path.join(HERE, "slowpc.mjs"), "on", "node.exe"], { encoding: "utf8", env: { ...process.env, [k]: v } }); ok("c12 refused with " + k + "=" + JSON.stringify(v), r.status !== 0 && /refused/.test(r.stderr) && key("node.exe").status === before, "rc=" + r.status); }
build(path.join(HERE, "slowpc.cs")); clear();
const said = (f) => { try { f(); return "no throw"; } catch (e) { return e.message; } }, undo = () => fs.existsSync("C:\\slowpc\\undo.json"), real = io.reg;
try {
  let adds = 0; io.reg = (...a) => (a[0] === "add" && ++adds === 2 ? { status: 5, stderr: "denied" } : real(...a));
  let m = said(() => on(["slowpc-a.exe", "slowpc-b.exe"], 1, "every")); io.reg = real;
  ok("c14 a failed on takes back what it set", /denied/.test(m) && key("slowpc-a.exe").status === 1 && !undo(), m);
  on(["slowpc-a.exe", "slowpc-b.exe"], 1, "every");
  io.reg = (...a) => (a[0] === "delete" && a[1].endsWith("slowpc-b.exe") ? { status: 5, stderr: "denied" } : real(...a));
  m = said(off); io.reg = real;
  ok("c15 a failed off says so and keeps the record", /still set.*: slowpc-b\.exe$/.test(m) && undo() && key("slowpc-b.exe").status === 0 && key("slowpc-a.exe").status === 1, m);
  for (const [n, bad] of [["denied", { status: 1, stderr: "ERROR: Access is denied." }], ["empty", { status: 0, stdout: "" }]]) {
    io.reg = (...a) => (a[0] === "query" || a[0] === "delete" ? bad : real(...a)); m = said(off); io.reg = real;
    ok("c17 a query that is " + n + " keeps the record", /cannot list/.test(m) && undo() && key("slowpc-b.exe").status === 0, m);
  }
  m = said(off); ok("c16 the next off finishes it", m === "no throw" && !undo() && key("slowpc-b.exe").status === 1, m);
  on(["node.exe"], 1000, "every");
  let r = run(["-e", "console.log('hi')"]);
  ok("c2 delayed, same output", r.ms >= 1000 && r.ms < 4000 && r.stdout === plain.stdout, r.ms + " ms out=" + JSON.stringify(r.stdout) + " err=" + (r.stderr || "").slice(0, 200));
  ok("c7 one start, one line", rows().length === 1, rows().length + " lines");
  r = run(["-e", "process.exit(7)"]); ok("c3 exit code", r.status === 7, "rc=" + r.status);
  const big = "x".repeat(200000) + "\n"; r = run(["-e", "process.stdin.pipe(process.stdout)"], { input: big }); ok("c4 200 KB through the pipes", r.stdout === big, (r.stdout || "").length + " bytes");
  r = run(["-e", "console.log('o');console.error('e')"]); ok("c5 stderr apart", r.stdout === "o\n" && r.stderr === "e\n", JSON.stringify([r.stdout, r.stderr]));
  const arg = "a \"q\"  b \uD64D"; r = run(["-e", "console.log(JSON.stringify(process.argv[1]))", arg]); ok("c6 argument unchanged", (r.stdout || "").trim() === JSON.stringify(arg), (r.stdout || "").trim());
  ok("c10 no arguments in the log", !/console|process|\uD64D/.test(fs.readFileSync("C:\\slowpc\\log.txt", "utf8")), rows().length + " lines");
  const mark = path.join(HERE, "alive.txt"); fs.rmSync(mark, { force: true });
  const c = spawn(N, ["-e", "setInterval(()=>require('fs').writeFileSync(" + JSON.stringify(mark) + ",String(Date.now())),100)"], { stdio: "ignore" });
  await wait(2500); const lived = fs.existsSync(mark); c.kill(); await wait(1500); const a = lived && fs.readFileSync(mark, "utf8"); await wait(700);
  ok("c9 the child dies with it", lived && a === fs.readFileSync(mark, "utf8"), "lived=" + lived);
  off(); clear(); on(["node.exe"], 1000, "first"); run(["-e", "0"]); run(["-e", "0"]);
  const d = rows().map((x) => x.delay); ok("c8 first start slow, then cached", d[0] === 1000 && d[1] === 100, d.join(","));
  off(); clear();
  const git = "C:\\Program Files\\Git\\bin\\bash.exe"; on([git + "*2"], 1000, "every");
  const t = Date.now(); const b = spawnSync(git, ["-c", "echo a | cat; (echo b)"], { encoding: "utf8", timeout: 60000 }); const ms = Date.now() - t;
  ok("c13 Git Bash by path, twice the delay, forks work", b.stdout === "a\nb\n" && ms >= 2000 && rows().length === 1, ms + " ms out=" + JSON.stringify(b.stdout) + " err=" + (b.stderr || "").slice(0, 200) + " lines=" + rows().length);
} catch (e) { ok("no throw", false, e.message); } finally { io.reg = real; off(); }
const last = run(["-e", "0"]);
ok("c11 off restores the registry and the speed", key("node.exe").status === before && key("bash.exe").status !== 0 && last.ms < 700, last.ms + " ms");
console.log("RESULT " + good + "/" + all); process.exit(good === all ? 0 : 1);
