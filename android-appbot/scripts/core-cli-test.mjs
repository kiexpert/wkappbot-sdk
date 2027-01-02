// Unit test of the signed JS core's wkappbot_cli verbs (help, file, suggest, git, gateway verbs) against a mock host.
// Run with no arguments from anywhere: node android-appbot/scripts/core-cli-test.mjs
// The mock host keeps one granted folder in memory and answers saf.* like SafStore (ok/error/needsGrant, paged reads).
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const src = fs.readFileSync(path.join(here, "../app/src/main/assets/core/core.js"), "utf8");

function makeHost({ granted = true, hostVerbs = "version\napp list", binary = [] } = {}) {
  const files = new Map();
  const ops = [];
  const out = (o) => JSON.stringify({ text: JSON.stringify(o), isError: o.ok === false });
  const noGrant = { ok: false, error: "no folder grant for 'documents'; call saf_grant and pick the folder once", needsGrant: true };
  const call = (op, argsJson) => {
    const a = JSON.parse(argsJson || "{}");
    ops.push(op);
    if (op === "cli.verbs") return hostVerbs === null ? JSON.stringify({ text: "unknown host op: cli.verbs", isError: true })
      : JSON.stringify({ text: hostVerbs, isError: false });
    if (op.startsWith("saf.") && !granted) return out(noGrant);
    const key = (a.label || "documents") + ":" + (a.path || "");
    if (op === "saf.write") { files.set(key, a.text); return out({ ok: true, path: a.path }); }
    if (op === "saf.read") {
      if (binary.includes(a.path)) return out({ ok: false, error: "binary_file", path: a.path, format: "png", mime: "image/png", bytes: 1234, width: 1080, height: 2400, hint: "use media_ocr {path, label}" });
      if (!files.has(key)) return out({ ok: false, error: "not found: " + a.path, needsGrant: false });
      const all = files.get(key); const off = a.offset || 0; const len = 10; // tiny pages: the core must follow nextOffset
      return out({ ok: true, path: a.path, offset: off, nextOffset: Math.min(all.length, off + len), truncated: off + len < all.length, text: all.slice(off, off + len) });
    }
    if (op === "saf.list") {
      const dir = (a.label || "documents") + ":" + (a.path ? a.path.replace(/\/+$/, "") + "/" : "");
      if (files.has(key) && a.path) return out({ ok: false, error: "not a folder: " + a.path, needsGrant: false });
      const names = new Map();
      for (const k of files.keys()) if (k.startsWith(dir)) { const r = k.slice(dir.length); const n = r.split("/")[0]; names.set(n, r.includes("/")); }
      if (!names.size && a.path) return out({ ok: false, error: "not found: " + a.path, needsGrant: false });
      return out({ ok: true, path: a.path || "", entries: [...names].map(([name, dir]) => ({ name, dir })) });
    }
    return JSON.stringify({ text: "unknown host op: " + op, isError: true });
  };
  return { files, ops, host: { call, apiVersion: () => 1, arg: () => "" } };
}

function load(opts) {
  const h = makeHost(opts);
  const ctx = { host: h.host };
  vm.createContext(ctx);
  vm.runInContext(src + "\nthis.core = core;", ctx);
  const cli = (...args) => JSON.parse(ctx.core.callTool("wkappbot_cli", JSON.stringify({ args })));
  const text = (...args) => { const r = cli(...args); return { t: r.content[0].text, err: r.isError }; };
  return { ...h, cli, text, core: ctx.core };
}

let n = 0;
const test = (name, fn) => { fn(); n++; console.log("PASS " + name); };

test("selftest and tool list still load", () => {
  const { core } = load();
  assert.equal(core.selftest(), "ok");
});

test("help lists core verbs and the app's verbs", () => {
  const { text } = load();
  const r = text("help");
  assert.equal(r.err, false);
  for (const w of ["file list", "suggest <text>", "reflex <words>", "skill search", "verbs the app answers itself", "app list"]) assert.ok(r.t.includes(w), w);
});

test("help shows how to run python3 and node, and no raw shell", () => {
  const t = load().text("help").t;
  for (const w of ["exec python3 -c", "node -e"]) assert.ok(t.includes(w), w);
  assert.ok(!t.includes("exec bash"), "help must not advertise a raw shell");
});

test("PR search help is sourced from Android host verbs", () => {
  const hostSource = fs.readFileSync(path.join(here, "../app/src/main/java/kr/kivilab/appbot/HostCliVerbs.kt"), "utf8");
  const line = hostSource.match(/"([^"\n]*git pr search[^"\n]*)"/)?.[1];
  assert.ok(line, "Android host PR search help is absent");
  assert.ok(load({hostVerbs: line}).text("help").t.includes("git pr search OWNER/REPO QUERY"));
  const r = load().text("git", "pr", "search", "owner/repo", "fix");
  assert.equal(r.err, true); assert.match(r.t, /git pr search OWNER\/REPO QUERY/);
});

