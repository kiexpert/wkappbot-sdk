import assert from "node:assert/strict";
import { handleChat, interceptAsk, withAskTool, budget, looksSecret, ASK_TOOL, CHAT_NEURONS, DAY_NEURONS, MAX_OUTPUT_TOKENS } from "../src/qwen.js";

const store = new Map();
const storage = { get: async k => structuredClone(store.get(k)), put: async (k, v) => void store.set(k, structuredClone(v)) };
const now = 1_800_000_000_000;
const spend = (door, neurons) => budget(storage, door, neurons, now);
let ran = [], printed = [];
for (const name of ["log", "error", "warn", "info"]) { const real = console[name]; console[name] = (...a) => { printed.push(a.join(" ")); real(...a); }; }
const call = { id: "c1", type: "function", function: { name: "read", arguments: "{}" } };
const ai = { run: async (model, input) => { ran.push({ model, ...input }); return { choices: [{ index: 0, finish_reason: "tool_calls",
  message: { role: "assistant", content: null, tool_calls: [call] } }], usage: { prompt_tokens: 10, completion_tokens: 5, neurons: 100 } }; } };
const env = { AI: ai };
const deps = { authorize: async r => r.headers.get("authorization") === "Bearer owner-owner-owner-1", spend };
const owner = { authorization: "Bearer owner-owner-owner-1" };
const chat = (body, headers = owner, e = env) => handleChat(new Request("https://x/v1/chat/completions",
  { method: "POST", headers, body: typeof body === "string" ? body : JSON.stringify(body) }), e, deps);
const ok = { model: "myqwen", messages: [{ role: "user", content: "canary-7f3a" }], tools: [{ type: "function", function: { name: "read" } }] };
const code = async r => (await r.json()).error.code;
let count = 0;
async function test(name, fn) { store.clear(); ran = []; await fn(); count++; process.stdout.write("PASS " + name + "\n"); }

await test("signed out is refused before the model", async () => {
  for (const headers of [{}, { authorization: "Bearer someone-else-entirely-1" }]) assert.equal((await chat(ok, headers)).status, 401);
  const r = await interceptAsk(JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "ask_qwen", arguments: { prompt: "x" } } }),
    new Request("https://x/mcp"), env, deps);
  assert.equal(r.status, 401); assert.equal(ran.length, 0);
});
await test("tool calls come back in OpenAI shape, thinking off, output capped", async () => {
  const r = await chat({ ...ok, max_tokens: 5000, temperature: 0 }); assert.equal(r.status, 200);
  const body = await r.json();
  assert.equal(body.model, "myqwen"); assert.equal(body.object, "chat.completion");
  assert.equal(body.choices[0].finish_reason, "tool_calls"); assert.deepEqual(body.choices[0].message.tool_calls, [call]);
  assert.equal(body.usage.completion_tokens, 5);
  assert.equal(ran[0].max_completion_tokens, MAX_OUTPUT_TOKENS); assert.equal(ran[0].chat_template_kwargs.enable_thinking, false);
  assert.equal(ran[0].tools.length, 1);
});
await test("wrong model, streaming, bad body and token-shaped text are refused", async () => {
  assert.equal(await code(await chat({ ...ok, model: "other" })), "model_not_found");
  assert.equal(await code(await chat({ ...ok, stream: true })), "no-streaming");
  assert.equal(await code(await chat("nonsense")), "bad-request");
  const token = "ghp_" + "a".repeat(36);
  assert.equal(await code(await chat({ model: "myqwen", messages: [{ role: "tool", tool_call_id: "c1", content: "key " + token }] })), "secret-like-text");
  assert.ok(looksSecret("-----BEGIN RSA PRIVATE KEY-----")); assert.ok(!looksSecret("an ordinary sentence about keys"));
  assert.equal(ran.length, 0);
});
await test("chat stops at its share and /qa keeps the rest of the day", async () => {
  await spend("chat", CHAT_NEURONS);
  const r = await chat(ok); assert.equal(r.status, 429); assert.equal(await code(r), "daily-cap");
  assert.equal(ran.length, 0);
  assert.equal((await spend("qa", 0)).allowed, true);
  await spend("qa", DAY_NEURONS - CHAT_NEURONS);
  assert.equal((await spend("qa", 0)).allowed, false);
});
await test("spend is what the reply reports, or the price list", async () => {
  await chat(ok);
  assert.equal((await spend("chat", 0)).used.chat, 100);
  await chat(ok, owner, { AI: { run: async () => ({ choices: [], usage: { prompt_tokens: 1_000_000, completion_tokens: 0 } }) } });
  assert.equal(Math.round((await spend("chat", 0)).used.chat), 41009);
});
await test("a quota answer of the model is 429 quota, another failure is not", async () => {
  const boom = message => ({ AI: { run: async () => { throw Error(message); } } });
  let r = await chat(ok, owner, boom("you have used up your daily free allocation of 10,000 neurons"));
  assert.equal(r.status, 429); assert.equal(await code(r), "quota");
  r = await chat(ok, owner, boom("upstream broke")); assert.equal(r.status, 502); assert.equal(await code(r), "error");
});
await test("ask_qwen answers with its road, and the phone's tool list carries it, online or offline", async () => {
  const rpc = { jsonrpc: "2.0", id: 3, method: "tools/call", params: { name: "ask_qwen", arguments: { prompt: "why", context: "log" } } };
  const says = { AI: { run: async () => ({ choices: [{ message: { content: "because" } }], usage: { neurons: 1 } }) } };
  const r = await interceptAsk(JSON.stringify(rpc), new Request("https://x/mcp", { headers: owner }), says, deps);
  assert.match((await r.json()).result.content[0].text, /^because\n\n\[road: gateway, myqwen\]$/);
  const list = JSON.stringify({ jsonrpc: "2.0", id: 4, method: "tools/list" });
  const request = new Request("https://x/mcp", { headers: owner });
  const online = await withAskTool(list, Response.json({ jsonrpc: "2.0", id: 4, result: { tools: [{ name: "a11y_tree" }] } }), request, env, deps);
  assert.deepEqual((await online.json()).result.tools.map(t => t.name), ["a11y_tree", ASK_TOOL.name]);
  const offline = await withAskTool(list, Response.json({ error: "device_offline" }, { status: 503 }), request, env, deps);
  assert.deepEqual((await offline.json()).result.tools.map(t => t.name), [ASK_TOOL.name]);
  const stranger = await withAskTool(list, Response.json({ error: "device_offline" }, { status: 503 }), new Request("https://x/mcp"), env, deps);
  assert.equal(stranger.status, 503);
});
await test("nothing of a prompt or an answer is printed", async () => {
  await chat(ok); assert.ok(!printed.some(line => line.includes("canary-7f3a")));
});
process.stdout.write(`GATEWAY QWEN RESULT ${count}/${count}\n`);
