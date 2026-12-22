import assert from "node:assert/strict";
import gateway, { DeviceConnection } from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const phoneKey = "a".repeat(64);
const sha = async v => [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(v)))].map(b => b.toString(16).padStart(2, "0")).join("");
const phoneId = (await sha(phoneKey)).slice(0, 24);

// A fake Durable Object namespace: the OWNER DO runs the real DeviceConnection key-value code; every DO records what it is asked to forward/connect.
const log = []; // { dev: <idFromName>, path, body? }
const storage = new Map();
const owner = new DeviceConnection({ storage: { get: async k => storage.get(k), put: async (k, v) => { storage.set(k, v); }, delete: async k => { storage.delete(k); } },
  blockConcurrencyWhile: f => f(), getWebSockets: () => [], acceptWebSocket() {} }, {});
const online = new Set(["owner-device-v1"]);
const stubs = new Map();
function stubFor(name) {
  if (!stubs.has(name)) stubs.set(name, { fetch: async (uri, init) => {
    const request = uri instanceof Request ? uri : null;
    const path = new URL(request ? request.url : uri).pathname;
    log.push({ dev: name, path, body: init?.body });
    if (path === "/relay-kv" && name === "owner-device-v1") return owner.fetch(new Request("https://device.internal/relay-kv", { method: "POST", body: init.body }));
    if (path === "/status") return Response.json({ online: online.has(name) });
    if (path === "/connect") return new Response(null, { status: 200, headers: { "x-connected": name } });
    if (path === "/forward") {
      const payload = JSON.parse(init.body);
      if (name === "owner-device-v1" && payload.headers.authorization !== "Bearer phone-token-0123456789")
        return new Response("", { status: 401 });
      return Response.json({ jsonrpc: "2.0", id: 1, result: { answeredBy: name, path: payload.path } });
    }
    throw new Error("unexpected DO path " + path);
  } });
  return stubs.get(name);
}
const env = { DEVICE_KEY: phoneKey, DEVICE: { idFromName: n => n, get: n => stubFor(n) } };
const call = (path, init = {}) => gateway.fetch(new Request(BASE + path, init), env);
const phoneHeaders = { authorization: "Device " + phoneKey, "x-appbot-device-id": phoneId, "content-type": "application/json" };

let ok = 0, total = 0;
async function test(name, fn) { total++; await fn(); ok++; console.log("PASS " + name); }

const second = "b".repeat(64), secondId = (await sha(second)).slice(0, 24);
let code;

await test("only the phone's device key can ask for a pairing code", async () => {
  assert.equal((await call("/device/pair/code", { method: "POST", body: "{}" })).status, 401);
  assert.equal((await call("/device/pair/code", { method: "POST", body: "{}", headers: { ...phoneHeaders, "x-appbot-device-id": "f".repeat(24) } })).status, 401);
  const issued = await (await call("/device/pair/code", { method: "POST", headers: phoneHeaders, body: JSON.stringify({ label: "Linux VM" }) })).json();
  assert.match(issued.code, /^[A-Z2-9]{4}-[A-Z2-9]{4}$/); assert.equal(issued.expires_in, 300);
  code = issued.code;
});

await test("a wrong code is refused and counted; five failures lock enrollment for a window", async () => {
  const body = c => JSON.stringify({ code: c, key: second });
  assert.equal((await call("/device/enroll", { method: "POST", body: body("ZZZZ-ZZZZ") })).status, 403);
  assert.equal((await call("/device/enroll", { method: "POST", body: JSON.stringify({ code, key: "short" }) })).status, 400);
  for (let i = 0; i < 3; i++) await call("/device/enroll", { method: "POST", body: body("YYYY-YYYY") });
  assert.equal((await call("/device/enroll", { method: "POST", body: body(code) })).status, 429, "locked: even the right code is refused during the window");
  // reset the window for the next test (a fresh window, as after 10 minutes)
  storage.delete("relay:pair:rate");
});

await test("the right code enrolls the device once; the code is single-use and only the key HASH is stored", async () => {
  const r = await call("/device/enroll", { method: "POST", body: JSON.stringify({ code, key: second, label: "ignored" }) });
  assert.equal(r.status, 200);
  const j = await r.json();
  assert.equal(j.device_id, secondId); assert.equal(j.label, "Linux VM");
  assert.equal((await call("/device/enroll", { method: "POST", body: JSON.stringify({ code, key: second }) })).status, 403, "second use");
  const record = storage.get("relay:dev:" + secondId);
  assert.equal(record.keyHash, await sha(second)); assert.equal(JSON.stringify([...storage.values()]).includes(second), false, "the key itself is never stored");
});

