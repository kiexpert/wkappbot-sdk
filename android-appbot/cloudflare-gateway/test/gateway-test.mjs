import assert from "node:assert/strict";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const PHONE = "https://fixed-phone-probe.trycloudflare.com";
const env = { DEVICE_ORIGIN: PHONE };
const calls = [];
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
      location: "https://chatgpt.com/connector_platform_oauth_redirect?code=opaque&iss=" +
        encodeURIComponent(PHONE) } });
  if (pathname === "/mcp") {
    if (init.headers.get("authorization") !== "Bearer valid")
      return new Response("", { status: 401, headers: {
        "WWW-Authenticate": 'Bearer resource_metadata="' +
          PHONE + '/.well-known/oauth-protected-resource", scope="appbot:control"' } });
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
  assert.deepEqual(await (await call("/health", {}, {})).json(), { gateway: true, configured: false });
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
console.log("ALL PASS: " + count + " Cloudflare MCP gateway checks");
