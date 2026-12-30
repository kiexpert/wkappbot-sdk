import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import gateway from "../src/index.js";
import { PUBLIC_HELP, PUBLIC_INSTRUCTIONS, unauthorizedResponse } from "../src/public-help.js";
import { challenge } from "../src/qwen.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE_CHALLENGE = 'Bearer resource_metadata="' + BASE + '/.well-known/oauth-protected-resource", scope="appbot:control"';
let forwarded = 0;
const env = { DEVICE_KEY: "a".repeat(64), DEVICE: { idFromName: () => 1, get: () => ({ fetch: async url => {
  if (String(url).includes("relay-kv")) return Response.json({ value: null });
  if (String(url).includes("forward")) forwarded++;
  return new Response("", { status: 401, headers: { "www-authenticate": PHONE_CHALLENGE, "content-length": "0" } });
} }) } };
const call = (path, init, e = env) => gateway.fetch(new Request(BASE + path, init), e);
const door = async (method, params) => (await call("/skills/mcp", { method: "POST",
  body: JSON.stringify({ jsonrpc: "2.0", id: 1, method, params }) })).json();
const mcp = (authorization, body = { jsonrpc: "2.0", id: 1, method: "tools/list" }) =>
  call("/mcp", { method: "POST", headers: authorization ? { authorization } : {}, body: JSON.stringify(body) });
let count = 0;
async function test(name, fn) { forwarded = 0; await fn(); count++; console.log("PASS " + name); }
const help401 = async r => {
  assert.equal(r.status, 401); assert.equal(r.headers.get("content-type"), "application/json");
  assert.equal(r.headers.get("content-length"), null);
  const body = await r.json();
  assert.equal(body.error, "unauthorized"); assert.equal(body.help, BASE + "/"); assert.ok(body.message);
  return r.headers.get("www-authenticate");
};

await test("GET / answers the help as plain text, phone or no phone", async () => {
  for (const e of [env, {}]) {
    const r = await call("/", {}, e);
    assert.equal(r.status, 200); assert.equal(r.headers.get("content-type"), "text/plain; charset=utf-8");
    assert.equal(r.headers.get("cache-control"), "no-store"); assert.equal(await r.text(), PUBLIC_HELP);
  }
  assert.equal(forwarded, 0);
});
await test("initialize carries the instructions and ['help'] answers the help", async () => {
  assert.equal((await door("initialize", {})).result.instructions, PUBLIC_INSTRUCTIONS);
  assert.ok(PUBLIC_INSTRUCTIONS.length < 300 && PUBLIC_INSTRUCTIONS.includes('["help"]'));
  for (const args of [["help"], "help"]) {
    const { result } = await door("tools/call", { name: "wkappbot_cli", arguments: { args } });
    assert.equal(result.isError, false); assert.equal(result.content[0].text, PUBLIC_HELP);
  }
  const other = await door("tools/call", { name: "wkappbot_cli", arguments: { args: ["help", "a11y"] } });
  assert.equal(other.result.isError, true);
});
await test("a phone tool stays refused on the public door", async () => {
  const { result } = await door("tools/call", { name: "wkappbot_cli", arguments: { args: ["a11y", "tree"] } });
  assert.equal(result.isError, true);
  assert.ok((await door("tools/call", { name: "a11y_tree", arguments: {} })).error);
  assert.equal(forwarded, 0);
});
await test("401 of /mcp names the help; the challenge is as before", async () => {
  assert.equal(await help401(await mcp("")), PHONE_CHALLENGE);
  assert.equal(await help401(await mcp("Bearer " + "z".repeat(40))), challenge("phone refused"));
  assert.equal(await help401(await mcp("Bearer rly_at_" + "a".repeat(64))), challenge("unknown or expired relay grant"));
  const ask = { jsonrpc: "2.0", id: 2, method: "tools/call", params: { name: "ask_qwen", arguments: { prompt: "x" } } };
  assert.equal(await help401(await mcp("Bearer " + "z".repeat(40), ask)), challenge("phone refused"));
  const kept = unauthorizedResponse({ "x-kept": "1", "content-length": "9" }, false, challenge);
  assert.equal(kept.headers.get("x-kept"), "1"); assert.equal(kept.headers.get("content-length"), null);
});
await test("the text is small, ASCII and gives nothing away", () => {
  const lines = PUBLIC_HELP.trimEnd().split("\n");
  assert.ok(lines.length <= 24 && lines.every(l => l.length <= 80));
  for (const text of [PUBLIC_HELP, PUBLIC_INSTRUCTIONS]) {
    assert.match(text, /^[\x0a\x20-\x7e]*$/);
    assert.doesNotMatch(text, /[0-9a-f]{24}|online|offline|kiexpert\/|personal|\.internal|trycloudflare|key|token|secret|@/i);
  }
});
await test("the help text lives in public-help.js only", () => {
  const src = new URL("../src/", import.meta.url);
  const holders = readdirSync(src).filter(f => readFileSync(new URL(f, src), "utf8").includes("wkappbot gateway - public help"));
  assert.deepEqual(holders, ["public-help.js"]);
});
console.log(`GATEWAY PUBLIC-HELP RESULT ${count}/${count}`);
