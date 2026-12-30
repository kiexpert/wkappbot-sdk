import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import gateway from "../src/index.js";
import { handleChat, interceptAsk, withAskTool, budget, looksSecret, ownerBearer, ASK_TOOL, CHAT_NEURONS, DAY_NEURONS, MAX_OUTPUT_TOKENS,
  RUNNER_AUDIENCE, RUNNER_NEURONS, RUNNER_MAX_BYTES } from "../src/qwen.js";

const store = new Map();
const storage = { get: async k => structuredClone(store.get(k)), put: async (k, v) => void store.set(k, structuredClone(v)) };
const now = 1_800_000_000_000;
const spend = (door, neurons, reserve) => budget(storage, door, neurons, now, reserve);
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
const rsa = () => crypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048,
  publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
const pair = await rsa(), other = await rsa();
const jwk = { ...(await crypto.subtle.exportKey("jwk", pair.publicKey)), kid: "k1" };
const b64 = value => Buffer.from(value).toString("base64url");
async function runnerToken(change = {}, key = pair.privateKey) {
  const claims = { iss: "https://token.actions.githubusercontent.com", aud: RUNNER_AUDIENCE, exp: now / 1000 + 300,
    repository: "octo/listed", ref: "refs/heads/main", event_name: "push", ...change };
  const head = b64(JSON.stringify({ alg: "RS256", kid: "k1" })) + "." + b64(JSON.stringify(claims));
  return head + "." + b64(Buffer.from(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(head))));
}
const open = { AI: ai, QWEN_RUNNER_REPOS: "octo/listed, octo/second" };
const asRunner = async (token, e = open, body = ok) => handleChat(new Request("https://x/v1/chat/completions",
  { method: "POST", headers: { authorization: "Bearer " + token }, body: JSON.stringify(body) }), e,
  { ...deps, keys: async () => [jwk], now: () => now });
await test("runner: a listed repository on main is answered and pays from the runner share only", async () => {
  for (const event_name of ["push", "schedule", "workflow_dispatch"])
    assert.equal((await asRunner(await runnerToken({ event_name }))).status, 200, event_name);
  assert.equal((await asRunner(await runnerToken({ repository: "octo/second" }))).status, 200);
  const { used } = await spend("chat", 0);
  assert.equal(Math.round(used.runner), 400); assert.equal(used.chat, 0);
});
await test("runner: every other token is refused before the model, and the phone is not asked", async () => {
  const cases = [["audience", await runnerToken({ aud: "wkappbot-qa" })], ["repository", await runnerToken({ repository: "octo/other" })],
    ["ref", await runnerToken({ ref: "refs/heads/dev" })], ["event", await runnerToken({ event_name: "pull_request" })],
    ["event", await runnerToken({ event_name: "pull_request_target" })],
    ["event", await runnerToken({ event_name: "workflow_run" })], ["expired", await runnerToken({ exp: now / 1000 - 1 })],
    ["signature", await runnerToken({}, other.privateKey)]];
  for (const [stage, token] of cases) {
    const r = await asRunner(token); assert.equal(r.status, 401, stage);
    assert.ok(r.headers.get("www-authenticate").endsWith('error_description="runner token refused: ' + stage + '"'), stage);
  }
  for (const list of [undefined, "", "none"])
    assert.equal((await asRunner(await runnerToken(), { AI: ai, QWEN_RUNNER_REPOS: list })).status, 401);
  assert.equal(ran.length, 0);
});
await test("runner: its share ends without touching the owner's or the red check's", async () => {
  await spend("runner", RUNNER_NEURONS - 10);
  const r = await asRunner(await runnerToken()); assert.equal(r.status, 429); assert.equal(await code(r), "daily-cap");
  assert.equal(ran.length, 0);
  assert.equal((await chat(ok)).status, 200); assert.equal((await spend("qa", 0)).allowed, true);
});
await test("runner: parallel calls are reserved first, and a large request is refused", async () => {
  const slow = { ...open, AI: { run: async () => { await new Promise(done => setTimeout(done, 50));
    return { choices: [], usage: { neurons: 1 } }; } } };
  // The test store is not the Durable Object's lock, so the calls start one tick apart.
  const token = await runnerToken(), calls = [];
  for (let i = 0; i < 6; i++) { calls.push(asRunner(token, slow)); await new Promise(done => setTimeout(done, 5)); }
  const statuses = (await Promise.all(calls)).map(r => r.status);
  assert.ok(statuses.includes(200) && statuses.includes(429), statuses.join());
  const big = { ...ok, messages: [{ role: "user", content: "x".repeat(RUNNER_MAX_BYTES) }] };
  assert.equal((await asRunner(token, open, big)).status, 413);
  assert.equal((await chat(big)).status, 200);
});
const runnerKey = "k".repeat(48);
const keyed = { AI: ai, QWEN_RUNNER_KEY_SHA256: createHash("sha256").update(runnerKey).digest("hex") };
await test("runner key: the chat door answers it from the runner share", async () => {
  assert.equal((await chat(ok, { authorization: "Bearer " + runnerKey }, keyed)).status, 200);
  const { used } = await spend("chat", 0);
  assert.equal(used.runner, 100); assert.equal(used.chat, 0);
});
await test("runner key: a wrong key, or no usable hash in the Worker, is refused", async () => {
  assert.equal((await chat(ok, { authorization: "Bearer " + "x".repeat(48) }, keyed)).status, 401);
  for (const hash of [undefined, "", "none", "abc"])
    assert.equal((await chat(ok, { authorization: "Bearer " + runnerKey }, { AI: ai, QWEN_RUNNER_KEY_SHA256: hash })).status, 401);
  assert.equal(ran.length, 0);
});
await test("runner key: /mcp and every other path refuse it before the phone is touched", async () => {
  let touched = 0;
  const DEVICE = { idFromName: () => 1, get: () => ({ fetch: async () => { touched++; return new Response("", { status: 503 }); } }) };
  const e = { ...keyed, DEVICE, DEVICE_KEY: "a".repeat(64) };
  const tool = JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "a11y_tree", arguments: {} } });
  for (const [path, method, scheme] of [["/mcp", "POST", "Bearer "], ["/mcp", "POST", "bearer  "], ["/mcp", "GET", "Bearer "],
    ["/mcp", "DELETE", "Bearer "], ["/mcp/events", "GET", "Bearer "], ["/token", "POST", "Bearer "], ["/qa", "POST", "Bearer "]]) {
    const r = await gateway.fetch(new Request("https://wkappbot-mcp.kiexpert.workers.dev" + path,
      { method, headers: { authorization: scheme + runnerKey }, body: method === "POST" ? tool : undefined }), e);
    assert.equal(r.status, 401, method + " " + path);
  }
  assert.equal(touched, 0); assert.equal(ran.length, 0);
});
await test("runner: a call with no reply gives its reservation back, a reply without usage keeps it", async () => {
  const token = await runnerToken();
  const big = { ...ok, messages: [{ role: "user", content: "x".repeat(14_000) }] };
  let throws = 1;
  const flaky = { ...open, AI: { run: async () => { if (throws--) throw Error("upstream broke");
    return { choices: [], usage: { neurons: 1 } }; } } };
  assert.equal((await asRunner(token, flaky, big)).status, 502);
  assert.equal(Math.round((await spend("chat", 0)).used.runner), 0);
  assert.equal((await asRunner(token, flaky, big)).status, 200);
  store.clear();
  assert.equal((await asRunner(token, { ...open, AI: { run: async () => ({ choices: [] }) } }, big)).status, 200);
  assert.ok((await spend("chat", 0)).used.runner > 700);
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