test("dictation status help is sourced from the Android host", () => {
  const hostSource = fs.readFileSync(path.join(here, "../app/src/main/java/kr/kivilab/appbot/HostCliVerbs.kt"), "utf8");
  const line = hostSource.match(/"([^"\n]*dictation status[^"\n]*)"/)?.[1];
  assert.ok(line);
  const help = load({hostVerbs: line}).text("help").t;
  for (const command of ["dictation status", "model-status", "review-status", "archive-status"]) assert.ok(help.includes(command), command);
});
test("help on an APK without cli.verbs still answers", () => {
  const { text } = load({ hostVerbs: null });
  const r = text("help");
  assert.equal(r.err, false);
  assert.ok(r.t.includes("file list") && !r.t.includes("verbs the app answers itself"), r.t);
});

test("file write, read (paged), list, glob, grep", () => {
  const { text, files } = load();
  assert.equal(text("file", "write", "notes/a.txt", "hello", "phone world, second part").err, false);
  assert.equal(files.get("documents:notes/a.txt"), "hello phone world, second part");
  assert.deepEqual(text("file", "read", "notes/a.txt"), { t: "hello phone world, second part", err: false });
  text("file", "write", "notes/b.md", "line one\nPhone line two");
  assert.ok(text("file", "list", "notes").t.includes("a.txt"));
  const g = JSON.parse(text("file", "glob", "notes/*.MD").t);
  assert.deepEqual(g.entries.map(e => e.name), ["b.md"]);
  assert.equal(text("file", "grep", "phone", "notes").t, "notes/a.txt:1: hello phone world, second part\nnotes/b.md:2: Phone line two");
  assert.equal(text("file", "grep", "two", "notes/b.md").t, "notes/b.md:2: Phone line two");
  assert.equal(text("file", "grep", "zzz", "notes").t, "no match");
  assert.equal(text("file", "grep", "(", "notes").err, true);
});

test("file --label goes to that grant", () => {
  const { text, files } = load();
  text("file", "write", "--label", "Downloads", "x.txt", "dl");
  assert.equal(files.get("downloads:x.txt"), "dl");
  assert.equal(text("file", "read", "x.txt", "--label", "downloads").t, "dl");
});

test("file errors keep the host answer (not found, needsGrant) and bad usage", () => {
  assert.match(load().text("file", "read", "missing.txt").t, /not found/);
  const ng = load({ granted: false }).text("file", "read", "a.txt");
  assert.equal(ng.err, true); assert.match(ng.t, /"needsGrant":true/);
  assert.equal(load().text("file").err, true);
  assert.equal(load().text("file", "write", "only-path").err, true);
});

test("file read of a binary file keeps the host's binary_file answer", () => {
  const { text, ops } = load({ binary: ["1722136170644.png"] });
  const r = text("file", "read", "1722136170644.png", "--label", "downloads");
  assert.equal(r.err, true);
  const j = JSON.parse(r.t);
  assert.equal(j.ok, false); assert.equal(j.error, "binary_file"); assert.equal(j.mime, "image/png");
  assert.ok(j.hint.includes("media_ocr"));
  assert.ok(ops.includes("saf.read"));
});

test("suggest adds rows and lists the pending ones", () => {
  const { text, files } = load();
  assert.deepEqual(text("suggest", "list"), { t: "no pending suggestions", err: false });
  assert.match(text("suggest", "slow a11y tree:", "takes 3 s").t, /suggestion 1 added/);
  assert.match(text("suggest", "second one").t, /suggestion 2 added/);
  const rows = files.get("documents:wkappbot.hq/suggestions.jsonl").trim().split("\n").map(l => JSON.parse(l));
  assert.equal(rows.length, 2);
  assert.equal(rows[0].text, "slow a11y tree: takes 3 s");
  assert.equal(rows[0].from, "android"); assert.equal(rows[0].status, "pending");
  assert.ok(!isNaN(Date.parse(rows[0].ts)));
  const l = text("suggest", "list").t.split("\n");
  assert.equal(l.length, 2); assert.match(l[0], /^1\. \[.+\] slow a11y tree: takes 3 s$/);
});

test("suggest keeps done rows and broken lines in the file, lists only pending", () => {
  const { text, files } = load();
  files.set("documents:wkappbot.hq/suggestions.jsonl", '{"ts":"t0","text":"old","status":"done"}\nnot json');
  text("suggest", "new");
  const body = files.get("documents:wkappbot.hq/suggestions.jsonl");
  assert.ok(body.startsWith('{"ts":"t0","text":"old","status":"done"}\nnot json\n'), body);
  assert.match(text("suggest", "list").t, /^1\. \[.+\] new$/);
});

test("suggest without a grant reports needsGrant, never writes", () => {
  const { text, ops } = load({ granted: false });
  const r = text("suggest", "x");
  assert.equal(r.err, true); assert.match(r.t, /needsGrant/);
  assert.ok(!ops.includes("saf.write"));
});

test("git, skill, reflex and unknown verbs answer with where they live", () => {
  const { text } = load();
  assert.match(text("git", "status").t, /answered by the app: git login/);
  assert.match(text("skill", "edit", "x").t, /answered by the gateway/);
  assert.match(text("reflex", "push").t, /answered by the gateway/);
  const u = text("frobnicate");
  assert.equal(u.err, true); assert.match(u.t, /Run `help`/);
});

test("a11y verbs still route to host ops", () => {
  const { text, ops } = load();
  text("a11y", "tree"); text("global", "back");
  assert.deepEqual(ops, ["a11y.tree", "a11y.global"]);
});

console.log(`ALL PASS: ${n} core CLI checks`);
