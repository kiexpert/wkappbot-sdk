// Selftest: a new Claude registration goes to the phone; a relay grant made earlier can authorize, advance the clock, refresh, tools/list through a fake phone, revoke -> 401.
import assert from "node:assert/strict";
import { createHash, randomBytes } from "node:crypto";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const CB = "https://claude.ai/api/mcp/auth_callback";
const PHONE_TOKEN = "p".repeat(64);
let phoneRevoked = false, clock = Date.now();
Date.now = () => clock;
const kv = new Map();
const forwarded = [];
const PHONE_CLIENT = "appbot_" + "c".repeat(32);
const stub = { async fetch(target, init = {}) {
  const path = new URL(target).pathname;
  if (path === "/relay-kv") {
    const { op, key, value } = JSON.parse(init.body);
    if (op === "put") kv.set(key, JSON.stringify(value));
    if (op === "delete") kv.delete(key);
    return Response.json({ value: op === "get" && kv.has(key) ? JSON.parse(kv.get(key)) : null });
  }
  if (path === "/forward") {
    const p = JSON.parse(init.body);
    forwarded.push(p);
    // the phone's own OAuth: public routes, no bearer
    if (p.path === "/register") return Response.json({ client_id: PHONE_CLIENT }, { status: 201 });
    if (p.path.startsWith("/authorize/status")) return Response.json({ state: "pending" });
    if (p.path === "/token") return Response.json({ access_token: "a".repeat(64), refresh_token: "b".repeat(64), token_type: "Bearer" });
    if (p.headers.authorization !== "Bearer " + PHONE_TOKEN || phoneRevoked)
      return new Response("", { status: 401 });
    return Response.json({ jsonrpc: "2.0", id: 1, result: { tools: [{ name: "a11y_tree" }] } });
  }
  return Response.json({ online: true });
} };
const env = { DEVICE: { idFromName: () => "x", get: () => stub }, DEVICE_KEY: "a".repeat(64) };
const call = (path, init = {}) => gateway.fetch(new Request(BASE + path, init), env);
const form = o => ({ method: "POST", headers: { "content-type": "application/x-www-form-urlencoded" }, body: new URLSearchParams(o).toString() });
let n = 0;
let seeded = 0;
const oldRelayClient = () => {
  const id = "rly_" + String(++seeded).padStart(32, "0");
  kv.set("client:" + id, JSON.stringify({ redirect_uris: [CB], created_at: clock }));
  return id;
};
const step = async (name, fn) => { await fn(); n++; console.log("PASS " + name); };

const verifier = randomBytes(32).toString("base64url");
const challenge = createHash("sha256").update(verifier).digest("base64url");
let client, code, tokens;

