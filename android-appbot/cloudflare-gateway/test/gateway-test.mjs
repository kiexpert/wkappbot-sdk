import assert from "node:assert/strict";
import "./portal-summary-test.mjs";
import gateway, { redirectLocation } from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE = "https://fixed-phone-probe.trycloudflare.com";
const env = { DEVICE_ORIGIN: PHONE };
const calls = [];
const PREFLIGHT_REPLY = { jsonrpc: "2.0", id: 2, result: {
  isError: true, content: [{ type: "text", text: "blocked by harness" }],
  structuredContent: { ok: false, error: "harness_precheck_blocked", phase: "pre_execution" }
} };
const PREFLIGHT_CALL = '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"core_status","arguments":{}}}';
globalThis.fetch = async (target, init) => {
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
const call = (path, init = {}, e = env) =>
  gateway.fetch(new Request(BASE + path, init), e);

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
await test("loopback callbacks for a local CLI pass, look-alikes are refused", async () => {
  for (const ok of ["http://127.0.0.1:53682/callback", "http://localhost:53682/callback",
                    "http://127.0.0.1:39053/callback/BKj9umzr4ef_"]) {
    const response = await call("/authorize?" + new URLSearchParams({ client_id: "client", state: "s", redirect_uri: ok }));
    const redirect = new URL(response.headers.get("location"));
    assert.equal(redirect.origin + redirect.pathname, ok, ok);
    assert.equal(redirect.searchParams.get("code"), "opaque", ok);
    assert.equal(redirect.searchParams.get("iss"), BASE, ok);
  }
  for (const bad of ["https://127.0.0.1:53682/callback", "http://127.0.0.1.evil.com:53682/callback",
    "http://127.0.0.1@evil.com:53682/callback", "http://user@127.0.0.1:53682/callback",
    "http://127.0.0.1:80/callback", "http://127.0.0.1/callback", "http://127.0.0.1:0/callback",
    "http://127.0.0.1:53682/evil", "http://127.0.0.1:53682/callback/abc", "http://127.0.0.2:53682/callback",
    "http://[::1]:53682/callback", "http://127.0.0.1:53682/callback#frag"]) {
    const response = await call("/authorize?" + new URLSearchParams({ client_id: "client", state: "s", redirect_uri: bad }));
    assert.equal(response.status, 502, bad);
  }
});
console.log("ALL PASS: " + count + " Cloudflare MCP gateway checks");

const LOOPBACK_OK = [
  "http://127.0.0.1:53682/callback",
  "http://localhost:53682/callback",
  "http://127.0.0.1:39053/callback/BKj9umzr4ef_",
  "http://localhost:1024/callback",
  "http://127.0.0.1:65535/callback",
  "http://localhost:53682/callback/" + "Ab3_-Xy9".repeat(8),
];
const HTTPS_OK = [
  "https://claude.ai/api/mcp/auth_callback",
  "https://claude.com/api/mcp/auth_callback",
  "https://chatgpt.com/connector_platform_oauth_redirect",
  "https://chatgpt.com/connector/oauth/AbCdEfGhIj",
];
const REDIRECT_REFUSED = [
  "HTTP://127.0.0.1:53682/callback",
  "http://LOCALHOST:53682/callback",
  "http://user@127.0.0.1:53682/callback",
  "http://127.0.0.1@evil.com:53682/callback",
  "http://127.0.0.1:08080/callback",
  "http://127.0.0.1:1023/callback",
  "http://127.0.0.1:65536/callback",
  "http://127.0.0.1:53682\\callback",
  "http://127.0.0.1:53682/callback\r\n",
  "http://127.0.0.1:53682/callback ",
  "http://127.0.0.1:53682/callback\t",
  "http://127.0.0.2:53682/callback",
  "http://0.0.0.0:53682/callback",
  "http://127.1:53682/callback",
  "http://[::1]:53682/callback",
  "http://[::ffff:127.0.0.1]:53682/callback",
  "http://2130706433:53682/callback",
  "http://127.0.0.1:53682/callback/",
  "http://127.0.0.1:53682/callback/abc",
  "http://127.0.0.1:53682/callback/../evil",
  "http://127.0.0.1:53682/callback/%2e%2e",
  "http://127.0.0.1:53682/callback#frag",
  "http://127.0.0.1:53682/./callback",
  "http://127.0.0.1:53682/callback/../callback",
  "https://127.0.0.1:53682/callback",
  "http://127.0.0.1/callback",
  "http://127.0.0.1:0/callback",
  "http://127.0.0.1:53682/evil",
  "http://127.0.0.1:53682//callback",
  "http://127.0.0.1:53682/callback/a/b",
];
await test("redirect location raw prefix and canonical equality: 40/40 vectors", async () => {
  let checked = 0;
  for (const ok of [...LOOPBACK_OK, ...HTTPS_OK]) {
    const location = redirectLocation(ok + "?code=opaque&iss=" + encodeURIComponent(PHONE), PHONE);
    assert.ok(location, "accepted " + ok);
    const redirect = new URL(location);
    const expected = new URL(ok);
    assert.equal(redirect.origin + redirect.pathname, expected.origin + expected.pathname, ok);
    assert.equal(redirect.searchParams.get("code"), "opaque", ok);
    assert.equal(redirect.searchParams.get("iss"), BASE, ok);
    checked++;
  }
  for (const bad of REDIRECT_REFUSED) {
    assert.equal(redirectLocation(bad + "?code=opaque&iss=" + encodeURIComponent(PHONE), PHONE), null, bad);
    checked++;
  }
  assert.equal(LOOPBACK_OK.length, 6);
  assert.equal(HTTPS_OK.length, 4);
  assert.equal(REDIRECT_REFUSED.length, 30);
  assert.equal(checked, 40);
  console.log("REDIRECT RESULT " + checked + "/40 (6 loopback + 4 https allowed, 30 refused)");
});

const key = "a".repeat(64);
const id = [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(key)))]
  .map(v => v.toString(16).padStart(2, "0")).join("").slice(0, 24);
let online = false;
let bridgeForward = null;
const device = {
  idFromName: name => { assert.equal(name, "owner-device-v1"); return "owner"; },
  get: id => {
    assert.equal(id, "owner");
    return { fetch: async (request, init) => {
      const path = new URL(typeof request === "string" ? request : request.url).pathname;
      if (path === "/status") return Response.json({ online });
      if (path === "/connect") return new Response("mock-upgrade", { status: 200 });
      if (path === "/forward") {
        bridgeForward = JSON.parse(init.body);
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
console.log("ALL PASS: " + count + " total Cloudflare MCP gateway checks");