await test("the phone's own id cannot be enrolled as another device", async () => {
  const c = (await (await call("/device/pair/code", { method: "POST", headers: phoneHeaders, body: "{}" })).json()).code;
  const r = await call("/device/enroll", { method: "POST", body: JSON.stringify({ code: c, key: phoneKey }) });
  assert.equal(r.status, 409);
});

await test("an enrolled device connects with its own key to its own Durable Object, never the phone's", async () => {
  const ws = { upgrade: "websocket" };
  const connect = (id, key) => call("/device/connect", { headers: { upgrade: "websocket", "x-appbot-device-id": id, authorization: "Device " + key } });
  assert.equal((await connect(secondId, "c".repeat(64))).status, 401, "wrong key");
  assert.equal((await connect("e".repeat(24), second)).status, 401, "id does not match the key");
  assert.equal((await connect(phoneId, second)).status, 401, "the new key cannot claim the phone");
  log.length = 0;
  const r = await connect(secondId, second);
  assert.equal(r.status, 200); assert.equal(r.headers.get("x-connected"), "device-" + secondId);
  assert.equal(log.filter(l => l.path === "/connect").every(l => l.dev === "device-" + secondId), true);
});

await test("/d/<id>/mcp reaches only that device's Durable Object and keeps the bearer away from the phone", async () => {
  log.length = 0;
  const r = await call("/d/" + secondId + "/mcp", { method: "POST", headers: { authorization: "Bearer device-token-0123456789", "content-type": "application/json" }, body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }) });
  assert.equal(r.status, 200);
  assert.deepEqual((await r.json()).result, { answeredBy: "device-" + secondId, path: "/mcp" });
  assert.equal(log.some(l => l.dev === "owner-device-v1" && l.path === "/forward"), false, "nothing forwarded to the phone");
  assert.equal((await call("/d/" + "9".repeat(24) + "/mcp", { method: "POST", body: "{}" })).status, 404, "unknown device");
  assert.equal((await call("/d/not-an-id/mcp", { method: "POST", body: "{}" })).status, 404, "malformed id");
  assert.equal((await call("/d/" + secondId + "/mcp", { method: "DELETE" })).status, 405);
});

await test("the phone is also addressable by its own id, and /mcp stays the phone", async () => {
  const hdr = { authorization: "Bearer phone-token-0123456789", "content-type": "application/json" };
  const a = await (await call("/d/" + phoneId + "/mcp", { method: "POST", headers: hdr, body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }) })).json();
  const b = await (await call("/mcp", { method: "POST", headers: hdr, body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }) })).json();
  assert.equal(a.result.answeredBy, "owner-device-v1"); assert.equal(b.result.answeredBy, "owner-device-v1");
});

await test("/devices needs a bearer the phone accepts and lists the phone and the device with their online state", async () => {
  assert.equal((await call("/devices")).status, 401);
  assert.equal((await call("/devices", { headers: { authorization: "Bearer wrong-token-0123456789" } })).status, 401);
  online.add("device-" + secondId);
  const list = (await (await call("/devices", { headers: { authorization: "Bearer phone-token-0123456789" } })).json()).devices;
  assert.deepEqual(list.map(d => [d.role, d.label, d.online]), [["phone", "phone", true], ["device", "Linux VM", true]]);
  assert.equal(list[1].device_id, secondId);
  online.delete("device-" + secondId);
  const again = (await (await call("/devices", { headers: { authorization: "Bearer phone-token-0123456789" } })).json()).devices;
  assert.equal(again[1].online, false);
});

await test("at most 8 enrolled devices", async () => {
  for (let i = 0; i < 7; i++) { // the first device plus seven more = the cap of eight
    const c = (await (await call("/device/pair/code", { method: "POST", headers: phoneHeaders, body: "{}" })).json()).code;
    assert.equal((await call("/device/enroll", { method: "POST", body: JSON.stringify({ code: c, key: String(i + 1).repeat(64) }) })).status, 200);
  }
  const c = (await (await call("/device/pair/code", { method: "POST", headers: phoneHeaders, body: "{}" })).json()).code;
  assert.equal((await call("/device/enroll", { method: "POST", body: JSON.stringify({ code: c, key: "8".repeat(64) }) })).status, 409, "the ninth device");
});

console.log("GATEWAY DEVICES RESULT " + ok + "/" + total);
assert.equal(ok, total);
