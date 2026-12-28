// slowpc-linux.mjs -- runs ONE command on an imitated guarded PC: each start of a named program waits N ms first.
//   node slowpc-linux.mjs run [--ms 5000] NAME[*K] ... -- COMMAND ARGS      e.g. run node bash*2 git -- claude -p hi
// Only that command tree is delayed; nothing is installed. Statically linked programs and env -i children are not delayed.
// The last word stays with the Windows twin (slowpc.mjs). Counts go to stderr: STARTS NAME COUNT delay=TOTAL ms.
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

export function run(names, ms, cmd) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "slowpc-")), so = dir + "/slowpc.so", log = dir + "/log.txt";
  const end = (rc) => { fs.rmSync(dir, { recursive: true, force: true }); return rc; };
  const cc = spawnSync("cc", ["-shared", "-fPIC", "-O2", "-o", so, path.join(path.dirname(fileURLToPath(import.meta.url)), "slowpc.c")], { encoding: "utf8" });
  if (cc.status !== 0) { console.error("slowpc: no library, cc said: " + (cc.error ? cc.error.message : cc.stderr)); return Promise.resolve(end(1)); }
  const env = { ...process.env, LD_PRELOAD: [so, process.env.LD_PRELOAD].filter(Boolean).join(":"), SLOWPC_NAMES: "," + names.join(",") + ",", SLOWPC_MS: String(ms), SLOWPC_LOG: log };
  return new Promise((done) => {
    const child = spawn(cmd[0], cmd.slice(1), { env, stdio: "inherit" });
    for (const s of ["SIGINT", "SIGTERM"]) process.on(s, () => child.kill(s));
    child.on("error", (e) => { console.error("slowpc: " + e.message); done(end(127)); });
    child.on("exit", (code, sig) => {
      const count = {}; let all = 0;
      for (const l of fs.existsSync(log) ? fs.readFileSync(log, "utf8").split("\n").filter(Boolean) : []) {
        const [, name, delay] = l.split(" "); (count[name] ||= [0, 0])[0]++; count[name][1] += +delay; all++;
      }
      for (const n in count) console.error("STARTS " + n + " " + count[n][0] + " delay=" + count[n][1] + " ms");
      console.error("STARTS all " + all);
      done(end(sig ? 128 + os.constants.signals[sig] : code));
    });
  });
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const a = process.argv.slice(2), cut = a.indexOf("--"), names = a.slice(1, Math.max(cut, 1)), i = names.indexOf("--ms");
  const ms = i < 0 ? 5000 : Number(names.splice(i, 2)[1]);
  if (a[0] !== "run" || cut < 0 || cut === a.length - 1 || !names.length || !Number.isInteger(ms) || ms < 0 || names.some((n) => !/^[\w.+-]+(\*[1-9])?$/.test(n))) {
    console.error("usage: slowpc-linux.mjs run [--ms N] NAME[*K] ... -- COMMAND ARGS"); process.exit(64);
  }
  process.exit(await run(names, ms, a.slice(cut + 1)));
}
