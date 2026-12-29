import assert from "node:assert/strict";
import { handleQa, refusal, countCall, DAILY_CALLS, QA_AUDIENCE, QA_REF, QA_REPOSITORY, QA_WORKFLOW } from "../src/qa.js";

const pair = await crypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048,
  publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
const other = await crypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048,
  publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
const jwk = { ...(await crypto.subtle.exportKey("jwk", pair.publicKey)), kid: "k1" };
const now = 1_800_000_000_000;
const b64 = value => Buffer.from(value).toString("base64url");
async function token(change = {}, key = pair.privateKey, header = { alg: "RS256", kid: "k1" }) {
  const claims = { iss: "https://token.actions.githubusercontent.com", aud: QA_AUDIENCE, exp: now / 1000 + 300,
    nbf: now / 1000 - 10, repository: QA_REPOSITORY, ref: QA_REF, job_workflow_ref: QA_WORKFLOW, ...change };
  const head = b64(JSON.stringify(header)) + "." + b64(JSON.stringify(claims));
  return head + "." + b64(Buffer.from(await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(head))));
}
const store = new Map();
const storage = { get: async k => store.get(k), put: async (k, v) => void store.set(k, v) };
const deps = { keys: async () => [jwk], now: () => now, count: () => countCall(storage, now) };
let ran = 0, asked;
const env = { AI: { run: async (model, input) => { ran++; asked = { model, ...input };
  return { choices: [{ message: { content: "STEP: s\nCAUSE: c\nFILE: f" } }], usage: { total_tokens: 9 } }; } } };
async function call({ tok, body = { step: "s", log: "boom" }, e = env, d = deps } = {}) {
  const headers = tok === null ? {} : { authorization: "Bearer " + (tok ?? await token()) };
  return handleQa(new Request("https://x/qa", { method: "POST", headers, body: typeof body === "string" ? body : JSON.stringify(body) }), e, d);
}
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }

await test("the triage workflow's own token gets an answer", async () => {
  const r = await call(); assert.equal(r.status, 200);
  assert.equal((await r.json()).text, "STEP: s\nCAUSE: c\nFILE: f");
  assert.equal(asked.model, "@cf/qwen/qwen3.8-27b");
  assert.equal(asked.chat_template_kwargs.enable_thinking, false);
  assert.equal(asked.max_completion_tokens, 220);
});
await test("strangers, wrong ref, wrong workflow, wrong audience, expired and bad signature are refused before the model", async () => {
  const before = ran;
  const cases = [["missing", null], ["format", "a.b"], ["signature", await token({}, other.privateKey)],
    ["issuer", await token({ iss: "https://evil.example" })], ["audience", await token({ aud: "other" })],
    ["expired", await token({ exp: now / 1000 - 1 })], ["not-yet-valid", await token({ nbf: now / 1000 + 600 })],
    ["repository", await token({ repository: "someone/else" })], ["ref", await token({ ref: "refs/pull/1/merge" })],
    ["workflow", await token({ job_workflow_ref: QA_REPOSITORY + "/.github/workflows/other.yml@" + QA_REF })],
    ["workflow", await token({ job_workflow_ref: undefined })],
    ["algorithm", await token({}, pair.privateKey, { alg: "none", kid: "k1" })],
    ["key", await token({}, pair.privateKey, { alg: "RS256", kid: "k9" })]];
  for (const [stage, tok] of cases) {
    const r = await call({ tok }); assert.equal(r.status, 401, stage); assert.equal((await r.json()).stage, stage);
  }
  assert.equal(ran, before);
});
await test("no key list means refusal, never an unsigned call", async () => {
  assert.equal(await refusal(await token(), { keys: async () => { throw Error("down"); }, now: () => now }), "keys");
});
await test("size caps", async () => {
  assert.equal((await call({ body: { step: "s", log: "x".repeat(10001) } })).status, 413);
  assert.equal((await call({ body: { step: "s".repeat(201), log: "x" } })).status, 413);
  assert.equal((await call({ body: "{" + " ".repeat(25000) })).status, 413);
  assert.equal((await call({ body: "not json" })).status, 400);
});
await test("daily cap stops the model, and a new day starts again", async () => {
  store.clear(); const before = ran;
  for (let i = 0; i < DAILY_CALLS; i++) assert.equal((await call()).status, 200);
  const r = await call(); assert.equal(r.status, 429); assert.equal((await r.json()).reason, "daily-cap");
  assert.equal(ran - before, DAILY_CALLS);
  assert.equal((await countCall(storage, now + 86_400_000)).allowed, true);
});
await test("quota, error and no binding answer a reason the caller falls back on", async () => {
  store.clear();
  for (const [message, status, reason] of [["you have used up your daily free allocation of 10,000 neurons", 429, "quota"],
    ["upstream broke", 502, "error"]]) {
    const r = await call({ e: { AI: { run: async () => { throw Error(message); } } } });
    assert.equal(r.status, status); assert.equal((await r.json()).reason, reason);
  }
  const off = await call({ e: {} }); assert.equal(off.status, 503); assert.equal((await off.json()).reason, "off");
});
console.log(`GATEWAY QA RESULT ${count}/${count}`);
