// ai-first-use-probe.mjs -- types every program name of the package once on a fresh machine: the first call installs the real program, the
// second starts it at once; then uninstall takes all of them away. No sign-in, no key: only --version is asked.
// Usage: node ai-first-use-probe.mjs PACKAGE_DIR OPENCODE_CONFIG_DIR   Prints one PASS or FAIL line per program.
import { spawn, spawnSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const [pkg, cfg] = process.argv.slice(2), win = process.platform === "win32";
const { CLI_TABLE } = await import(pathToFileURL(join(pkg, "lib", "cli-table.js")).href);
const state = JSON.parse(readFileSync(join(cfg, "wkappbot-code", "install-state.json"), "utf8"));
const shims = state.cliShims || [];
const shimOf = (n) => shims.find((p) => (win ? p.toLowerCase().endsWith("\\" + n + ".cmd") : p.endsWith("/" + n)));
const call = (file, args, ms) => new Promise((done) => {
  const t = Date.now(); let out = "", err = "";
  const c = spawn(win ? '"' + file + '"' : file, args, { shell: win, stdio: ["ignore", "pipe", "pipe"] });
  const k = setTimeout(() => { err += " TIMED OUT"; c.kill("SIGKILL"); }, ms);
  c.stdout.on("data", (d) => (out += d)); c.stderr.on("data", (d) => (err += d));
  c.on("error", (e) => (err += e.message)); c.on("close", (rc) => { clearTimeout(k); done({ rc, out: out.trim(), err, s: Math.round((Date.now() - t) / 1000) }); });
});
const clean = (s) => s.replace(/[^\x20-\x7e\n]/g, "").split("\n").map((l) => l.trim()).filter(Boolean);
let bad = 0;
async function one(r) {
  const p = shimOf(r.name);
  if (!p) {   // only a program the machine already has may lack a shim
    const has = spawnSync(win ? "where" : "which", [r.name], { encoding: "utf8" }).status === 0; if (!has) bad++;
    console.log((has ? "NOTE " : "FAIL ") + r.name + (has ? ": no shim, the machine already has this program" : ": no shim was laid")); return;
  }
  const a = await call(p, ["--version"], 900000), b = a.rc === 0 ? await call(p, ["--version"], 120000) : null;
  const still = existsSync(p), ok = a.rc === 0 && b.rc === 0 && !/installing|running the installer|downloading/.test(b.err);
  if (!ok) bad++;
  console.log((ok ? "PASS " : "FAIL ") + r.name + " (" + r.kind + ") first " + a.s + " s, second " + (b ? b.s + " s" : "-") + ", rc " + a.rc + ", shim path " + (still ? "there" : "GONE") + " | " + (clean(a.out)[0] || "").slice(0, 80));
  if (!ok) clean(a.err + "\n" + (b ? b.err : "")).slice(-12).forEach((l) => console.log("    " + l.slice(0, 200)));
}
// npm installs share one prefix, so they run one after another; the script programs each have their own folder and run beside them
await Promise.all([(async () => { for (const r of CLI_TABLE.filter((x) => x.kind === "npm")) await one(r); })(), ...CLI_TABLE.filter((x) => x.kind === "script").map(one)]);
const u = spawnSync(process.execPath, [join(pkg, "bin", "wkappbot-code.js"), "uninstall", "--config-dir", cfg], { encoding: "utf8", timeout: 600000 });
const last = clean(u.stdout + u.stderr).filter((l) => /uninstall done/.test(l)).pop() || "";
console.log("uninstall rc " + u.status + ": " + last.slice(0, 600));
const left = shims.filter((p) => existsSync(p));
const gone = u.status === 0 && left.length === 0; if (!gone) bad++;
console.log((gone ? "PASS" : "FAIL") + " uninstall leaves none of the names" + (left.length ? ": " + left.map((p) => p.split(/[\\/]/).pop()).join(", ") : ""));
console.log("RESULT bad " + bad);
process.exit(bad ? 1 : 0);
