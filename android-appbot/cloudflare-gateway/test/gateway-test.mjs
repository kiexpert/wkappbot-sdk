import assert from "node:assert/strict";
import "./portal-summary-test.mjs";
import gateway, { DeviceConnection } from "../src/index.js";
import { isToolCallRequest, offlineAlertGate } from "../src/offline-alert.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE = "https://fixed-phone-probe.trycloudflare.com";
const env = { DEVICE_ORIGIN: PHONE };
const calls = [];
const webhooks = [];
const PREFLIGHT_REPLY = { jsonrpc: "2.0", id: 2, result: {
  isError: true, content: [{ type: "text", text: "blocked by harness" }],
  structuredContent: { ok: false, error: "harness_precheck_blocked", phase: "pre_execution" }
} };
const PREFLIGHT_CALL = '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"core_status","arguments":{}}}';
globalThis.fetch = async (target, init) => {
  if (target.hostname === "ntfy.sh" || target.hostname.startsWith("ntfy.") || target.hostname === "hooks.example") {
    webhooks.push({ url: target.toString(), method: init.method, headers: new Headers(init.headers), body: init.body });
    return Response.json({ ok: true });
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
const device = {
  idFromName: name => { assert.equal(name, "owner-device-v1"); return "owner"; },
  get: id => {
    assert.equal(id, "owner");
    return { fetch: async (request, init) => {
      const path = new URL(typeof request === "string" ? request : request.url).pathname;
      if (path === "/status") return Response.json({ online });
      if (path === "/connect") { alertStore.clear(); return new Response("mock-upgrade", { status: 200 }); }
      if (path === "/offline-alert") { alertGateCalls++; return offlineAlertGate(alertStorage, JSON.parse(init.body)); }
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
const SECRET_AUTH = "Bearer secret-phone-token-abcdef123456";
const alertEnv = url => ({ ...bridgeEnv, OFFLINE_ALERT_WEBHOOK_URL: url });
const resetAlerts = () => { online = false; forwardError = null; alertStore.clear(); webhooks.length = 0; alertGateCalls = 0; };

await test("offline tools/call sends one JSON alert without secret, session or tool argument; cooldown blocks repeats", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert?key=hook-secret-77");
  const headers = { Authorization: SECRET_AUTH, "mcp-session-id": "b".repeat(32) };
  const ctx = testCtx();
  const res = await call("/mcp", { method: "POST", headers, body: TOOL_CALL }, e, ctx);
  assert.equal(res.status, 503);
  assert.deepEqual(await res.json(), { error: "device_offline" });
  await ctx.done();
  assert.equal(webhooks.length, 1);
  assert.equal(webhooks[0].method, "POST");
  assert.match(webhooks[0].headers.get("content-type"), /^application\/json/);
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
  // reconnect (device online) clears the cooldown: the next offline tool call alerts at once
  const connect = { headers: { Upgrade: "websocket", Authorization: "Device " + key, "X-AppBot-Device-Id": id } };
  assert.equal((await call("/device/connect", connect, e)).status, 200);
  const ctx3 = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers, body: TOOL_CALL }, e, ctx3)).status, 503);
  await ctx3.done();
  assert.equal(webhooks.length, 2);
});
await test("ntfy webhook receives plain-text alert text and time only", async () => {
  resetAlerts();
  const e = alertEnv("https://ntfy.sh/my-topic-abc");
  const ctx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: { Authorization: SECRET_AUTH }, body: TOOL_CALL }, e, ctx)).status, 503);
  await ctx.done();
  assert.equal(webhooks.length, 1);
  assert.match(webhooks[0].headers.get("content-type"), /^text\/plain/);
  assert.equal(webhooks[0].headers.get("title"), "AppBot offline");
  assert.match(webhooks[0].body, /^AppBot offline: tool call received \(\d{4}-\d\d-\d\dT[\d:.]+Z\)$/);
});
await test("health, tools/list, initialize, unauthenticated, other 503s, unset or invalid webhook send no alert", async () => {
  resetAlerts();
  const e = alertEnv("https://hooks.example/alert");
  const ctx = testCtx();
  const auth = { Authorization: SECRET_AUTH };
  const list = JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" });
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
  // a non-http webhook URL is a no-op too
  const badCtx = testCtx();
  assert.equal((await call("/mcp", { method: "POST", headers: auth, body: TOOL_CALL }, alertEnv("ftp://hooks.example/alert"), badCtx)).status, 503);
  await badCtx.done();
  assert.equal(webhooks.length, 0);
  assert.equal(alertGateCalls, 0);
});
await test("DeviceConnection alert gate: one per cooldown, a device reconnect clears it", async () => {
  const store = new Map();
  const sockets = [];
  const ctx = { storage: { get: async k => store.get(k), put: async (k, v) => { store.set(k, v); }, delete: async k => { store.delete(k); } },
    blockConcurrencyWhile: fn => fn(), getWebSockets: () => sockets, acceptWebSocket: ws => sockets.push(ws) };
  const conn = new DeviceConnection(ctx, {});
  const gate = async (now, cooldownMs = 300000) => (await conn.fetch(new Request("https://device.internal/offline-alert",
    { method: "POST", body: JSON.stringify({ now, cooldownMs }) }))).json();
  assert.deepEqual(await gate(1_000_000), { send: true });
  assert.deepEqual(await gate(1_000_000 + 299_999), { send: false });
  assert.deepEqual(await gate(1_000_000 + 299_999), { send: false });
  assert.deepEqual(await gate(1_000_000 + 300_000), { send: true });
  const RealResponse = globalThis.Response;
  globalThis.WebSocketPair = function () { return [{}, { readyState: 1 }]; };
  globalThis.Response = class extends RealResponse {
    constructor(body, init) { super(body, init?.status === 101 ? { status: 200 } : init); }
  };
  try {
    const res = await conn.fetch(new Request("https://device.internal/connect", { headers: { upgrade: "websocket" } }));
    assert.equal(res.status, 200);
  } finally { globalThis.Response = RealResponse; delete globalThis.WebSocketPair; }
  assert.deepEqual(await gate(1_000_000 + 300_001), { send: true });
  assert.equal(isToolCallRequest('[{"jsonrpc":"2.0","id":1,"method":"tools/list"},' + TOOL_CALL + "]"), true);
  assert.equal(isToolCallRequest('{"jsonrpc":"2.0","id":1,"method":"initialize"}'), false);
  assert.equal(isToolCallRequest("not json"), false);
});
console.log("ALL PASS: " + count + " total Cloudflare MCP gateway checks");
