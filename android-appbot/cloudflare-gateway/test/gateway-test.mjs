import assert from "node:assert/strict";
import "./portal-summary-test.mjs";
import gateway, { DeviceConnection } from "../src/index.js";
import { isToolCallRequest, offlineAlertRoute, resetOfflineAlert } from "../src/offline-alert.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE = "https://fixed-phone-probe.trycloudflare.com";
const env = { DEVICE_ORIGIN: PHONE };
const calls = [];
const webhooks = [];
let hookReply = null;
const PREFLIGHT_REPLY = { jsonrpc: "2.0", id: 2, result: {
  isError: true, content: [{ type: "text", text: "blocked by harness" }],
  structuredContent: { ok: false, error: "harness_precheck_blocked", phase: "pre_execution" }
} };
const PREFLIGHT_CALL = '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"core_status","arguments":{}}}';
globalThis.fetch = async (target, init) => {
  if (target.hostname === "ntfy.sh" || target.hostname.startsWith("ntfy.") || target.hostname === "hooks.example") {
    webhooks.push({ url: target.toString(), method: init.method, headers: new Headers(init.headers), body: init.body, redirect: init.redirect });
    return hookReply ? hookReply() : Response.json({ ok: true });
  }
  calls.push({ url: target.toString(), method: init.method,
               auth: init.headers.get("authorization"), body: init.body });
  const pathname = target.pathname;
  if (pathname === "/.well-known/oauth-authorization-server")
    return Response.json({ issuer: PHONE, authorization_endpoint: PHONE + "/authorize",
      registration_endpoint: PHONE + "/register", token_endpoint: PHONE + "/token" });
  if (pathname === "/.well-known/oauth-protected-resource")
    return Response.json({ resource: PHONE + "/mcp", authorization_servers: [PHONE] });
  if (pathname === "/authorize")
    return new Response("", { status: 302, headers: {
      location: (target.searchParams.get("redirect_uri") || "https://chatgpt.com/connector_platform_oauth_redirect") +
        "?code=opaque&iss=" + encodeURIComponent(PHONE) } });
  if (pathname === "/mcp") {
    if (init.headers.get("authorization") !== "Bearer valid")
      return new Response("", { status: 401, headers: {
        "WWW-Authenticate": 'Bearer resource_metadata="' +
          PHONE + '/.well-known/oauth-protected-resource", scope="appbot:control"' } });
    if (await new Response(init.body).text() === PREFLIGHT_CALL) return Response.json(PREFLIGHT_REPLY);
    return Response.json({ jsonrpc: "2.0", id: 1, result: { tools: [] } });
  }
  if (pathname === "/token") return Response.json({ access_token: "opaque", token_type: "Bearer" });
  return new Response("not found", { status: 404 });
};
let count = 0;
async function test(name, fn) { await fn(); count++; console.log("PASS " + name); }
const call = (path, init = {}, e = env, ctx = undefined) =>
  gateway.fetch(new Request(BASE + path, init), e, ctx);
const testCtx = () => {
  const pending = [];
  return { waitUntil: p => pending.push(p), done: async () => { await Promise.all(pending.splice(0)); } };
};

