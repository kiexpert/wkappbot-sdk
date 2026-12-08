import assert from "node:assert/strict";
import { idScore, parseSkillJson, tokenize, toArgv, resetSkillCache } from "../src/skills.js";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const SKILLS = {
  "skills/wkappbot-workflow/wkedit.skill.json": { id: "wkedit", title: "wkedit bulk regex edit", desc: "regex substitution", steps: ["a", "b"], tags: ["regex"] },
  "skills/wkappbot-workflow/wkedit-howto.skill.json": { id: "wkedit-howto", title: "howto", desc: "wkedit regex", steps: [] },
  "skills/wkappbot/wkedit-shell-distortion-recovery-ref.skill.json": { id: "wkedit-shell-distortion-recovery-ref", title: "ref", desc: "regex", steps: [] },
  "skills/wkappbot-sdk/appbot-mcp-gateway.skill.json": { id: "appbot-mcp-gateway", title: "AppBot MCP gateway", desc: "android phone mcp", steps: ["x"] },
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
console.log("ALL PASS: " + count + " skills gateway checks");
