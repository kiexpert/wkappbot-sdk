// What works on a Windows PC whose only Git is the portable build: the login helper, the remembered login, skill, wkhippo, links.
// Only a made-up login is stored and it is removed again. Every call has a time limit, since a login window would wait for a person.
import { spawn, spawnSync } from "node:child_process";
import { existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, symlinkSync, writeFileSync } from "node:fs";
import { homedir, tmpdir } from "node:os";
import { join } from "node:path";

let bad = 0;
const say = (ok, name, more = "") => { if (!ok) bad++; console.log((ok ? "PASS " : "FAIL ") + name + (more ? "  " + more : "")); };
const note = (name, more = "") => console.log("NOTE " + name + (more ? "  " + more : ""));
const short = (s, n = 300) => String(s).replace(/\s+/g, " ").trim().slice(0, n);
const git = join(process.env.LOCALAPPDATA, "Programs", "Git");
const bash = join(git, "bin", "bash.exe");

function run(cmd, args, { input = "", ms = 60000, shell = false, env = {} } = {}) {
  return new Promise((done) => {
    const t0 = Date.now();
    const p = spawn(cmd, args, { shell, windowsHide: true, env: { ...process.env, ...env } });
    let out = "", err = "", over = false, ended = false;
    const end = (rc) => { if (ended) return; ended = true; clearTimeout(timer); done({ rc, out, err, over, ms: Date.now() - t0 }); };
    const timer = setTimeout(() => {
      over = true;
      const kids = spawnSync("powershell", ["-NoProfile", "-Command", "Get-CimInstance Win32_Process | Where-Object { $_.Name -match 'git|credential|helper' } | ForEach-Object { $_.Name }"], { encoding: "utf8" });
      note("still open at the time limit:", short(kids.stdout));
      spawnSync("taskkill", ["/T", "/F", "/PID", String(p.pid)]);
      setTimeout(() => end(null), 3000);
    }, ms);
    p.stdout.on("data", (d) => { out += d; });
    p.stderr.on("data", (d) => { err += d; });
    p.stdin.on("error", () => {});
    p.on("error", (e) => { err += e.message; end(-1); });
    p.on("close", end);
    p.stdin.end(input);
  });
}
const show = (r) => `rc ${r.rc} in ${r.ms} ms${r.over ? " TIME LIMIT" : ""} | ${short(r.out)} | ${short(r.err)}`;

console.log("--- login helper ---");
const where = await run("where.exe", ["git"]);
say(short(where.out).toLowerCase().startsWith(git.toLowerCase()), "the only git is the portable one", short(where.out));
const helper = await run("git", ["config", "--show-origin", "--get-all", "credential.helper"]);
note("credential.helper", show(helper));
say(!/helper-selector/.test(helper.out), "no helper-selector, which opens a window that asks which helper to use");
const gcm = await run("git", ["credential-manager", "--version"]);
say(gcm.rc === 0, "Git Credential Manager runs", show(gcm));

console.log("--- remembered login, a made-up one ---");
const quiet = { GCM_INTERACTIVE: "never", GIT_TERMINAL_PROMPT: "0" };
const who = "protocol=https\nhost=github.com\nusername=wk-probe\n";
const save = await run("git", ["credential", "approve"], { input: who + "password=made-up-value\n\n", env: quiet });
say(save.rc === 0 && !save.over, "a login is stored", show(save));
const again = await run("git", ["credential", "fill"], { input: who + "\n", env: quiet });
say(/password=made-up-value/.test(again.out), "a new process gets it back without asking", `rc ${again.rc} in ${again.ms} ms${again.over ? " TIME LIMIT" : ""} | ${short(again.err)}`);
const fromBash = await run(bash, ["-lc", "git credential fill"], { input: who + "\n", env: quiet });
say(/password=made-up-value/.test(fromBash.out), "Git Bash gets the same login", `rc ${fromBash.rc} in ${fromBash.ms} ms`);
await run("git", ["credential", "reject"], { input: who + "password=made-up-value\n\n", env: quiet });
const after = await run("git", ["credential", "fill"], { input: who + "\n", env: quiet });
say(!/password=made-up-value/.test(after.out), "the made-up login is gone again", `rc ${after.rc}`);
note("with no stored login and nobody to ask", show(after));