await test("unconfigured gateway denies MCP", async () => {
  assert.deepEqual(await (await call("/health", {}, {})).json(), { gateway: true, configured: false, transport: "tunnel", deviceOnline: false });
  assert.equal((await call("/mcp", { method: "POST", body: "{}" }, {})).status, 503);
});
await test("origin only allowed Cloudflare quick-tunnel hostname", async () => {
  for (const origin of ["https://evil.com", "http://a.trycloudflare.com",
    "https://a.trycloudflare.com.evil.com", "https://a.trycloudflare.com:444",
    "https://a.trycloudflare.com/admin", "https://u:p@a.trycloudflare.com"]) {
    assert.equal((await call("/mcp", { method: "POST", body: "{}" },
      { DEVICE_ORIGIN: origin })).status, 503, origin);
  }
});
await test("unknown paths are not proxied", async () => {
  assert.equal((await call("/private")).status, 404);
  assert.equal((await call("/register")).status, 405);
});
await test("OAuth issuer and metadata use permanent Worker", async () => {
  const auth = await (await call("/.well-known/oauth-authorization-server")).json();
  assert.equal(auth.issuer, BASE);
  assert.equal(auth.authorization_endpoint, BASE + "/authorize");
  const protectedResource = await (await call("/.well-known/oauth-protected-resource")).json();
  assert.equal(protectedResource.resource, BASE + "/mcp");
  assert.deepEqual(protectedResource.authorization_servers, [BASE]);
});
await test("OAuth authorization resource maps to phone but redirects at stable issuer", async () => {
  const params = new URLSearchParams({ resource: BASE + "/mcp",
    client_id: "client", state: "test" });
  const response = await call("/authorize?" + params);
  assert.equal(new URL(calls.at(-1).url).searchParams.get("resource"), PHONE + "/mcp");
  const redirect = new URL(response.headers.get("location"));
  assert.equal(redirect.searchParams.get("iss"), BASE);
  assert.equal(redirect.searchParams.get("code"), "opaque");
});
await test("OAuth token form remaps audience only", async () => {
  await call("/token", { method: "POST",
    body: new URLSearchParams({ grant_type: "authorization_code", resource: BASE + "/mcp",
      code: "code" }) });
  assert.equal(new URLSearchParams(calls.at(-1).body).get("resource"), PHONE + "/mcp");
});
await test("MCP bearer token stays intact, and 401 challenge advertises Worker", async () => {
  const denied = await call("/mcp", { method: "POST", body: "{}" });
  assert.equal(denied.status, 401);
  assert.match(denied.headers.get("www-authenticate"), /wkappbot-mcp.kiexpert.workers.dev/);
  const ok = await call("/mcp", { method: "POST",
    headers: { Authorization: "Bearer valid" }, body: "{}" });
  assert.equal(ok.status, 200);
  assert.equal(calls.at(-1).auth, "Bearer valid");
});
await test("Claude connector callbacks pass, look-alikes are refused", async () => {
  for (const ok of ["https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback"]) {
    const response = await call("/authorize?" + new URLSearchParams({ client_id: "client", state: "s", redirect_uri: ok }));
    const redirect = new URL(response.headers.get("location"));
    assert.equal(redirect.origin + redirect.pathname, ok, ok);
    assert.equal(redirect.searchParams.get("iss"), BASE, ok);
  }
  for (const bad of ["https://claude.ai/evil", "https://evil.com/api/mcp/auth_callback",
    "http://claude.ai/api/mcp/auth_callback", "https://claude.ai:444/api/mcp/auth_callback",
    "https://claude.ai.evil.com/api/mcp/auth_callback", "https://u:p@claude.ai/api/mcp/auth_callback"]) {
    const response = await call("/authorize?" + new URLSearchParams({ client_id: "client", state: "s", redirect_uri: bad }));
    assert.equal(response.status, 502, bad);
  }
});
console.log("ALL PASS: " + count + " Cloudflare MCP gateway checks");

const key = "a".repeat(64);
const id = [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key)))]
  .map(v => v.toString(16).padStart(2, "0")).join("").slice(0, 24);
