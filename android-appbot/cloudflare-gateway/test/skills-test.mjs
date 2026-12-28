import assert from "node:assert/strict";
import { idScore, parseSkillJson, tokenize, toArgv, resetSkillCache } from "../src/skills.js";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const SKILLS = {
  "skills/wkappbot-workflow/wkedit.skill.json": { id: "wkedit", title: "wkedit bulk regex edit", desc: "regex substitution", steps: ["a", "b"], tags: ["regex"] },
  "skills/wkappbot-workflow/wkedit-howto.skill.json": { id: "wkedit-howto", title: "howto", desc: "wkedit regex", steps: [] },
  "skills/wkappbot/wkedit-shell-distortion-recovery-ref.skill.json": { id: "wkedit-shell-distortion-recovery-ref", title: "ref", desc: "regex", steps: [] },
  "skills/wkappbot-sdk/appbot-mcp-gateway.skill.json": { id: "appbot-mcp-gateway", title: "AppBot MCP gateway", desc: "android phone mcp", steps: ["x"] },
  "skills/wkappbot-workflow/git-push-guard.skill.json": { id: "git-push-guard", title: "git push guard", desc: "push rules", steps: [
    "Fetch before you push", "ROOT session: land files with ONE push command from the repo root", "Never force push a shared branch, it's a push that rewrites"] },
};
let treeCalls = 0, rawCalls = 0;
globalThis.fetch = async (u) => {
  u = String(u);
  if (u.startsWith("https://api.github.com/repos/kiexpert/wkappbot-sdk/git/trees/")) {
    treeCalls++;
    return Response.json({ tree: [...Object.keys(SKILLS).map(path => ({ path, type: "blob" })),
      { path: "README.md", type: "blob" }, { path: "skills/x/notaskill.txt", type: "blob" }] });
  }
  const m = u.match(/^https:\/\/raw\.githubusercontent\.com\/kiexpert\/wkappbot-sdk\/main\/(.+)$/);
  if (m && SKILLS[m[1]]) { rawCalls++; return new Response("﻿" + JSON.stringify(SKILLS[m[1]])); } // BOM on purpose
  return new Response("nope", { status: 404 });
};
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const rpc = async (path, body, headers = {}) => (await gateway.fetch(new Request(BASE + path, { method: "POST", headers, body: JSON.stringify(body) }), {}));
const cli = (args) => ({ jsonrpc: "2.0", id: 7, method: "tools/call", params: { name: "wkappbot_cli", arguments: { args } } });