await step("metadata is served by the Worker (PKCE S256, revocation)", async () => {
  const m = await (await call("/.well-known/oauth-authorization-server")).json();
  assert.equal(m.issuer, BASE); assert.deepEqual(m.code_challenge_methods_supported, ["S256"]);
  assert.equal(m.revocation_endpoint, BASE + "/revoke");
  assert.deepEqual((await (await call("/.well-known/oauth-protected-resource/mcp")).json()).authorization_servers, [BASE]);
});
await step("a Claude registration goes to the phone's own OAuth, not to a relay client", async () => {
  const body = JSON.stringify({ redirect_uris: [CB] });
  const r = await call("/register", { method: "POST", body });
  assert.equal(r.status, 201); assert.equal((await r.json()).client_id, PHONE_CLIENT);
  assert.deepEqual([forwarded.at(-1).path, forwarded.at(-1).body], ["/register", body]);
});
await step("the consent page can read /authorize/status through the bridge", async () => {
  const r = await call("/authorize/status?id=abc");
  assert.equal(r.status, 200); assert.equal((await r.json()).state, "pending");
  assert.equal(forwarded.at(-1).path, "/authorize/status?id=abc");
});
await step("a Claude client's phone token is not copied into the vault", async () => {
  const r = await gateway.fetch(new Request(BASE + "/token", form({ grant_type: "authorization_code", client_id: PHONE_CLIENT, redirect_uri: CB, code: "c" })),
    { ...env, AUTH_GITHUB_TOKEN: "synthetic" });
  assert.equal(r.status, 200); assert.equal(r.headers.get("x-appbot-vault"), null);
});
client = oldRelayClient();
await step("authorize rejects a wrong phone token and a bad redirect", async () => {
  const q = { response_type: "code", client_id: client, redirect_uri: CB, code_challenge: challenge, code_challenge_method: "S256", state: "s1" };
  assert.equal((await call("/authorize?" + new URLSearchParams(q))).status, 200);
  const bad = await call("/authorize", form({ ...q, phone_token: "w".repeat(64) }));
  assert.equal(bad.status, 200); assert.match(await bad.text(), /rejected/);
  assert.equal((await call("/authorize?" + new URLSearchParams({ ...q, redirect_uri: "https://evil.example/cb" }))).status, 400);
});
await step("owner pastes the phone token once and gets a code", async () => {
  const q = { response_type: "code", client_id: client, redirect_uri: CB, code_challenge: challenge, code_challenge_method: "S256", state: "s1" };
  const r = await call("/authorize", form({ ...q, phone_token: PHONE_TOKEN }));
  assert.equal(r.status, 302); const loc = new URL(r.headers.get("location"));
  assert.equal(loc.searchParams.get("state"), "s1"); assert.equal(loc.searchParams.get("iss"), BASE);
  code = loc.searchParams.get("code");
});
await step("token: wrong verifier fails, right one issues a 365 day access and a refresh token", async () => {
  const base = { grant_type: "authorization_code", client_id: client, redirect_uri: CB, code };
  assert.equal((await call("/token", form({ ...base, code_verifier: "x".repeat(43) }))).status, 400);
  assert.equal((await call("/token", form({ ...base, code_verifier: verifier }))).status, 400, "code is single use");
  const again = new URL((await call("/authorize", form({ response_type: "code", client_id: client, redirect_uri: CB, code_challenge: challenge, code_challenge_method: "S256", phone_token: PHONE_TOKEN }))).headers.get("location"));
  const r = await call("/token", form({ ...base, code: again.searchParams.get("code"), code_verifier: verifier }));
  assert.equal(r.status, 200); tokens = await r.json();
  assert.equal(tokens.expires_in, 31536000); assert.match(tokens.access_token, /^rly_at_/); assert.match(tokens.refresh_token, /^rly_rt_/);
});
await step("tools/list reaches the fake phone with the phone token", async () => {
  const r = await call("/mcp", { method: "POST", headers: { authorization: "Bearer " + tokens.access_token, "content-type": "application/json", accept: "application/json" }, body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }) });
  assert.equal(r.status, 200); assert.equal((await r.json()).result.tools[0].name, "a11y_tree");
});
await step("a rly_ token still cannot write: the phone gets only the pasted token, never an OAuth one", async () => {
  // the phone's write right needs its own OAuth access token; a relay grant forwards exactly what the owner pasted
  assert.equal(forwarded.at(-1).headers.authorization, "Bearer " + PHONE_TOKEN);
  assert.deepEqual(Object.keys(forwarded.at(-1).headers).sort(), ["accept", "authorization", "content-type"]);
});
await step("clock +2 h: access still valid; refresh returns the same refresh token, retry works", async () => {
  clock += 2 * 3600e3;
  const mcp = t => call("/mcp", { method: "POST", headers: { authorization: "Bearer " + t, "content-type": "application/json" }, body: "{}" });
  assert.equal((await mcp(tokens.access_token)).status, 200);
  const rf = { grant_type: "refresh_token", client_id: client, refresh_token: tokens.refresh_token };
  const a = await (await call("/token", form(rf))).json(), b = await (await call("/token", form(rf))).json();
  assert.equal(a.refresh_token, tokens.refresh_token); assert.equal(b.refresh_token, tokens.refresh_token);
  assert.equal((await mcp(a.access_token)).status, 200); tokens.second = a.access_token;
});
await step("clock +366 days: old access expires, refresh still works", async () => {
  clock += 366 * 86400e3;
  const mcp = t => call("/mcp", { method: "POST", headers: { authorization: "Bearer " + t, "content-type": "application/json" }, body: "{}" });
  assert.equal((await mcp(tokens.access_token)).status, 401);
  const r = await (await call("/token", form({ grant_type: "refresh_token", client_id: client, refresh_token: tokens.refresh_token }))).json();
  assert.equal((await mcp(r.access_token)).status, 200); tokens.third = r.access_token;
});
await step("revoke ends everything: access and refresh both 401 / invalid_grant", async () => {
  assert.equal((await call("/revoke", form({ token: tokens.refresh_token }))).status, 200);
  const r = await call("/mcp", { method: "POST", headers: { authorization: "Bearer " + tokens.third, "content-type": "application/json" }, body: "{}" });
  assert.equal(r.status, 401); assert.match(r.headers.get("www-authenticate"), /resource_metadata=/);
  assert.equal((await call("/token", form({ grant_type: "refresh_token", client_id: client, refresh_token: tokens.refresh_token }))).status, 400);
});
await step("a phone-side revoke (phone returns 401) ends the grant", async () => {
  const c = oldRelayClient();
  const q = { response_type: "code", client_id: c, redirect_uri: CB, code_challenge: challenge, code_challenge_method: "S256" };
  const cd = new URL((await call("/authorize", form({ ...q, phone_token: PHONE_TOKEN }))).headers.get("location")).searchParams.get("code");
  const t = await (await call("/token", form({ grant_type: "authorization_code", client_id: c, redirect_uri: CB, code: cd, code_verifier: verifier }))).json();
  phoneRevoked = true;
  const mcp = () => call("/mcp", { method: "POST", headers: { authorization: "Bearer " + t.access_token, "content-type": "application/json" }, body: "{}" });
  assert.equal((await mcp()).status, 401); phoneRevoked = false; assert.equal((await mcp()).status, 401, "grant stays dead");
});
console.log(`${n} relay-oauth tests passed`);