let online = false;
let bridgeForward = null;
let forwardError = null;
let alertGateCalls = 0;
const alertStore = new Map();
const alertStorage = { get: async k => alertStore.get(k), put: async (k, v) => { alertStore.set(k, v); }, delete: async k => { alertStore.delete(k); } };
const relayKv = new Map();
const device = {
  idFromName: name => { assert.equal(name, "owner-device-v1"); return "owner"; },
  get: id => {
    assert.equal(id, "owner");
    return { fetch: async (request, init) => {
      const path = new URL(typeof request === "string" ? request : request.url).pathname;
      if (path === "/status") return Response.json({ online });
      if (path === "/connect") return new Response("mock-upgrade", { status: 200 });
      if (path === "/offline-alert") {
        const ask = JSON.parse(init.body);
        if (!ask.op) alertGateCalls++;
        return offlineAlertRoute(alertStorage, ask);
      }
      if (path === "/relay-kv") {
        const { op, key, value } = JSON.parse(init.body);
        if (op === "put") relayKv.set(key, value);
        else if (op === "delete") relayKv.delete(key);
        else if (op !== "get") return new Response("Bad op", { status: 400 });
        return Response.json({ value: op === "get" ? relayKv.get(key) ?? null : null });
      }
      if (path === "/forward") {
        bridgeForward = JSON.parse(init.body);
        if (forwardError) return Response.json({ error: forwardError }, { status: 503 });
        if (online && bridgeForward.body === PREFLIGHT_CALL) return Response.json(PREFLIGHT_REPLY);
        return online ? Response.json({ ok: true }) :
          Response.json({ error: "device_offline" }, { status: 503 });
      }
      throw Error("Unexpected route " + path);
    }};
  }
};
const bridgeEnv = { DEVICE: device, DEVICE_KEY: key };
await test("WS bridge fails closed when registered phone is offline", async () => {
  const health = await (await call("/health", {}, bridgeEnv)).json();
  assert.equal(health.transport, "websocket");
  assert.equal(health.configured, true);
  assert.equal(health.deviceOnline, false);
  const res = await call("/mcp", { method: "POST", body: "{}" }, bridgeEnv);
  assert.equal(res.status, 503);
});
await test("random device is forbidden from opening WebSocket", async () => {
  const headers = { Upgrade: "websocket", Authorization: "Device " + "b".repeat(64),
    "X-AppBot-Device-Id": id };
  const res = await call("/device/connect", { headers }, bridgeEnv);
  assert.equal(res.status, 401);
});
await test("correct phone key and derived device ID are required", async () => {
  const headers = { Upgrade: "websocket", Authorization: "Device " + key,
    "X-AppBot-Device-Id": id };
  assert.equal((await call("/device/connect", { headers }, bridgeEnv)).status, 200);
  assert.equal((await call("/device/connect", { headers: {
    ...headers, "X-AppBot-Device-Id": "wrong"
  } }, bridgeEnv)).status, 401);
});
await test("WS bridge forwards only MCP and OAuth routes without credentials in URL", async () => {
  online = true;
  const res = await call("/mcp", { method: "POST",
    headers: { Authorization: "Bearer private-access" },
    body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' }, bridgeEnv);
  assert.equal(res.status, 200);
  assert.equal(bridgeForward.headers.authorization, "Bearer private-access");
  assert.equal(bridgeForward.path, "/mcp");
  assert.equal((await call("/not-an-appbot-route", {}, bridgeEnv)).status, 404);
  assert.equal((await call("/mcp", { method: "DELETE" }, bridgeEnv)).status, 405);
});
await test("X-AppBot-Authorization carries the bearer past a proxy that replaced Authorization", async () => {
  online = true;
  const res = await call("/mcp", { method: "POST",
    headers: { Authorization: "Bearer proxy-connector-expired", "X-AppBot-Authorization": "Bearer seat-access-0123456789" },
    body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' }, bridgeEnv);
  assert.equal(res.status, 200);
  assert.equal(bridgeForward.headers.authorization, "Bearer seat-access-0123456789");
  await call("/mcp", { method: "POST",
    headers: { Authorization: "Bearer private-access", "X-AppBot-Authorization": "Basic not-a-bearer" },
    body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' }, bridgeEnv);
  assert.equal(bridgeForward.headers.authorization, "Bearer private-access");
});
await test("both gateway transports preserve MCP precheck error and machine reason", async () => {
  online = true;
  for (const config of [env, bridgeEnv]) {
    const response = await call("/mcp", { method: "POST",
      headers: { Authorization: "Bearer valid" }, body: PREFLIGHT_CALL }, config);
    assert.equal(response.status, 200);
    assert.deepEqual(await response.json(), PREFLIGHT_REPLY);
  }
});
// --- opt-in offline tool-call alert (src/offline-alert.js) ---
const TOOL_CALL = JSON.stringify({ jsonrpc: "2.0", id: 9, method: "tools/call",
  params: { name: "core_status", arguments: { note: "tool-arg-sentinel-9f3" } } });
const TOOLS_LIST = '{"jsonrpc":"2.0","id":1,"method":"tools/list"}';
const SECRET_AUTH = "Bearer secret-phone-token-abcdef123456";
const alertEnv = url => ({ ...bridgeEnv, OFFLINE_ALERT_WEBHOOK_URL: url });
const resetAlerts = () => { online = false; forwardError = null; hookReply = null; alertStore.clear(); relayKv.clear(); webhooks.length = 0; alertGateCalls = 0; };
// The phone accepts this bearer with a 2xx MCP reply while online; the gateway then remembers its hash.
const acceptBearer = async (auth, e) => {
  online = true;
  const ctx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: auth }, body: TOOLS_LIST }, e, ctx)).status, 200);
  await ctx.done();
  online = false;
};

// RED first: a token the phone has never accepted must not ring the owner's alert webhook.
await test("fake Bearer tools/call while offline sends no alert and leaves the cooldown window closed", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert");
  const ctx = testCtx();
  const res = await call("/mcp", { method: "POST", headers: { Authorization: "Bearer forged-token-never-accepted-1234" }, body: TOOL_CALL }, e, ctx);
  assert.equal(res.status, 503);
  assert.deepEqual(await res.json(), { error: "device_offline" });
  await ctx.done();
  assert.equal(webhooks.length, 0);
  assert.equal(alertStore.has("offline-alert-last"), false);
  // ... and it does not consume the window: an accepted token still alerts right after
  await acceptBearer(SECRET_AUTH, e);
  const ctx2 = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx2)).status, 503);
  await ctx2.done();
  assert.equal(webhooks.length, 1);
});

