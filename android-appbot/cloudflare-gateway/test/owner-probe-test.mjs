// The owner CI probe answers which step failed (stage + a bounded message), never a bare 502, and never a secret.
import assert from "node:assert/strict";
import gateway from "../src/index.js";

const BASE = "https://wkappbot-mcp.kiexpert.workers.dev";
const SECRET = "ghp_" + "s".repeat(36);
let forward = { status: 200, body: {} }; // what the phone answers to the bridged /token refresh
const stub = { fetch: async (uri, init) => {
  const p = new URL(String(uri.url || uri)).pathname;
  if (p === "/status") return Response.json({ online: true });
  if (p === "/vault-key") return new Response("c".repeat(64));
  if (p === "/forward") {
    if (typeof forward === "function") return forward(JSON.parse(JSON.parse(init.body).body));
    return Response.json(forward.body, { status: forward.status });
  }
  if (p === "/relay-kv") return Response.json({ value: null }); // no record: not a Claude client
  throw new Error("unexpected DO path " + p);
} };
const env = { DEVICE_KEY: "a".repeat(64), AUTH_GITHUB_TOKEN: SECRET, DEVICE: { idFromName: n => n, get: () => stub } };
const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, "0")).join("");
async function probe(secret = SECRET) {
  const stamp = String(Date.now());
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = hex(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode("owner-probe:v1:" + stamp)));
  return gateway.fetch(new Request(BASE + "/owner-probe", { method: "POST", headers: { "x-appbot-time": stamp, "x-appbot-signature": sig } }), env);
}
let ok = 0, total = 0;
async function test(name, fn) { total++; await fn(); ok++; console.log("PASS " + name); }
const real = globalThis.fetch;

await test("a vault listing failure is a 502 that names the stage and the HTTP status, with no secret in the body", async () => {
  globalThis.fetch = async () => new Response("denied", { status: 500 });
  const r = await probe(); const text = await r.text();
  assert.equal(r.status, 502);
  const j = JSON.parse(text);
  assert.equal(j.ok, false); assert.equal(j.stage, "refresh"); assert.equal(j.error, "Private vault listing: HTTP 500");
  assert.ok(!text.includes(SECRET) && !text.includes("ccc"), "no secret or vault key in the body");
});
await test("an empty vault is a 503 no_managed_session, not a bare 502", async () => {
  globalThis.fetch = async () => new Response("[]", { status: 200, headers: { "content-type": "application/json" } });
  const r = await probe();
  assert.equal(r.status, 503); assert.equal((await r.json()).stage, "no_managed_session");
});
await test("a wrong signature is still refused before anything else", async () => {
  const r = await probe("x".repeat(40));
  assert.equal(r.status, 401); assert.equal(r.headers.get("x-appbot-auth-stage"), "signature-mismatch");
});
// ---- a managed session whose refresh fails: the error says WHICH half failed (the deploy run printed only "refresh or persistence failed") ----
const files = new Map(); let putStatus = 201, seq = 1;
const deviceId = hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(env.DEVICE_KEY))).slice(0, 24);
const clientId = "appbot_" + "b".repeat(32);
function github(target, options = {}) {
  const path = new URL(target).pathname.split("/contents/")[1];
  if (options.method === "PUT") {
    if (putStatus !== 201) return Response.json({}, { status: putStatus });
    const prior = files.get(path);
    files.set(path, { content: atob(JSON.parse(options.body).content), sha: "sha" + seq++ });
    return Response.json({}, { status: prior ? 200 : 201 });
  }
  if (path === "appbot/auth/v1") return Response.json([{ type: "dir", name: deviceId }]);
  if (path === "appbot/auth/v1/" + deviceId) return Response.json([{ type: "file", name: clientId + ".json" }]);
  const f = files.get(path);
  return f ? Response.json({ type: "file", sha: f.sha, content: btoa(f.content) }) : Response.json({}, { status: 404 });
}
const { saveVault } = await import("../src/auth-vault.js");
globalThis.fetch = async (t, o) => github(t, o);
await saveVault({ AUTH_GITHUB_TOKEN: SECRET, AUTH_VAULT_KEY: "c".repeat(64) }, deviceId, clientId, {
  device_id: deviceId, client_id: clientId, managed: true, created_at: 1, rotated_at: 1, access_token: "1".repeat(64), refresh_token: "2".repeat(64),
  access_expires_at: Date.now() - 1000, refresh_expires_at: Number.MAX_SAFE_INTEGER, scope: "appbot:control", resource: BASE + "/mcp" });

