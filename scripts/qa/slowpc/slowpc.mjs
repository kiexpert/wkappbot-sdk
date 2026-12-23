// slowpc.mjs -- makes chosen programs start slowly on a throwaway Windows runner, the way a guarded office PC does
// (about 5 s per program start), so installs, hooks and shells can be timed under that load. It only delays.
//   node slowpc.mjs on --ms 5000 [--mode every|first] NAME.exe[*N] "C:\full\path\bash.exe"[*N] ...
//   node slowpc.mjs off | report | clear
// A full path delays only that file (needed for Git Bash: its inner bash.exe must fork itself undelayed); *N = N delays.
// Refused outside a GitHub-hosted runner (thrown away after the job): a real PC must never get it.
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const DIR = "C:\\slowpc", EXE = DIR + "\\slowpc.exe", UNDO = DIR + "\\undo.json", LOG = DIR + "\\log.txt";
const ROOT = "HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Image File Execution Options";
const CSC = "C:\\Windows\\Microsoft.NET\\Framework64\\v4.0.30319\\csc.exe";
export const io = { reg: (...a) => spawnSync("C:\\Windows\\System32\\reg.exe", a, { encoding: "utf8", windowsHide: true }) };   // the selftest makes it fail
const reg = (...a) => io.reg(...a);
const must = (r, what) => { if (r.status !== 0) throw new Error(what + ": " + (r.stderr || r.stdout || r.error)); };

// The names that have a key, read from the parent's list: reg answers 1 for "no such key" and for "access denied" alike.
function present() {
  const r = reg("query", ROOT); must(r, "cannot list the keys");
  const names = r.stdout.split(/\r?\n/).filter((l) => /^HKEY_/.test(l)).map((l) => l.trim().split("\\").pop().toLowerCase());
  if (!names.length) throw new Error("cannot list the keys: empty answer");   // Windows always has some of its own
  return new Set(names);
}

export function build(src) {
  fs.mkdirSync(DIR, { recursive: true });
  if (fs.existsSync(EXE)) return;
  const r = spawnSync(CSC, ["/nologo", "/platform:x64", "/optimize", "/target:exe", "/out:" + EXE, src], { encoding: "utf8" });
  if (r.status !== 0) throw new Error("csc: " + r.stdout);
}

export function on(targets, ms, mode) {
  const e = process.env;
  if (e.CI !== "true" || e.GITHUB_ACTIONS !== "true" || e.RUNNER_ENVIRONMENT !== "github-hosted") throw new Error("refused: not a GitHub-hosted runner");
  if (fs.existsSync(UNDO)) throw new Error("already on: run off first");
  const plan = targets.map((t) => { const [, p, n] = /^(.*?)(?:\*(\d))?$/.exec(t); return { p, n: n || "1", name: path.win32.basename(p), full: path.win32.isAbsolute(p) }; });
  const byName = {};
  for (const x of plan) (byName[x.name] ||= []).push(x);
  const own = present();
  for (const name in byName) if (own.has(name.toLowerCase())) throw new Error("refused: " + name + " already has a key of its own");
  fs.writeFileSync(DIR + "\\delay.txt", String(ms)); fs.writeFileSync(DIR + "\\mode.txt", mode);
  fs.writeFileSync(UNDO, JSON.stringify(Object.keys(byName)));   // before the first change, so off always knows
  try { for (const name in byName) {
    const key = ROOT + "\\" + name;
    byName[name].forEach((x, i) => {
      const k = x.full ? key + "\\" + i : key;
      if (x.full) {
        must(reg("add", key, "/v", "UseFilter", "/t", "REG_DWORD", "/d", "1", "/f"), "filter");
        must(reg("add", k, "/v", "FilterFullPath", "/t", "REG_SZ", "/d", x.p, "/f"), "path");
      }
      must(reg("add", k, "/v", "Debugger", "/t", "REG_SZ", "/d", EXE + " x" + x.n, "/f"), "debugger");
    });
  } } catch (err) { try { off(); } catch (e2) { err.message += "; " + e2.message; } throw err; }   // half on is worse than off
}

export function off() {
  if (!fs.existsSync(UNDO)) return 0;
  const names = JSON.parse(fs.readFileSync(UNDO, "utf8"));
  for (const n of names) reg("delete", ROOT + "\\" + n, "/f");   // on refused every name that had a key, so each key is ours
  const now = present(), left = names.filter((n) => now.has(n.toLowerCase()));   // throws, with the record kept, when it cannot tell
  if (left.length) { fs.writeFileSync(UNDO, JSON.stringify(left)); throw new Error("off: still set, run off again: " + left.join(", ")); }
  fs.rmSync(UNDO); return names.length;
}

export const rows = () => (fs.existsSync(LOG) ? fs.readFileSync(LOG, "utf8").split(/\r?\n/).filter(Boolean).map((l) => { const [at, name, delay, rc, total] = l.split(" "); return { at, name, delay: +delay, rc, total: +total }; }) : []);
export const clear = () => { fs.rmSync(LOG, { force: true }); fs.rmSync(DIR + "\\scan", { recursive: true, force: true }); };
export const ROOT_KEY = ROOT;

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [verb, ...a] = process.argv.slice(2);
  const opt = (k, d) => { const i = a.indexOf(k); if (i < 0) return d; const v = a[i + 1]; a.splice(i, 2); return v; };
  if (verb === "on") { const ms = opt("--ms", "5000"), mode = opt("--mode", "every"); build(path.join(path.dirname(fileURLToPath(import.meta.url)), "slowpc.cs")); on(a, ms, mode); console.log("slowpc on: " + a.join(", ") + " +" + ms + " ms, " + mode); }
  else if (verb === "off") console.log("slowpc off: " + off() + " names");
  else if (verb === "clear") clear();
  else if (verb === "report") { const c = {}; for (const r of rows()) { (c[r.name.toLowerCase()] ||= { starts: 0, delay: 0 }).starts++; c[r.name.toLowerCase()].delay += r.delay; } for (const n in c) console.log("STARTS " + n + " " + c[n].starts + " delay=" + c[n].delay + " ms"); console.log("STARTS all " + rows().length); }
  else { console.log("usage: slowpc.mjs on [--ms N] [--mode every|first] NAME.exe[*N]... | off | report | clear"); process.exit(64); }
}