await test("offline tools/call sends one JSON alert without secret, session or tool argument; cooldown blocks repeats", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert?key=hook-secret-77");
  await acceptBearer(SECRET_AUTH, e); // the phone accepted this token with 2xx while online
  const headers = { Authorization: SECRET_AUTH, "mcp-session-id": "b".repeat(32) };
  const ctx = testCtx();
  const res = await call("/mcp", { method: "POST", headers, body: TOOL_CALL }, e, ctx);
  assert.equal(res.status, 503);
  assert.deepEqual(await res.json(), { error: "device_offline" });
  await ctx.done();
  assert.equal(webhooks.length, 1);
  assert.equal(webhooks[0].method, "POST");
  assert.match(webhooks[0].headers.get("content-type"), /^application\/json/);
  assert.equal(webhooks[0].redirect, "manual");
  const sent = JSON.parse(webhooks[0].body);
  assert.deepEqual(Object.keys(sent).sort(), ["at", "event", "text"]);
  assert.equal(sent.event, "appbot_offline");
  assert.equal(sent.text, "AppBot offline: tool call received");
  assert.ok(!Number.isNaN(Date.parse(sent.at)));
  for (const leak of ["secret-phone-token", "b".repeat(32), "tool-arg-sentinel-9f3", "core_status", "jsonrpc"])
    assert.ok(!webhooks[0].body.includes(leak), leak);
  assert.ok(!webhooks[0].url.includes("secret-phone-token"));
  // a second call inside the 5-minute cooldown: still 503, no second alert
  const ctx2 = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers, body: TOOL_CALL }, e, ctx2)).status, 503);
  await ctx2.done();
  assert.equal(webhooks.length, 1);
  assert.equal(alertGateCalls, 2);
  // only a stable reconnect clears the cooldown (the 2-minute rule is verified on the real DeviceConnection below)
  assert.equal((await call("/device/connect", { headers: { Upgrade: "websocket", Authorization: "Device " + key, "X-AppBot-Device-Id": id } }, e)).status, 200);
  assert.equal(alertStore.has("offline-alert-last"), true); // a bare reconnect must not reset the window
  await resetOfflineAlert(alertStorage); // what alarm() does after the socket stayed up 2 minutes
  const ctx3 = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers, body: TOOL_CALL }, e, ctx3)).status, 503);
  await ctx3.done();
  assert.equal(webhooks.length, 2);
});

