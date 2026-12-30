import assert from "node:assert/strict";
import gateway from "../src/index.js";
import { unseal } from "../src/auth-vault.js";
import { DeviceConnection } from "../src/device-connection.js";
import { handleSettings, settingsStore, secretContext, MAX_VALUE, MAX_NAMES, MAX_BODY } from "../src/settings.js";

const data = new Map();
const storage = { get: async k => structuredClone(data.get(k)), put: async (k, v) => void data.set(k, structuredClone(v)) };
const storeKey = "s".repeat(40);
const printed = [];
for (const name of ["log", "error", "warn", "info"]) { const real = console[name]; console[name] = (...a) => { printed.push(a.join(" ")); real(...a); }; }
const owner = { authorization: "Bearer owner-owner-owner-1" };
async function call(path, { method = "GET", value, headers = owner, env = { SECRET_STORE_KEY: storeKey } } = {}) {
  const r = await handleSettings(new Request("https://x" + path, { method, headers,
    body: value === undefined ? undefined : JSON.stringify({ value }) }), env, {
    authorize: async q => ({ ok: q.headers.get("authorization") === owner.authorization, why: "phone refused" }),
    store: op => settingsStore(storage, op, env) });
  const text = await r.text();
  return { status: r.status, text, body: text.startsWith("{") ? JSON.parse(text) : null };
}
const put = (path, value, more) => call(path, { method: "PUT", value, ...more });
let count = 0;
async function test(name, fn) { data.clear(); await fn(); count++; process.stdout.write("PASS " + name + "\n"); }