await test("ranking rules", () => {
  assert.ok(idScore("wkedit", ["wkedit", "regex"]) >= 0);
  assert.ok(idScore("wkedit", ["wkedit"]) >= 16);
  assert.ok(idScore("wkedit-ref", ["wkedit"]) < idScore("wkedit", ["wkedit"]));
  assert.equal(idScore("unrelated", ["wkedit"]), 0);
  assert.equal(idScore("foo-ref", ["zzz"]), 0); // penalty only on a match
});
await test("BOM strip and tokenizer", () => {
  assert.equal(parseSkillJson("﻿{\"a\":1}").a, 1);
  assert.deepEqual(tokenize('a11y click "Settings app" x'), ["a11y", "click", "Settings app", "x"]);
  assert.deepEqual(toArgv(["skill", "list"]), ["skill", "list"]);
});
await test("public skills legacy handshake advertises only implemented versions", async () => {
  for (const [requested, selected] of [
    ["2024-11-05", "2024-11-05"], ["2025-03-26", "2025-03-26"],
    ["2025-06-18", "2025-06-18"], ["2025-11-25", "2025-11-25"],
    ["2026-07-28", "2025-11-25"], ["2099-01-01", "2025-11-25"],
    [{ unsupported: true }, "2025-11-25"], [undefined, "2025-06-18"]
  ]) {
    const response = await rpc("/skills/mcp", { jsonrpc: "2.0", id: 1, method: "initialize",
      params: { protocolVersion: requested } });
    assert.equal(response.status, 200);
    assert.equal((await response.json()).result.protocolVersion, selected);
  }
});
await test("/skills/mcp tools/list + search returns wkedit first", async () => {
  resetSkillCache();
  const l = await (await rpc("/skills/mcp", { jsonrpc: "2.0", id: 1, method: "tools/list" })).json();
  assert.equal(l.result.tools[0].name, "wkappbot_cli");
  const r = await (await rpc("/skills/mcp", cli("skill search wkedit regex"))).json();
  assert.equal(r.result.isError, false);
  assert.ok(r.result.content[0].text.startsWith("wkedit "), r.result.content[0].text);
});
await test("tree cached (10 min)", async () => {
  const before = treeCalls;
  await rpc("/skills/mcp", cli(["skill", "list"]));
  assert.equal(treeCalls, before);
});
await test("skill read and list", async () => {
  const r = await (await rpc("/skills/mcp", cli("skill read wkedit"))).json();
  assert.match(r.result.content[0].text, /# wkedit \(wkappbot-workflow\)[\s\S]*1\. a/);
  const l = await (await rpc("/skills/mcp", cli("skill list wkappbot-sdk"))).json();
  assert.equal(l.result.content[0].text, "appbot-mcp-gateway");
  const bad = await (await rpc("/skills/mcp", cli("skill read ../../etc"))).json();
  assert.equal(bad.result.isError, true);
});
await test("skill read --keep shows only the matching steps, numbered as in the skill", async () => {
  const r = await (await rpc("/skills/mcp", cli(["skill", "read", "git-push-guard", "--keep", "force push"]))).json();
  const t = r.result.content[0].text;
  assert.match(t, /\(--keep: 1 of 3 steps\)\n3\. Never force push/);
  assert.ok(!t.includes("1. Fetch"), t);
  const two = (await (await rpc("/skills/mcp", cli(["skill", "read", "git-push-guard", "--keep", "fetch,ROOT"]))).json()).result.content[0].text;
  assert.match(two, /1\. Fetch[\s\S]*2\. ROOT/);
  const none = (await (await rpc("/skills/mcp", cli(["skill", "read", "git-push-guard", "--keep", "zzz"]))).json()).result.content[0].text;
  assert.match(none, /matched no step; all steps shown\)\n1\. Fetch/);
});
await test("reflex finds the steps carrying the words and answers the recall read", async () => {
  const r = await (await rpc("/skills/mcp", cli("reflex push root"))).json();
  assert.equal(r.result.isError, false);
  const t = r.result.content[0].text;
  assert.equal(t, "git-push-guard #2: ROOT session: land files with ONE push command from the repo root\n" +
    "  -> wkappbot skill read git-push-guard --keep 'ROOT session: land files with ONE push command from the repo'"); // fragment: first 60 chars
  const q = (await (await rpc("/skills/mcp", cli("reflex force push"))).json()).result.content[0].text;
  assert.match(q, /--keep 'Never force push a shared branch, its a push that rewrites'/); // quote dropped so the read stays one shell word
  const miss = (await (await rpc("/skills/mcp", cli("reflex qqqq"))).json()).result.content[0].text;
  assert.equal(miss, "no reflex step matches: qqqq");
  assert.equal((await (await rpc("/skills/mcp", cli("reflex"))).json()).result.isError, true);
});
await test("skill edit says it is not on the phone yet", async () => {
  const r = await (await rpc("/skills/mcp", cli("skill edit git-push-guard --add-step x"))).json();
  assert.equal(r.result.isError, true);
  assert.match(r.result.content[0].text, /skill edit is not available on the phone yet/);
});
await test("non-skill commands refused offline; unknown tool errors", async () => {
  const r = await (await rpc("/skills/mcp", cli("a11y tree"))).json();
  assert.equal(r.result.isError, true);
  const u = await (await rpc("/skills/mcp", { jsonrpc: "2.0", id: 2, method: "tools/call", params: { name: "x" } })).json();
  assert.ok(u.error);
});
await test("/mcp answers skill calls only with bearer; others go to the phone", async () => {
  const env = { DEVICE_KEY: "a".repeat(64), DEVICE: { idFromName: () => 1, get: () => ({ fetch: async () => new Response('{"jsonrpc":"2.0","id":1,"result":"phone"}') }) } };
  const req = (h) => gateway.fetch(new Request(BASE + "/mcp", { method: "POST", headers: h, body: JSON.stringify(cli("skill search wkedit")) }), env);
  const withAuth = await (await req({ Authorization: "Bearer t" })).json();
  assert.ok(withAuth.result.content[0].text.startsWith("wkedit "));
  const noAuth = await (await req({})).json();
  assert.equal(noAuth.result, "phone");
  const rf = await gateway.fetch(new Request(BASE + "/mcp", { method: "POST", headers: { Authorization: "Bearer t" }, body: JSON.stringify(cli("reflex push root")) }), env);
  assert.match((await rf.json()).result.content[0].text, /^git-push-guard #2/);
  const file = await gateway.fetch(new Request(BASE + "/mcp", { method: "POST", headers: { Authorization: "Bearer t" }, body: JSON.stringify(cli("file list")) }), env);
  assert.equal((await file.json()).result, "phone");
});
await test("API 403 falls back to bundled index", async () => {
  resetSkillCache();
  const real = globalThis.fetch;
  globalThis.fetch = async (u, i) => String(u).startsWith("https://api.github.com") ? new Response("rate", { status: 403 }) : real(u, i);
  const r = await (await rpc("/skills/mcp", cli("skill list"))).json();
  globalThis.fetch = real; resetSkillCache();
  assert.equal(r.result.isError, false);
  assert.match(r.result.content[0].text, /^\d+ public skills/);
});
await test("API 403: a skill added after the deploy is still listed, from the public registry", async () => {
  resetSkillCache();
  const real = globalThis.fetch;
  const added = "skills/wkappbot-sdk/added-after-deploy.skill.json";
  globalThis.fetch = async (u, i) => {
    u = String(u);
    if (u.startsWith("https://api.github.com")) return new Response("rate", { status: 403 });
    if (u.endsWith("/main/docs/skills.json")) return Response.json([{ id: "added-after-deploy", sourcePath: added }, { id: "x", sourcePath: "bin/other.skill.json" }]);
    if (u.endsWith("/main/" + added)) return Response.json({ id: "added-after-deploy", steps: ["one"] });
    return real(u, i);
  };
  const r = await (await rpc("/skills/mcp", cli("skill read added-after-deploy"))).json();
  globalThis.fetch = real; resetSkillCache();
  assert.equal(r.result.isError, false, r.result.content[0].text);
  assert.match(r.result.content[0].text, /^# added-after-deploy \(wkappbot-sdk\)/);
});
await test("skill read and search stay within the caller's budget; without one they are whole", async () => {
  resetSkillCache();
  SKILLS["skills/wkappbot-workflow/long-skill.skill.json"] = { id: "long-skill", title: "long skill 긴 글", desc: "긴 설명 ".repeat(40),
    steps: Array.from({ length: 30 }, (_, i) => `step ${i} 한글 단계 ` + "x".repeat(80)) };
  for (let i = 0; i < 8; i++) SKILLS[`skills/wkappbot-workflow/long-match-${i}.skill.json`] = { id: `long-match-${i}`, title: "long", desc: "d".repeat(200), steps: [] };
  const size = (r) => new TextEncoder().encode(r.result.content[0].text).length;
  const ask = async (args, budget) => (await rpc("/skills/mcp", { jsonrpc: "2.0", id: 1, method: "tools/call",
    params: { name: "wkappbot_cli", arguments: { args, ...(budget === undefined ? {} : { budget }) } } })).json();
  const whole = await ask(["skill", "read", "long-skill"]);
  assert.ok(size(whole) > 2000);
  assert.equal(whole.result._meta, undefined);
  for (const args of [["skill", "read", "long-skill"], "skill search long", ["skill", "list", "wkappbot-workflow"], "reflex step"]) {
    for (const budget of [200, 400]) {
      const r = await ask(args, budget);
      assert.ok(size(r) <= budget, `${args} budget ${budget}: ${size(r)} bytes`);
    }
  }
  const cut = await ask(["skill", "read", "long-skill"], 400);
  assert.match(cut.result.content[0].text, /\[budget: cut at 400 of \d+ bytes/);
  assert.equal(cut.result._meta["appbot/truncated"], true);
  assert.ok(!cut.result.content[0].text.includes("\uFFFD"));
  const flag = await ask("skill read long-skill --budget 300");
  assert.ok(size(flag) <= 300);
  assert.equal((await ask(["skill", "read", "long-skill"], 100000)).result.content[0].text, whole.result.content[0].text);
});
console.log("ALL PASS: " + count + " skills gateway checks");