await test("ntfy webhook receives plain-text alert text and time only", async () => {
  resetAlerts();
  const e = alertEnv("https://ntfy.sh/my-topic-abc");
  await acceptBearer(SECRET_AUTH, e);
  const ctx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx)).status, 503);
  await ctx.done();
  assert.equal(webhooks.length, 1);
  assert.match(webhooks[0].headers.get("content-type"), /^text\/plain/);
  assert.equal(webhooks[0].headers.get("title"), "AppBot offline");
  assert.match(webhooks[0].body, /^AppBot offline: tool call received \(\d{4}-\d\d-\d\dT[\d:.]+Z\)$/);
});

await test("health, tools/list, initialize, unauthenticated, other 503s, unset, http or invalid webhook send no alert", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert");
  await acceptBearer(SECRET_AUTH, e);
  const ctx = testCtx();
  const auth = { Authorization: SECRET_AUTH };
  const list = TOOLS_LIST;
  const init = JSON.stringify({ jsonrpc: "2.0", id: 1, method: "initialize", params: {} });
  assert.equal((await call("/health", {}, e, ctx)).status, 200);
  assert.equal((await call("/mcp", { method: "POST", headers: auth, body: list }, e, ctx)).status, 503);
  assert.equal((await call("/mcp", { method: "POST", headers: auth, body: init }, e, ctx)).status, 503);
  assert.equal((await call("/mcp", { method: "POST", body: TOOL_CALL }, e, ctx)).status, 503);
  assert.equal((await call("/.well-known/oauth-protected-resource", {}, e, ctx)).status, 200);
  forwardError = "device_disconnected";
  assert.equal((await call("/mcp", { method: "POST", headers: auth, body: TOOL_CALL }, e, ctx)).status, 503);
  await ctx.done();
  assert.equal(webhooks.length, 0);
  assert.equal(alertGateCalls, 0);
  forwardError = null;
  // unset webhook: same 503, no alert, and the Durable Object is never asked
  const offCtx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: auth, body: TOOL_CALL }, bridgeEnv, offCtx)).status, 503);
  await offCtx.done();
  assert.equal(webhooks.length, 0);
  assert.equal(alertGateCalls, 0);
  // plain http (the URL can carry the ntfy topic secret) and a non-http URL are no-ops too
  for (const bad of ["http://hooks.example/alert", "ftp://hooks.example/alert"]) {
    const badCtx = testCtx();
    assert.equal((await call("/mcp", { method: "POST", headers: auth, body: TOOL_CALL }, alertEnv(bad), badCtx)).status, 503);
    await badCtx.done();
    assert.equal(webhooks.length, 0, bad);
    assert.equal(alertGateCalls, 0, bad);
  }
});