console.log("--- skill and wkhippo ---");
const py = await run("where.exe", ["python", "python3", "py"]);
note("python on this path", short(py.out) || "none");
for (const [name, want] of [["wkappbot skill read on-load", /on-load/], ["wkappbot skill search windows tool bootstrap install", /match/]]) {
  const a = await run(name, [], { shell: true, ms: 120000 });
  say(a.rc === 0 && want.test(a.out), "cmd: " + name, `rc ${a.rc} in ${a.ms} ms, ${a.out.length} characters | ${short(a.err, 200)}`);
  const b = await run(bash, ["-lc", name], { ms: 120000 });
  say(b.rc === 0 && want.test(b.out), "Git Bash: " + name, `rc ${b.rc} in ${b.ms} ms, ${b.out.length} characters | ${short(b.err, 200)}`);
}
const sid = "0101abcd-0000-4000-8000-00000000cafe", proj = join(homedir(), ".claude", "projects", "C--wk-probe"), cwd = join(tmpdir(), "wk-probe");
mkdirSync(proj, { recursive: true }); mkdirSync(cwd, { recursive: true });
const ts = new Date().toISOString(), base = { sessionId: sid, cwd, version: "2.0.0", timestamp: ts };
writeFileSync(join(proj, sid + ".jsonl"), [
  { ...base, type: "user", uuid: "u1", parentUuid: null, message: { role: "user", content: "please probe the portable git walnut" } },
  { ...base, type: "assistant", uuid: "a1", parentUuid: "u1", message: { id: "m1", role: "assistant", content: [{ type: "tool_use", id: "t1", name: "Bash", input: { command: "wkappbot skill read on-load" } }] } },
  { ...base, type: "user", uuid: "u2", parentUuid: "a1", message: { role: "user", content: [{ type: "tool_result", tool_use_id: "t1", content: "on-load printed" }] } },
].map((x) => JSON.stringify(x)).join("\n") + "\n");
for (const [name, want] of [["wkhippo --help", /reflex/], ["wkhippo reflex --since 3d --local", /0101abcd/], [`wkhippo reflex ${sid} --rows --local`, /walnut|on-load/], ["wkhippo recall walnut --all", /0101ab/]]) {   // recall prints the first 6 characters of the id
  const a = await run(name, [], { shell: true, ms: 120000 });
  say(a.rc === 0 && want.test(a.out) && !/python not found|\[wkhippo\] no matches found/.test(a.err), "cmd: " + name, show(a));
  const b = await run(bash, ["-lc", name], { ms: 120000 });
  say(b.rc === 0 && want.test(b.out), "Git Bash: " + name, show(b));
}

console.log("--- symbolic links ---");
const links = [];
const walk = (dir, deep) => {
  let names = []; try { names = readdirSync(dir); } catch { return; }
  for (const n of names) {
    const p = join(dir, n); let s; try { s = lstatSync(p); } catch { continue; }
    if (s.isSymbolicLink()) links.push(p); else if (s.isDirectory() && deep > 0) walk(p, deep - 1);
  }
};
const prefix = short((await run("npm.cmd", ["prefix", "-g"], { shell: true })).out);
for (const d of [join(homedir(), ".wkappbot-code"), join(homedir(), ".wk-harness"), join(homedir(), ".local", "bin"), join(homedir(), ".claude"), join(homedir(), ".config"), git, prefix]) if (existsSync(d)) walk(d, d === prefix ? 4 : 8);
note("links or junctions the setup made: " + links.length, links.slice(0, 12).join(" ; "));
try { symlinkSync(join(tmpdir(), "none"), join(tmpdir(), "wk-probe-link" + process.pid)); note("this account may create symbolic links, a normal user may not"); } catch (e) { note("this account may not create symbolic links", e.code); }
const sub = await run(bash, ["-lc", "cat <(echo substitution-works); ls -l /dev/fd | head -n 2"]);
say(/substitution-works/.test(sub.out), "process substitution works in the portable Git Bash", show(sub));
const cfg = join(git, "etc", "gitconfig");
note("portable etc/gitconfig", existsSync(cfg) ? short(readFileSync(cfg, "utf8"), 700) : "missing");
console.log("RESULT probe failures " + bad);
process.exit(bad ? 1 : 0);