await test("settings: set, get, list and delete", async () => {
  assert.equal((await put("/settings/CHAT_URL", "https://example.invalid/v1")).status, 200);
  assert.equal((await call("/settings/CHAT_URL")).body.value, "https://example.invalid/v1");
  assert.deepEqual(Object.keys((await call("/settings")).body.settings), ["CHAT_URL"]);
  assert.equal((await call("/settings/CHAT_URL", { method: "DELETE" })).status, 200);
  assert.equal((await call("/settings/CHAT_URL")).status, 404);
});
await test("settings: a secret-looking name or value is refused and not kept", async () => {
  for (const name of ["API_KEY", "GH_TOKEN", "DB_PASSWORD", "LOGIN_PIN", "GH_PAT", "SESSION_COOKIE"])
    assert.equal((await put("/settings/" + name, "x")).body.reason, "looks-secret", name);
  assert.equal((await put("/settings/NOTE", "ghp_" + "a".repeat(36))).body.reason, "looks-secret");
  assert.equal((await put("/settings/SPINNER_MODE", "on")).status, 200);
  assert.equal(Object.keys((await call("/settings")).body.settings).join(), "SPINNER_MODE");
});
await test("secrets: sealed at rest, bound to the name, and never handed out", async () => {
  assert.equal((await put("/secrets/GH_TOKEN", "canary-value-91c")).status, 200);
  const kept = data.get("settings:secrets").GH_TOKEN;
  assert.ok(!JSON.stringify([...data]).includes("canary-value-91c"));
  assert.equal(await unseal(storeKey, secretContext("GH_TOKEN"), kept.box), "canary-value-91c");
  await assert.rejects(unseal(storeKey, secretContext("OTHER"), kept.box));
  const list = await call("/secrets");
  assert.deepEqual(list.body.secrets, [{ name: "GH_TOKEN", at: kept.at }]);
  const one = await call("/secrets/GH_TOKEN");
  assert.equal(one.status, 405); assert.equal(one.body.reason, "no-reader");
  for (const answer of [list, one, await call("/settings-log"), await call("/settings")])
    assert.ok(!answer.text.includes("canary-value-91c") && !answer.text.includes(kept.box.ciphertext));
  assert.equal((await call("/secrets/GH_TOKEN", { method: "DELETE" })).status, 200);
  assert.deepEqual((await call("/secrets")).body.secrets, []);
});
await test("secrets: without a sealing key nothing is kept", async () => {
  for (const env of [{}, { SECRET_STORE_KEY: "short" }])
    assert.equal((await put("/secrets/GH_TOKEN", "v", { env })).status, 503);
  assert.equal(data.has("settings:secrets"), false);
});
await test("bad names, methods and sizes are refused", async () => {
  for (const path of ["/settings/lower", "/settings/A-B", "/settings/", "/settings"]) assert.equal((await put(path, "v")).status, 400, path);
  assert.equal((await put("/settings/BIG", "x".repeat(MAX_VALUE + 1))).status, 400);
  assert.equal((await call("/settings-log", { method: "DELETE" })).status, 405);
  assert.equal((await call("/settings/A", { method: "POST" })).status, 405);
  data.set("settings:settings", Object.fromEntries(Array.from({ length: MAX_NAMES }, (_, i) => ["N" + i, { value: "v" }])));
  assert.equal((await put("/settings/ONE_MORE", "v")).status, 409);
});
await test("a value is limited in bytes, so a full area still fits in one stored entry", async () => {
  for (const path of ["/settings/BIG", "/secrets/BIG"]) assert.equal((await put(path, "한".repeat(4096))).status, 400, path);
  assert.equal(data.has("settings:settings") || data.has("settings:secrets"), false);
  assert.equal((await put("/settings/FITS", "한".repeat(Math.floor(MAX_VALUE / 3)))).status, 200);
});
await test("the log names who, what and when, never a value", async () => {
  await put("/settings/MODE", "canary-value-91c"); await put("/secrets/GH_TOKEN", "canary-value-91c"); await call("/settings/MODE");
  const log = (await call("/settings-log")).body.log;
  assert.deepEqual(log.map(e => e.action + " " + e.name), ["settings set MODE", "secrets set GH_TOKEN", "settings read MODE"]);
  assert.ok(log.every(e => /^[0-9a-f]{8}$/.test(e.who) && !Number.isNaN(Date.parse(e.at))));
  assert.ok(!JSON.stringify(log).includes("canary") && !JSON.stringify(log).includes("owner-owner"));
});
await test("signed out, a stranger and a bearer the phone refuses never reach the store", async () => {
  for (const headers of [{}, { authorization: "Bearer someone-else-entirely-1" }]) {
    assert.equal((await call("/settings", { headers })).status, 401);
    assert.equal((await put("/secrets/A", "v", { headers })).status, 401);
  }
  const asked = [];
  const env = { SECRET_STORE_KEY: storeKey,
    DEVICE: { idFromName: () => 1, get: () => ({ fetch: async url => { asked.push(String(url)); return new Response("", { status: 401 }); } }) } };
  for (const path of ["/settings", "/settings/A", "/secrets", "/secrets/A", "/settings-log"])
    for (const method of ["GET", "PUT", "DELETE"]) {
      const r = await gateway.fetch(new Request("https://wkappbot-mcp.kiexpert.workers.dev" + path,
        { method, headers: { authorization: "Bearer " + "k".repeat(48) } }), env);
      assert.equal(r.status, 401, method + " " + path);
    }
  assert.ok(asked.every(url => !url.endsWith("/settings-store")), "the store was asked");
  assert.equal(data.size, 0);
});
await test("the object seals with the Worker's key on its own route", async () => {
  const object = new DeviceConnection({ storage, blockConcurrencyWhile: fn => fn() }, { SECRET_STORE_KEY: storeKey });
  const r = await object.fetch(new Request("https://device.internal/settings-store", { method: "POST",
    body: JSON.stringify({ area: "secrets", method: "PUT", name: "GH_TOKEN", value: "v", who: "w", now: 1 }) }));
  assert.equal(r.status, 200);
  assert.equal(await unseal(storeKey, secretContext("GH_TOKEN"), data.get("settings:secrets").GH_TOKEN.box), "v");
});
await test("a relay grant shares plain settings but may not change a sealed secret", async () => {
  await put("/secrets/GH_TOKEN", "phone-set");
  const before = JSON.stringify([...data]);
  const grant = { authorization: "Bearer rly_at_" + "a".repeat(64) };
  const relay = async (path, method, value) => {
    const env = { SECRET_STORE_KEY: storeKey };
    const r = await handleSettings(new Request("https://x" + path, { method, headers: grant,
      body: value === undefined ? undefined : JSON.stringify({ value }) }), env,
      { authorize: async () => ({ ok: true }), store: op => settingsStore(storage, op, env) });
    return r.status;
  };
  assert.equal(await relay("/secrets/GH_TOKEN", "PUT", "overwritten"), 401);
  assert.equal(await relay("/secrets/GH_TOKEN", "DELETE"), 401);
  assert.equal(await relay("/secrets/NEW_ONE", "PUT", "v"), 401);
  assert.equal(JSON.stringify([...data]), before);
  assert.equal(await relay("/settings/MODE", "PUT", "on"), 200);
  assert.equal(await relay("/secrets", "GET"), 200);
});
await test("a body past the limit is refused without being read to its end", async () => {
  let pulled = 0;
  const env = { SECRET_STORE_KEY: storeKey };
  const send = headers => handleSettings(new Request("https://x/settings/BIG", { method: "PUT", headers: { ...owner, ...headers },
    duplex: "half", body: new ReadableStream({ pull(c) { pulled++; if (pulled > 1000) c.close(); else c.enqueue(new Uint8Array(4096)); } }, { highWaterMark: 0 }) }),
    env, { authorize: async () => ({ ok: true }), store: op => settingsStore(storage, op, env) });
  assert.equal((await send({ "content-length": "4096000" })).status, 413);
  assert.equal(pulled, 0, "a stated length over the limit is not read at all");
  assert.equal((await send({})).status, 413);
  assert.ok(pulled <= Math.ceil(MAX_BODY / 4096) + 2, "read " + pulled + " pieces");
  assert.equal(data.size, 0);
});
await test("a sealing key of spaces keeps nothing", async () => {
  for (const key of [" ".repeat(32), "  " + "s".repeat(31) + "  "])
    assert.equal((await put("/secrets/GH_TOKEN", "v", { env: { SECRET_STORE_KEY: key } })).status, 503);
  assert.equal(data.has("settings:secrets"), false);
});
await test("nothing of a value is printed", async () => {
  await put("/secrets/GH_TOKEN", "canary-value-91c");
  assert.ok(!printed.some(line => line.includes("canary-value-91c")));
});
process.stdout.write(`GATEWAY SETTINGS RESULT ${count}/${count}\n`);