await test("webhook failure logs only the status and reopens the cooldown window; a redirect is not followed", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/hook?token=hook-secret-88");
  await acceptBearer(SECRET_AUTH, e);
  const warnings = [];
  const realWarn = console.warn; console.warn = m => warnings.push(String(m));
  try {
    hookReply = () => new Response("", { status: 500 }); // first delivery fails
    const ctx = testCtx();
    assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx)).status, 503);
    await ctx.done();
    assert.equal(webhooks.length, 1);
    assert.equal(webhooks[0].redirect, "manual");
    assert.equal(alertStore.has("offline-alert-last"), false); // window reopened for a retry
    assert.equal(warnings.length, 1);
    assert.match(warnings[0], /status 500/);
    assert.ok(!warnings[0].includes("hook-secret-88") && !warnings[0].includes("hooks.example"));
    // 3xx (redirect: manual) is a failed delivery too: not followed, logged by status, window reopened
    hookReply = () => new Response("", { status: 302, headers: { location: "https://evil.example/collect" } });
    const ctx2 = testCtx();
    assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx2)).status, 503);
    await ctx2.done();
    assert.equal(webhooks.length, 2);
    assert.equal(webhooks[1].redirect, "manual");
    assert.match(warnings[1], /status 302/);
    assert.equal(alertStore.has("offline-alert-last"), false);
    // a 2xx closes the window again
    hookReply = () => Response.json({ ok: true });
    const ctx3 = testCtx();
    assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx3)).status, 503);
    await ctx3.done();
    assert.equal(webhooks.length, 3);
    assert.equal(alertStore.has("offline-alert-last"), true);
    assert.equal(warnings.length, 2);
  } finally { console.warn = realWarn; hookReply = null; }
});

await test("gateway-verified relay grant alerts without a prior phone 2xx; an unknown relay token stays 401 with no alert", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert");
  const access = "rly_at_" + "c".repeat(64);
  const hash = [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(access)))]
    .map(v => v.toString(16).padStart(2, "0")).join("");
  relayKv.set("access:" + hash, { grant_id: "g1", expires_at: Date.now() + 600000 });
  relayKv.set("grant:g1", { phone_token: "phone-secret-token-for-relay-123456", access_hashes: [hash], created_at: Date.now() });
  const ctx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: "Bearer " + access }, body: TOOL_CALL }, e, ctx)).status, 503);
  await ctx.done();
  assert.equal(webhooks.length, 1);
  assert.ok(!webhooks[0].body.includes("phone-secret-token-for-relay"));
  const before = alertGateCalls;
  const denied = await call("/mcp", { method: "POST", headers: { Authorization: "Bearer rly_at_" + "d".repeat(64) }, body: TOOL_CALL }, e, testCtx());
  assert.equal(denied.status, 401);
  assert.equal(alertGateCalls, before);
});

