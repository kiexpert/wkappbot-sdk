// slowpc-linux-selftest.mjs -- prints ok/FAIL lines with the measured value and RESULT n/n
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const TOOL = path.join(path.dirname(fileURLToPath(import.meta.url)), "slowpc-linux.mjs"), N = process.execPath, node = path.basename(fs.realpathSync(N));
let good = 0, all = 0;
const ok = (n, v, d) => { all++; if (v) good++; console.log((v ? "ok   " : "FAIL ") + n + "  " + d); };
const go = (names, cmd, o = {}) => { const t = Date.now(); const r = spawnSync(N, [TOOL, "run", "--ms", "700", ...names, "--", ...cmd], { encoding: "utf8", maxBuffer: 1 << 26, timeout: 60000, ...o }); return { ...r, ms: Date.now() - t, starts: (r.stderr.match(/^STARTS .*/gm) || []).join("; "), err: r.stderr.replace(/^STARTS .*\n/gm, "") }; };
const left = () => fs.readdirSync(os.tmpdir()).filter((f) => f.startsWith("slowpc-")).length;

go(["nothing"], [N, "-e", "0"]); // the first start is cold: not measured
const before = left(), base = go(["nothing"], [N, "-e", "console.log('hi')"]);
let r = go([node], [N, "-e", "console.log('hi')"]);
ok("c1 a named program waits 700 ms", r.ms - base.ms > 600 && r.ms - base.ms < 1100, base.ms + " -> " + r.ms + " ms");
ok("c2 same output, one start", r.stdout === "hi\n" && r.err === "" && r.starts === "STARTS " + node + " 1 delay=700 ms; STARTS all 1", r.starts);
ok("c3 an unnamed program is not delayed or counted", base.starts === "STARTS all 0", base.starts);
r = go([node.slice(0, -1), node + "x"], [N, "-e", "0"]); ok("c4 a part of the name is no match", r.starts === "STARTS all 0", r.starts);
r = go([node], [N, "-e", "process.exit(7)"]); ok("c5 exit code", r.status === 7, "rc=" + r.status);
r = go([node], [N, "-e", "process.kill(process.pid,'SIGTERM')"]); ok("c6 killed child gives 128 + signal", r.status === 143, "rc=" + r.status);
const big = "x".repeat(200000) + "\n"; r = go([node], [N, "-e", "process.stdin.pipe(process.stdout)"], { input: big }); ok("c7 200 KB through the pipes", r.stdout === big, r.stdout.length + " bytes");
r = go([node], [N, "-e", "console.log('o');console.error('e')"]); ok("c8 stderr apart", r.stdout === "o\n" && r.err === "e\n", JSON.stringify([r.stdout, r.err]));
const arg = "a \"q\"  b \uD64D"; r = go([node], [N, "-e", "console.log(JSON.stringify(process.argv[1]))", arg]); ok("c9 argument unchanged", r.stdout.trim() === JSON.stringify(arg), r.stdout.trim());
r = go(["bash"], ["bash", "-c", "echo a | (cat; echo b); (echo c)"]); ok("c10 forks are not starts", r.stdout === "a\nb\nc\n" && r.starts === "STARTS bash 1 delay=700 ms; STARTS all 1", r.starts);
r = go(["bash*2", "git"], ["bash", "-c", "git --version >/dev/null; git --version >/dev/null; :"]); ok("c11 *2 waits twice, grandchildren count", r.ms - base.ms > 2600 && /bash 1 delay=1400 ms/.test(r.starts) && /git 2 delay=1400 ms/.test(r.starts), r.ms + " ms " + r.starts);
r = go(["bash", node], ["bash", "-c", "cat \"$SLOWPC_LOG\"; :", "secret-argument"]); ok("c12 the log line holds no argument", /^\d{13} bash 700 \d+\n$/.test(r.stdout), JSON.stringify(r.stdout));
{ const two = [1, 2].map(() => new Promise((d) => { const c = spawn(N, [TOOL, "run", "--ms", "300", "bash", "--", "bash", "-c", "bash -c :; :"], { stdio: ["ignore", "ignore", "pipe"] }); let e = ""; c.stderr.on("data", (x) => { e += x; }); c.on("close", () => d(e)); })); const e = await Promise.all(two); ok("c13 two at once count apart", e.every((x) => /STARTS all 2\n/.test(x)), JSON.stringify(e)); }
const bad = [[], ["run", "node"], ["run", "--", "true"], ["run", "--ms", "x", "node", "--", "true"], ["run", "a b", "--", "true"]].map((a) => spawnSync(N, [TOOL, ...a]).status); ok("c14 usage errors", bad.every((x) => x === 64), bad.join(","));
ok("c15 no folder is left", left() === before, before + " -> " + left());
console.log("RESULT " + good + "/" + all); process.exit(good === all ? 0 : 1);