await test("an HTTP 400 on a managed refresh is a WARN, not a failure: 200 {warn: managed_session_stale} so the post-deploy steps still run", async () => {
  forward = { status: 400, body: { error: "invalid_grant" } };
  const r = await probe(); const j = await r.json();
  assert.equal(r.status, 200); assert.equal(j.ok, false); assert.equal(j.warn, "managed_session_stale"); assert.equal(j.stage, "refresh");
  assert.ok(!JSON.stringify(j).includes("2".repeat(64)), "no token in the body");
});
for (const status of [401, 403, 500, 502]) await test("a " + status + " on a managed refresh stays red and names the status", async () => {
  forward = { status, body: {} };
  const r = await probe(); const j = await r.json();
  assert.equal(r.status, 502); assert.equal(j.stage, "refresh"); assert.equal(j.error, "Managed token refresh failed: HTTP " + status); assert.equal(j.warn, undefined);
});
await test("a managed refresh that worked but could not be stored names the vault reason", async () => {
  forward = { status: 200, body: { access_token: "3".repeat(64), refresh_token: "4".repeat(64), token_type: "Bearer", expires_in: 600 } };
  putStatus = 500;
  const r = await probe(); const text = await r.text(); const j = JSON.parse(text);
  assert.equal(r.status, 502); assert.equal(j.stage, "refresh");
  assert.equal(j.error, "Managed token refreshed but not stored: vault error, reason write:Private_vault_write:_HTTP_500");
  assert.ok(!text.includes("3".repeat(64)) && !text.includes("4".repeat(64)), "no token in the body");
});

// ---- the a11y_find step: a lock refusal is a WARN (relay reached), any other tool error stays red ----
putStatus = 201;
await saveVault({ AUTH_GITHUB_TOKEN: SECRET, AUTH_VAULT_KEY: "c".repeat(64) }, deviceId, clientId, {
  device_id: deviceId, client_id: clientId, managed: true, created_at: 1, rotated_at: 1, access_token: "5".repeat(64), refresh_token: "6".repeat(64),
  access_expires_at: Date.now() + 3600000, refresh_expires_at: Number.MAX_SAFE_INTEGER, scope: "appbot:control", resource: BASE + "/mcp" });
const phone = found => rpc => Response.json({ jsonrpc: "2.0", id: rpc.id,
  result: rpc.method === "tools/list" ? { tools: [{ name: "a11y_find" }] } : found });
const refused = text => ({ isError: true, content: [{ type: "text", text }] });

await test("a lock refusal of a11y_find is a WARN with its category only", async () => {
  forward = phone(refused("REFUSED[no-session-lock]: This action did NOT run: private detail"));
  const r = await probe(); const text = await r.text(); const j = JSON.parse(text);
  assert.equal(r.status, 200);
  assert.deepEqual(j, { ok: false, warn: "tool_locked", tools_list: true, a11y_find: false, refusal: "no-session" });
  assert.ok(!text.includes("private detail"));
});
await test("any other a11y_find error stays red, without a WARN or the text", async () => {
  forward = phone(refused("accessibility service is off: private detail"));
  const r = await probe(); const text = await r.text(); const j = JSON.parse(text);
  assert.equal(j.ok, false); assert.equal(j.warn, undefined); assert.equal(j.refusal, "other"); assert.ok(!text.includes("private detail"));
});

globalThis.fetch = real;
console.log("GATEWAY OWNER-PROBE RESULT " + ok + "/" + total);
assert.equal(ok, total);