await test("DeviceConnection: trusted bearer only, cooldown, failed-window release, 2-minute stable reconnect reset, storage errors isolated", async () => {
  const store = new Map();
  const sockets = [];
  let alarmAt = null;
  const conn = new DeviceConnection({
    storage: { get: async k => store.get(k), put: async (k, v) => { store.set(k, v); }, delete: async k => { store.delete(k); },
      setAlarm: async t => { alarmAt = t; } },
    blockConcurrencyWhile: fn => fn(), getWebSockets: () => sockets,
    acceptWebSocket: ws => { ws.close = () => { ws.readyState = 3; }; sockets.push(ws); }
  }, { OFFLINE_ALERT_WEBHOOK_URL: "https://hooks.example/alert" });
  const ask = async body => (await conn.fetch(new Request("https://device.internal/offline-alert",
    { method: "POST", body: JSON.stringify(body) }))).json();
  const hash = "e".repeat(64);
  // unknown bearer hash: no alert and the cooldown window stays closed; a verified relay grant needs no hash
  assert.deepEqual(await ask({ now: 1_000_000, cooldownMs: 300000, hash }), { send: false });
  assert.equal(store.has("offline-alert-last"), false);
  assert.deepEqual(await ask({ op: "remember", hash }), { remembered: true });
  assert.deepEqual(await ask({ now: 1_000_000, cooldownMs: 300000, hash }), { send: true });
  assert.deepEqual(await ask({ now: 1_299_999, cooldownMs: 300000, hash }), { send: false });
  assert.deepEqual(await ask({ now: 1_300_000, cooldownMs: 300000, hash }), { send: true });
  assert.deepEqual(await ask({ op: "release", now: 1_300_000 }), { released: true }); // failed delivery reopens the window
  assert.deepEqual(await ask({ op: "release", now: 1_300_000 }), { released: false });
  assert.deepEqual(await ask({ now: 1_300_001, cooldownMs: 300000, verified: true }), { send: true });
  const RealResponse = globalThis.Response;
  globalThis.WebSocketPair = function () { return [{}, { readyState: 1 }]; };
  globalThis.Response = class extends RealResponse {
    constructor(body, init) { super(body, init?.status === 101 ? { status: 200 } : init); }
  };
  try {
    const connect = () => conn.fetch(new Request("https://device.internal/connect", { headers: { upgrade: "websocket" } }));
    const t0 = Date.now();
    assert.equal((await connect()).status, 200);
    assert.ok(alarmAt >= t0 + 120_000 && alarmAt <= Date.now() + 120_000);
    assert.equal(store.get("offline-alert-last"), 1_300_001); // reconnect alone does not clear the cooldown
    await conn.alarm(alarmAt - 1); // early alarm: socket not stable for 2 minutes yet
    assert.equal(store.get("offline-alert-last"), 1_300_001);
    await conn.alarm(alarmAt); // 2 stable minutes on the same socket: reset
    assert.equal(store.has("offline-alert-last"), false);
    assert.deepEqual(await ask({ now: 1_300_002, cooldownMs: 300000, hash }), { send: true });
    // flapping: a second reconnect moves the alarm later; the old due time no longer resets
    const t1 = Date.now();
    assert.equal((await connect()).status, 200);
    await new Promise(r => setTimeout(r, 5));
    assert.equal((await connect()).status, 200);
    assert.ok(alarmAt >= t1 + 120_000);
    await conn.alarm(t1 + 120_000); // before the newer socket's stable window: no reset
    assert.equal(store.has("offline-alert-last"), true);
    await conn.alarm(alarmAt + 1);
    assert.equal(store.has("offline-alert-last"), false);
    // storage failures never fail the phone connection or escape alarm()
    const failing = new DeviceConnection({
      storage: { get: async () => { throw new Error("storage down"); }, put: async () => { throw new Error("storage down"); },
        delete: async () => { throw new Error("storage down"); }, setAlarm: async () => { throw new Error("storage down"); } },
      blockConcurrencyWhile: fn => fn(), getWebSockets: () => sockets,
      acceptWebSocket: ws => { ws.close = () => { ws.readyState = 3; }; sockets.push(ws); }
    }, { OFFLINE_ALERT_WEBHOOK_URL: "https://hooks.example/alert" });
    assert.equal((await failing.fetch(new Request("https://device.internal/connect", { headers: { upgrade: "websocket" } }))).status, 200);
    await failing.alarm(Date.now() + 200_000);
    // unconfigured owner: connect never touches storage or alarms
    let touched = 0;
    const off = new DeviceConnection({
      storage: { get: async () => { touched++; }, put: async () => { touched++; }, delete: async () => { touched++; }, setAlarm: async () => { touched++; } },
      blockConcurrencyWhile: fn => fn(), getWebSockets: () => sockets,
      acceptWebSocket: ws => { ws.close = () => { ws.readyState = 3; }; sockets.push(ws); }
    }, {});
    assert.equal((await off.fetch(new Request("https://device.internal/connect", { headers: { upgrade: "websocket" } }))).status, 200);
    await off.alarm(Date.now() + 200_000);
    assert.equal(touched, 0);
  } finally { globalThis.Response = RealResponse; delete globalThis.WebSocketPair; }
  assert.equal(isToolCallRequest('[{"jsonrpc":"2.0","id":1,"method":"tools/list"},' + TOOL_CALL + "]"), true);
  assert.equal(isToolCallRequest('{"jsonrpc":"2.0","id":1,"method":"initialize"}'), false);
  assert.equal(isToolCallRequest("not json"), false);
});
console.log("ALL PASS: " + count + " total Cloudflare MCP gateway checks");
