// R1 gateway half: one versioned required-skill list, and receipts for skill calls the gateway answers itself.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import gateway from "../src/index.js";
import { requiredList, resetRequiredCache, receiptFrame } from "../src/required-skills.js";
import { skillReceiptTarget, resetSkillCache } from "../src/skills.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
let onLoad = { id: "on-load", title: "on-load", desc: "d", steps: ["one", "two"] };
const path = "skills/wkappbot-workflow/on-load.skill.json";
globalThis.fetch = async (u) => {
  u = String(u);
  if (u.startsWith("https://api.github.com/")) return Response.json({ tree: [{ path, type: "blob" }] });
  if (u.endsWith("/" + path)) return new Response(JSON.stringify(onLoad));
  return new Response("nope", { status: 404 });
};
const sent = []; // frames the DO would push to the phone
const stub = { fetch: async (uri, init) => {
  const p = new URL(String(uri.url || uri)).pathname;
  if (p === "/receipt") { sent.push(JSON.parse(init.body)); return Response.json({ sent: true }); }
  if (p === "/forward") return Response.json({ jsonrpc: "2.0", id: 1, result: { forwardedToPhone: true } });
  if (p === "/relay-kv") return Response.json({ value: null });
  if (p === "/status") return Response.json({ online: true });
  throw new Error("unexpected DO path " + p);
} };
const env = { DEVICE_KEY: "a".repeat(64), DEVICE: { idFromName: n => n, get: () => stub } };
const SESSION = "1".repeat(32);
const cli = args => JSON.stringify({ jsonrpc: "2.0", id: 5, method: "tools/call", params: { name: "wkappbot_cli", arguments: { args } } });
const mcp = (body, session = SESSION) => gateway.fetch(new Request(BASE + "/mcp", { method: "POST", body, headers: {
  authorization: "Bearer phone-token", "content-type": "application/json", ...(session ? { "mcp-session-id": session } : {}) } }), env);

let ok = 0, total = 0;
async function test(name, fn) { total++; await fn(); ok++; console.log("PASS " + name); }

await test("GET /skills/required is public, no-store, and carries one version with id+hash per skill", async () => {
  resetRequiredCache(); resetSkillCache();
  const r = await gateway.fetch(new Request(BASE + "/skills/required"), env);
  assert.equal(r.status, 200); assert.equal(r.headers.get("cache-control"), "no-store");
  const l = await r.json();
  assert.match(l.version, /^[0-9a-f]{12}$/); assert.equal(l.skills.length, 1);
  assert.equal(l.skills[0].id, "on-load"); assert.match(l.skills[0].hash, /^[0-9a-f]{64}$/);
  assert.equal((await gateway.fetch(new Request(BASE + "/skills/required", { method: "POST", body: "{}" }), env)).status, 405);
});
await test("changing the skill's content changes hash and list version", async () => {
  resetRequiredCache(); const a = await requiredList(env);
  onLoad = { ...onLoad, steps: ["one", "two", "three"] }; resetRequiredCache();
  const b = await requiredList(env);
  assert.notEqual(a.version, b.version); assert.notEqual(a.skills[0].hash, b.skills[0].hash);
});
await test("skill read answered by the gateway sends the phone a read receipt for that session", async () => {
  resetRequiredCache(); sent.length = 0;
  const r = await mcp(cli("skill read on-load"));
  assert.equal((await r.json()).result.isError, false);
  assert.equal(sent.length, 1);
  const list = await requiredList(env);
  assert.deepEqual(sent[0], { type: "gate_receipt", session: SESSION, kind: "read", skill: "on-load", hash: list.skills[0].hash, list_version: list.version });
});
await test("skill search sends a search receipt with the word count; --flags do not count", async () => {
  sent.length = 0;
  await mcp(cli("skill search on load briefing --json"));
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, kind: "search", words: 3 }]);
});
const parity = readFileSync(new URL("../../app/src/test/resources/intent-search-parity.tsv", import.meta.url), "utf8")
  .trimEnd().split("\n").map(line => line.split("\t"));
await test("canonical four-chain counting matches shared Android fixtures", () => {
  for (const [expected, query] of parity) {
    assert.deepEqual(skillReceiptTarget(cli(["skill", "search", query])), { kind: "search", words: Number(expected) }, query);
  }
});
await test("one unmodified four-chain query sends a valid count only to its authenticated session", async () => {
  sent.length = 0;
  const [expected, token] = parity[0];
  const result = await mcp(cli(["skill", "search", token]));
  assert.equal((await result.json()).result.isError, false);
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, kind: "search", words: Number(expected) }]);
  sent.length = 0;
  const rendered = await mcp(cli(["skill", "search", token, "--keep", "layout"]));
  assert.equal((await rendered.json()).result.isError, false);
  assert.deepEqual(sent, [{ type: "gate_receipt", session: SESSION, kind: "search", words: Number(expected) }]);
  sent.length = 0;
  assert.deepEqual(skillReceiptTarget(cli(["skill", "search", "open", "settings", "--keep", "layout"])), { kind: "search", words: 2 });
  await mcp(cli(["skill", "search", token]), "not-a-session");
  assert.deepEqual(sent, []);
});
await test("no receipt for: a failed read, a non-required skill, a call without a session, skill list, or a phone-routed call", async () => {
  sent.length = 0;
  await mcp(cli("skill read does-not-exist"));
  await mcp(cli("skill read wkedit"));
  await mcp(cli("skill read on-load"), "");
  await mcp(cli("skill list"));
  await mcp(cli("a11y tree"));
  assert.deepEqual(sent, []);
});
await test("a malformed session id never becomes a receipt", async () => {
  assert.equal(await receiptFrame(env, "not-a-session", { kind: "read", id: "on-load" }), null);
  assert.equal(skillReceiptTarget("not json"), null);
  assert.deepEqual(skillReceiptTarget(cli(["skill", "read", "on-load"])), { kind: "read", id: "on-load" });
});
console.log("GATEWAY REQUIRED RESULT " + ok + "/" + total);
assert.equal(ok, total);
