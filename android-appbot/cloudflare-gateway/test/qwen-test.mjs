import assert from "node:assert/strict";
import { handleChat, interceptAsk, withAskTool, budget, looksSecret, ownerBearer, ASK_TOOL, CHAT_NEURONS, DAY_NEURONS, MAX_OUTPUT_TOKENS } from "../src/qwen.js";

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
const deps = { authorize: async r => r.headers.get("authorization") === "Bearer owner-owner-owner-1" ? { ok: true }
  : { ok: false, why: r.headers.get("authorization") ? "phone refused" : "" }, spend };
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
  assert.ok(!(await chat(ok, {})).headers.get("www-authenticate").includes("error="));
  const refused = (await chat(ok, { authorization: "Bearer someone-else-entirely-1" })).headers.get("www-authenticate");
  assert.match(refused, /error="invalid_token", error_description="phone refused"$/);
  assert.ok(!refused.includes("someone-else"));
});
await test("the real owner check names why, and holds a relay grant without the phone", async () => {
  const forwarded = status => ({ DEVICE: { idFromName: () => 1, get: () => ({ fetch: async url =>
    String(url).includes("relay-kv") ? Response.json({ value: null }) : new Response("", { status }) }) } });
  const ask = (header, status) => ownerBearer(new Request("https://x", { headers: header ? { authorization: header } : {} }), forwarded(status));
  assert.deepEqual(await ask(null, 200), { ok: false, why: "" });
  assert.deepEqual(await ask("Bearer " + "a".repeat(40), 200), { ok: true });
  assert.deepEqual(await ask("Bearer " + "a".repeat(40), 401), { ok: false, why: "phone refused" });
  assert.deepEqual(await ask("Bearer " + "a".repeat(40), 503), { ok: false, why: "phone offline" });
  assert.deepEqual(await ask("Bearer rly_at_" + "a".repeat(64), 200), { ok: false, why: "unknown or expired relay grant" });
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
await test("wrong model, bad body and token-shaped text are refused", async () => {
  assert.equal(await code(await chat({ ...ok, model: "other" })), "model_not_found");
  assert.equal(await code(await chat("nonsense")), "bad-request");
  const token = "ghp_" + "a".repeat(36);
  assert.equal(await code(await chat({ model: "myqwen", messages: [{ role: "tool", tool_call_id: "c1", content: "key " + token }] })), "secret-like-text");
  assert.ok(looksSecret("-----BEGIN RSA PRIVATE KEY-----")); assert.ok(!looksSecret("an ordinary sentence about keys"));
  assert.equal(ran.length, 0);
});
const sse = async r => {
  assert.equal(r.headers.get("content-type"), "text/event-stream");
  const lines = (await r.text()).split("\n\n").filter(Boolean).map(l => l.replace(/^data: /, ""));
  assert.equal(lines.pop(), "[DONE]");
  return lines.map(JSON.parse);
};
await test("stream: tool calls arrive as OpenAI deltas with their finish reason, spend counted once", async () => {
  const events = await sse(await chat({ ...ok, stream: true, stream_options: { include_usage: true } }));
  assert.ok(events.every(e => e.object === "chat.completion.chunk" && e.model === "myqwen"));
  assert.deepEqual(events[0].choices[0].delta, { role: "assistant" });
  assert.deepEqual(events[1].choices[0].delta.tool_calls, [{ index: 0, ...call }]);
  assert.equal(events[2].choices[0].finish_reason, "tool_calls");
  assert.deepEqual(events[3].choices, []); assert.equal(events[3].usage.completion_tokens, 5);
  assert.equal((await spend("chat", 0)).used.chat, 100);
});
await test("stream: text comes whole in pieces, never splitting a character; no usage unless asked", async () => {
  const long = "가😀".repeat(100);
  const events = await sse(await chat({ ...ok, stream: true }, owner,
    { AI: { run: async () => ({ choices: [{ message: { content: long }, finish_reason: "stop" }], usage: { neurons: 1 } }) } }));
  const pieces = events.map(e => e.choices[0].delta.content).filter(Boolean);
  assert.ok(pieces.length > 1); assert.equal(pieces.join(""), long);
  assert.ok(pieces.every(p => p.isWellFormed()));
  assert.equal(events.at(-1).choices[0].finish_reason, "stop"); assert.ok(events.every(e => e.usage === undefined));
});
await test("stream: a refusal or a used-up share is plain JSON with its status, not a stream", async () => {
  assert.equal((await chat({ ...ok, stream: true }, {})).status, 401);
  await spend("chat", CHAT_NEURONS);
  const r = await chat({ ...ok, stream: true }); assert.equal(r.status, 429); assert.equal(await code(r), "daily-cap");
});
await test("stream: an empty choices list still finishes, and a call's own index does not move it", async () => {
  const reply = choices => ({ AI: { run: async () => ({ choices, usage: { neurons: 1 } }) } });
  const empty = await sse(await chat({ ...ok, stream: true }, owner, reply([])));
  assert.deepEqual(empty.at(-1).choices, [{ index: 0, delta: {}, finish_reason: "stop" }]);
  const events = await sse(await chat({ ...ok, stream: true }, owner,
    reply([{ message: { content: null, tool_calls: [{ ...call, index: 7 }] } }])));
  assert.equal(events[1].choices[0].delta.tool_calls[0].index, 0);
  assert.equal(events.at(-1).choices[0].finish_reason, "tool_calls");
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
await test("a prompt too long is not taken for a spent quota", async () => {
  const boom = message => ({ AI: { run: async () => { throw Error(message); } } });
  const r = await chat(ok, owner, boom("8007: exceeds the context window limit"));
  assert.equal(r.status, 400); assert.equal(await code(r), "context_length_exceeded");
  assert.equal(await code(await chat(ok, owner, boom("rate limit of the upstream"))), "error");
  assert.equal(await code(await chat(ok, owner, boom("3040: capacity temporarily exceeded"))), "quota");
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
await test("ask_qwen says when the answer was cut, and only then", async () => {
  const rpc = { jsonrpc: "2.0", id: 5, method: "tools/call", params: { name: "ask_qwen", arguments: { prompt: "why" } } };
  const ask = async finish_reason => (await (await interceptAsk(JSON.stringify(rpc), new Request("https://x/mcp", { headers: owner }),
    { AI: { run: async () => ({ choices: [{ message: { content: "half" }, finish_reason }], usage: { neurons: 1 } }) } }, deps)).json())
    .result.content[0].text;
  assert.equal(await ask("length"), "half\n\n[the answer was cut at the 800-token limit]\n\n[road: gateway, myqwen]");
  assert.equal(await ask("stop"), "half\n\n[road: gateway, myqwen]");
});
await test("nothing of a prompt or an answer is printed", async () => {
  await chat(ok); assert.ok(!printed.some(line => line.includes("canary-7f3a")));
});
process.stdout.write(`GATEWAY QWEN RESULT ${count}/${count}\n`);
